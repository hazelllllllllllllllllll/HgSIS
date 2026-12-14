package org.hydrogen.web.setup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The first-run token is the only thing that lets someone on the network finish setup: IIS proxies every
 * request from loopback, so the peer address proves nothing. These tests pin the token's strength, where it
 * lives, how it is compared, and that finishing setup closes the door for good.
 */
class SetupTokenServiceTest {

    @TempDir
    Path dir;

    private Path tokenFile() {
        return dir.resolve("nested").resolve("setup-token.txt");
    }

    private String token() throws Exception {
        return Files.readString(tokenFile()).trim();
    }

    @Test
    void aFreshInstallGetsA256BitHexTokenWrittenToTheFile() throws Exception {
        new SetupTokenService(tokenFile());

        assertThat(token()).matches("[0-9a-f]{64}");
    }

    @Test
    void twoFreshInstallsDoNotShareAToken() throws Exception {
        new SetupTokenService(tokenFile());
        String first = token();
        Files.delete(tokenFile());

        new SetupTokenService(tokenFile());

        assertThat(token()).isNotEqualTo(first);
    }

    @Test
    void theTokenFileIsReadableByItsOwnerOnlyWhereTheFileSystemHasModes() throws Exception {
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"), "POSIX permissions");

        new SetupTokenService(tokenFile());

        assertThat(Files.getPosixFilePermissions(tokenFile()))
                .isEqualTo(PosixFilePermissions.fromString("rw-------"))
                .doesNotContainAnyElementsOf(Set.of(
                        PosixFilePermission.GROUP_READ, PosixFilePermission.OTHERS_READ));
    }

    @Test
    void theTokenFileAclIsRestrictedToOwnerAndAdministratorsOnNonPosixHosts() throws Exception {
        assumeTrue(!FileSystems.getDefault().supportedFileAttributeViews().contains("posix"), "Non-POSIX host");
        assumeTrue(Files.getFileAttributeView(dir, AclFileAttributeView.class) != null, "ACL file attribute view");

        new SetupTokenService(tokenFile());

        AclFileAttributeView aclView = Files.getFileAttributeView(tokenFile(), AclFileAttributeView.class);
        assertThat(aclView).isNotNull();
        UserPrincipal owner = aclView.getOwner();
        List<AclEntry> entries = aclView.getAcl();
        assertThat(entries).isNotEmpty();
        assertThat(entries).allSatisfy(entry -> {
            assertThat(entry.type()).isEqualTo(AclEntryType.ALLOW);
            String name = entry.principal().getName();
            boolean isOwner = entry.principal().equals(owner);
            boolean isAdmins = "BUILTIN\\Administrators".equalsIgnoreCase(name);
            assertThat(isOwner || isAdmins)
                    .as("unexpected ACL principal on setup-token.txt: %s (owner=%s)", name, owner.getName())
                    .isTrue();
        });
    }

    @Test
    void aRestartBeforeSetupFinishesKeepsTheTokenTheOperatorAlreadyHas() throws Exception {
        new SetupTokenService(tokenFile());
        String first = token();

        SetupTokenService restarted = new SetupTokenService(tokenFile());

        assertThat(token()).isEqualTo(first);
        assertThat(restarted.matches(first)).isTrue();
    }

    @Test
    void onlyTheExactTokenMatches() throws Exception {
        SetupTokenService service = new SetupTokenService(tokenFile());
        String token = token();

        assertThat(service.matches(token)).isTrue();
        assertThat(service.matches(token + " ")).isFalse();
        assertThat(service.matches(token.substring(0, 63))).isFalse();
        assertThat(service.matches(token + "0")).isFalse();
        assertThat(service.matches(token.toUpperCase())).isFalse();
        assertThat(service.matches("0".repeat(64))).isFalse();
        assertThat(service.matches("")).isFalse();
        assertThat(service.matches(null)).isFalse();
    }

    @Test
    void theTokenIsComparedWithoutShortCircuiting() throws Exception {
        // MessageDigest.isEqual is the constant-time comparison; String.equals leaks the first differing byte.
        String source = Files.readString(Path.of("src/main/java/org/hydrogen/web/setup/SetupTokenService.java"));

        assertThat(source).contains("MessageDigest.isEqual");
        assertThat(source).contains("SecureRandom");
        assertThat(source).doesNotContain("token.equals(").doesNotContain("equals(submitted");
    }

    @Test
    void finishingSetupWritesTheLockDeletesTheTokenAndNothingMatchesAgain() throws Exception {
        SetupTokenService service = new SetupTokenService(tokenFile());
        String token = token();

        assertThat(service.beginInitialize()).isTrue();
        service.finishInitialize(true);

        assertThat(service.isLocked()).isTrue();
        assertThat(tokenFile()).doesNotExist();
        assertThat(tokenFile().resolveSibling("setup.lock")).exists();
        assertThat(service.matches(token)).as("the old token after the lock").isFalse();
        assertThat(service.beginInitialize()).isFalse();
    }

    @Test
    void theLockSurvivesARestartAndNoNewTokenIsMade() throws Exception {
        SetupTokenService service = new SetupTokenService(tokenFile());
        String token = token();
        service.beginInitialize();
        service.finishInitialize(true);

        SetupTokenService restarted = new SetupTokenService(tokenFile());

        assertThat(restarted.isLocked()).isTrue();
        assertThat(tokenFile()).doesNotExist();
        assertThat(restarted.matches(token)).isFalse();
    }

    @Test
    void aLockWrittenByAnotherProcessIsHonouredWithoutARestart() throws Exception {
        SetupTokenService service = new SetupTokenService(tokenFile());
        String token = token();

        Files.createFile(tokenFile().resolveSibling("setup.lock"));

        assertThat(service.isLocked()).isTrue();
        assertThat(service.matches(token)).isFalse();
    }

    @Test
    void aFailedAttemptKeepsTheTokenAndLeavesSetupOpenForARetry() throws Exception {
        SetupTokenService service = new SetupTokenService(tokenFile());
        String token = token();

        assertThat(service.beginInitialize()).isTrue();
        service.finishInitialize(false);

        assertThat(service.isLocked()).isFalse();
        assertThat(tokenFile()).exists();
        assertThat(service.matches(token)).isTrue();
        assertThat(service.beginInitialize()).as("a retry may start").isTrue();
    }

    @Test
    void onlyOneInitializeRunsAtATime() throws Exception {
        SetupTokenService service = new SetupTokenService(tokenFile());

        assertThat(service.beginInitialize()).isTrue();
        assertThat(service.beginInitialize()).isFalse();
        service.finishInitialize(false);
        assertThat(service.beginInitialize()).isTrue();
    }

    @Test
    void theDefaultTokenFileIsUnderProgramDataOnWindowsAndTheTempFolderElsewhere() {
        assertThat(SetupTokenService.defaultTokenFile("Windows Server 2022").toString())
                .isEqualTo(Path.of("C:\\ProgramData\\HydrogenSIS\\setup-token.txt").toString());
        assertThat(SetupTokenService.defaultTokenFile("Linux").getFileName().toString()).isEqualTo("setup-token.txt");
        assertThat(SetupTokenService.defaultTokenFile("Mac OS X").toString()).startsWith(System.getProperty("java.io.tmpdir"));
    }

    @Test
    void theTokenIsNeverInTheToString() throws Exception {
        SetupTokenService service = new SetupTokenService(tokenFile());

        assertThat(service.toString()).doesNotContain(token());
    }
}
