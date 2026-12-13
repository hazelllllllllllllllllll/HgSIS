package org.hydrogen.domain.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.Test;

class AuthSecretsTest {

    private final AuthSecrets secrets = AuthSecrets.fromBase64(Base64.getEncoder().encodeToString(new byte[32]));

    @Test
    void ciphertextRoundTripsOnlyUnderItsOwnContext() {
        byte[] sealed = secrets.encrypt("seed".getBytes(StandardCharsets.UTF_8), AuthSecrets.totpSecretContext("district-a", 7));

        assertThat(sealed[0]).isEqualTo((byte) 1);
        assertThat(new String(secrets.decrypt(sealed, AuthSecrets.totpSecretContext("district-a", 7)), StandardCharsets.UTF_8))
                .isEqualTo("seed");
        assertThatThrownBy(() -> secrets.decrypt(sealed, AuthSecrets.totpSecretContext("district-a", 8)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> secrets.decrypt(sealed, AuthSecrets.totpSecretContext("district-b", 7)))
                .isInstanceOf(IllegalArgumentException.class);
        sealed[sealed.length - 1] ^= 1;
        assertThatThrownBy(() -> secrets.decrypt(sealed, AuthSecrets.totpSecretContext("district-a", 7)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theSamePlaintextNeverEncryptsTheSameWayTwice() {
        byte[] plain = "x".getBytes(StandardCharsets.UTF_8);
        assertThat(secrets.encrypt(plain, "c")).isNotEqualTo(secrets.encrypt(plain, "c"));
    }

    @Test
    void keyedHashesDependOnPurposeAndKey() {
        AuthSecrets other = AuthSecrets.fromBase64(Base64.getEncoder().encodeToString(new byte[] {
            1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32}));

        assertThat(secrets.keyedHash("p", "123456")).hasSize(32).isEqualTo(secrets.keyedHash("p", "123456"));
        assertThat(secrets.keyedHash("p", "123456")).isNotEqualTo(secrets.keyedHash("q", "123456"));
        assertThat(secrets.keyedHash("p", "123456")).isNotEqualTo(other.keyedHash("p", "123456"));
    }

    @Test
    void aMissingShortOrMalformedKeyIsRefusedAtStartup() {
        assertThatThrownBy(() -> AuthSecrets.fromBase64(null)).hasMessageContaining("hydrogen.auth.secret-key is required");
        assertThatThrownBy(() -> AuthSecrets.fromBase64("not base64!")).hasMessageContaining("base64");
        assertThatThrownBy(() -> AuthSecrets.fromBase64(Base64.getEncoder().encodeToString(new byte[16])))
                .hasMessageContaining("32 bytes");
    }

    @Test
    void amrAndDomainPolicy() {
        DistrictOidcConfig open = new DistrictOidcConfig(1, "google", "G", "https://i", "c", null, List.of("openid"), true, List.of());
        DistrictOidcConfig limited = new DistrictOidcConfig(2, "entra", "E", "https://i", "c", null, List.of("openid"), true, List.of("a.test"));

        assertThat(OidcSignInPolicy.amrShowsMultiFactor(List.of("pwd", "MFA"))).isTrue();
        assertThat(OidcSignInPolicy.amrShowsMultiFactor(List.of("pwd"))).isFalse();
        assertThat(OidcSignInPolicy.amrShowsMultiFactor(null)).isFalse();
        assertThat(OidcSignInPolicy.emailDomainAllowed(limited, "x@A.test")).isTrue();
        assertThat(OidcSignInPolicy.emailDomainAllowed(limited, "x@evil.test")).isFalse();
        assertThat(OidcSignInPolicy.emailDomainAllowed(limited, null)).isFalse();
        assertThat(OidcSignInPolicy.mayLinkByEmail(open, "x@any.test", false)).isFalse();
        assertThat(OidcSignInPolicy.mayLinkByEmail(open, "x@any.test", true)).isTrue();
        assertThat(OidcSignInPolicy.mayLinkByEmail(limited, "x@a.test", null)).isTrue();
        assertThat(OidcSignInPolicy.mayLinkByEmail(limited, "x@b.test", true)).isFalse();
    }
}
