package org.hydrogen.web.setup;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.nio.file.attribute.UserPrincipalNotFoundException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * The secret that lets the person who installed Hydrogen, and nobody else, run first-run setup.
 *
 * <p>Setup is reachable before any district, user or sign-in exists, so something has to say who may use
 * it. The caller's address cannot: IIS forwards every request from loopback, so "came from 127.0.0.1"
 * is true of the whole internet. Instead a 256-bit random token is written to a file that only someone
 * with access to the server can read, and the wizard asks for it.
 *
 * <p>Life cycle: the first start writes the token (a restart before setup finishes keeps the same one);
 * {@link #beginInitialize()} and {@link #finishInitialize(boolean)} bracket the one real action; a
 * successful finish writes a {@code setup.lock} file beside the token, deletes the token, and from then on
 * nothing matches, ever. The lock is a file, not memory, so it survives restarts and a second node sharing
 * the folder honours it. A failed attempt leaves the token and the door as they were, so a wrong password
 * does not brick the install.
 *
 * <p>The token is never logged, never put in a URL and never in {@link #toString()}.
 *
 * <p>Only present when {@code hydrogen.setup.enabled=true}.
 */
@Component
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@ConditionalOnProperty(name = "hydrogen.setup.enabled", havingValue = "true")
public final class SetupTokenService {

    static final String LOCK_NAME = "setup.lock";
    private static final Logger log = LoggerFactory.getLogger(SetupTokenService.class);
    private static final Pattern TOKEN_SHAPE = Pattern.compile("[0-9a-f]{64}");
    private static final int TOKEN_BYTES = 32;
    private static final boolean POSIX = FileSystems.getDefault().supportedFileAttributeViews().contains("posix");

    private final Path tokenFile;
    private final Path lockFile;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile String token;

    /** @param configured {@code hydrogen.setup.token-file}; blank means the platform default */
    @Autowired
    public SetupTokenService(@Value("${hydrogen.setup.token-file:}") String configured) {
        this(resolveTokenFile(configured));
    }

    /** Resolves the configured setup token file path, or the platform default when blank. */
    public static Path resolveTokenFile(String configured) {
        if (configured == null || configured.isBlank()) {
            return defaultTokenFile(System.getProperty("os.name", "")).toAbsolutePath();
        }
        return Path.of(configured.trim()).toAbsolutePath();
    }

    /** Returns the {@code setup.lock} sentinel path beside the given token file. */
    public static Path lockFileFor(Path tokenFile) {
        return tokenFile.toAbsolutePath().resolveSibling(LOCK_NAME);
    }

    /** True when first-run setup has already completed and written {@code setup.lock}. */
    public static boolean isLocked(String configuredTokenFile) {
        return Files.exists(lockFileFor(resolveTokenFile(configuredTokenFile)));
    }

    public SetupTokenService(Path tokenFile) {
        this.tokenFile = tokenFile.toAbsolutePath();
        this.lockFile = this.tokenFile.resolveSibling(LOCK_NAME);
        try {
            if (Files.exists(lockFile)) {
                Files.deleteIfExists(this.tokenFile); // a crash between writing the lock and deleting the token
                log.info("First-run setup is already finished; /setup answers 404.");
            } else {
                this.token = loadOrCreateToken();
                log.warn("First-run setup is enabled and not finished. The setup token is in the file {}.", this.tokenFile);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Could not prepare the first-run setup token file " + this.tokenFile, e);
        }
    }

    /**
     * Where the token goes when {@code hydrogen.setup.token-file} is not set: the shared program-data
     * folder on a Windows server, whose folder permissions the installer sets, and a private sub-folder of
     * the temp directory anywhere else (development only).
     */
    static Path defaultTokenFile(String osName) {
        if (osName != null && osName.toLowerCase(Locale.ROOT).startsWith("win")) {
            return Path.of("C:\\ProgramData\\HydrogenSIS\\setup-token.txt");
        }
        return Path.of(System.getProperty("java.io.tmpdir"), "hydrogen-setup", "setup-token.txt");
    }

    /** True once setup has finished, whether this process or another one finished it. */
    public boolean isLocked() {
        return Files.exists(lockFile);
    }

    /**
     * Whether {@code submitted} is the setup token. False for null, for anything but the exact token, and for
     * everything once setup is locked. The comparison takes the same time wherever the first difference is.
     */
    public boolean matches(String submitted) {
        String expected = token;
        if (submitted == null || expected == null || isLocked()) {
            return false;
        }
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8), submitted.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Claims the right to run the one real action. False when setup is locked or another request is
     * already running it, so two submissions cannot migrate at once. Always follow a true with
     * {@link #finishInitialize(boolean)}.
     */
    public boolean beginInitialize() {
        if (isLocked()) {
            return false;
        }
        return running.compareAndSet(false, true);
    }

    /**
     * Ends the attempt {@link #beginInitialize()} started. On success it locks setup for good, writing the
     * lock before it deletes the token so a crash in between still ends up locked. On failure it changes
     * nothing but lets another attempt begin.
     */
    public void finishInitialize(boolean success) {
        try {
            if (success) {
                try {
                    Files.createFile(lockFile);
                } catch (FileAlreadyExistsException alreadyLocked) {
                    // another process got there first; the token still has to go
                }
                token = null;
                Files.deleteIfExists(tokenFile);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Setup finished but could not be locked in " + lockFile
                    + ". Create that file by hand so /setup stays closed.", e);
        } finally {
            running.set(false);
        }
    }

    private String loadOrCreateToken() throws IOException {
        Path parent = tokenFile.getParent();
        if (parent != null && !Files.isDirectory(parent)) {
            if (POSIX) {
                Files.createDirectories(parent, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            } else {
                Files.createDirectories(parent);
            }
        }
        if (Files.exists(tokenFile)) {
            String existing = Files.readString(tokenFile, StandardCharsets.UTF_8).trim();
            if (TOKEN_SHAPE.matcher(existing).matches()) {
                restrictToOwner(tokenFile);
                return existing;
            }
            Files.delete(tokenFile); // empty or damaged: start over rather than accept it
        }
        byte[] bytes = new byte[TOKEN_BYTES];
        new SecureRandom().nextBytes(bytes);
        String fresh = HexFormat.of().formatHex(bytes);
        try {
            // The permissions are part of the creation, so there is no moment the file is readable by others.
            if (POSIX) {
                Files.createFile(tokenFile, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            } else {
                Files.createFile(tokenFile);
                restrictToOwner(tokenFile);
            }
        } catch (FileAlreadyExistsException raced) {
            String winner = Files.readString(tokenFile, StandardCharsets.UTF_8).trim();
            if (TOKEN_SHAPE.matcher(winner).matches()) {
                return winner;
            }
            throw raced;
        }
        Files.writeString(tokenFile, fresh + System.lineSeparator(), StandardCharsets.UTF_8);
        return fresh;
    }

    private static void restrictToOwner(Path file) throws IOException {
        if (POSIX) {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
            return;
        }
        AclFileAttributeView aclView = Files.getFileAttributeView(file, AclFileAttributeView.class);
        if (aclView == null) {
            log.warn("Could not restrict ACL on setup token file {}; ensure its parent directory is restricted to Administrators and SYSTEM.", file);
            return;
        }
        UserPrincipal owner = aclView.getOwner();
        List<AclEntry> entries = new ArrayList<>();
        entries.add(AclEntry.newBuilder()
                .setType(AclEntryType.ALLOW)
                .setPrincipal(owner)
                .setPermissions(EnumSet.allOf(AclEntryPermission.class))
                .build());
        try {
            UserPrincipal admins = file.getFileSystem()
                    .getUserPrincipalLookupService()
                    .lookupPrincipalByGroupName("BUILTIN\\Administrators");
            if (!admins.equals(owner)) {
                entries.add(AclEntry.newBuilder()
                        .setType(AclEntryType.ALLOW)
                        .setPrincipal(admins)
                        .setPermissions(EnumSet.allOf(AclEntryPermission.class))
                        .build());
            }
        } catch (UserPrincipalNotFoundException ignored) {
            // Non-standard Windows host without BUILTIN\Administrators; owner-only ACL still protects the token.
        }
        aclView.setAcl(entries);
    }

    @Override
    public String toString() {
        return "SetupTokenService[tokenFile=" + tokenFile + ", locked=" + isLocked() + "]";
    }
}
