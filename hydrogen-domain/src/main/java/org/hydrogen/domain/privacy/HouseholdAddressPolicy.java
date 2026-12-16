package org.hydrogen.domain.privacy;

import java.util.Locale;

/**
 * Centralized address confidentiality policy enforcing Michigan's Address Confidentiality Program
 * ({@code MCL 780.851}–{@code 780.873}; {@code MCL 380.1136(7)}) and McKinney-Vento shelter address
 * protection ({@code 42 U.S.C. § 11432(g)(3)(G)}) across external bus contractor exports, print jobs,
 * and CA-60 transfers.
 *
 * <ul>
 *   <li>{@link AddressConfidentialityMode#STANDARD}: returns the household's real address as stored.</li>
 *   <li>{@link AddressConfidentialityMode#ACP_SUBSTITUTE}: returns the DTMB substitute address already stored
 *       in plaintext columns — NEVER touches {@code dbo.households.actual_address_ciphertext}.</li>
 *   <li>{@link AddressConfidentialityMode#SHELTER_SUPPRESSED}: returns blank/suppressed address components so
 *       raw domestic-violence or temporary-shelter locations NEVER leak to third-party exports.</li>
 * </ul>
 */
public final class HouseholdAddressPolicy {

    private HouseholdAddressPolicy() {}

    /** Persisted values for {@code dbo.households.address_confidentiality_mode} ({@code V062}). */
    public enum AddressConfidentialityMode {
        STANDARD("standard"),
        ACP_SUBSTITUTE("acp_substitute"),
        SHELTER_SUPPRESSED("shelter_suppressed");

        private final String dbValue;

        AddressConfidentialityMode(String dbValue) {
            this.dbValue = dbValue;
        }

        public String dbValue() {
            return dbValue;
        }

        /**
         * Parses a persisted DB value fail-closed: {@code null} or blank defaults to {@link #STANDARD}
         * (matching pre-V062 rows); any unrecognized non-blank mode fails closed to
         * {@link #SHELTER_SUPPRESSED} so an unexpected value can never leak a raw address.
         */
        public static AddressConfidentialityMode fromDb(String raw) {
            if (raw == null || raw.isBlank()) {
                return STANDARD;
            }
            String clean = raw.trim().toLowerCase(Locale.ROOT);
            return switch (clean) {
                case "standard" -> STANDARD;
                case "acp_substitute" -> ACP_SUBSTITUTE;
                case "shelter_suppressed" -> SHELTER_SUPPRESSED;
                default -> SHELTER_SUPPRESSED;
            };
        }

        /** Strict parser for write paths; rejects unknown non-blank modes with {@link IllegalArgumentException}. */
        public static AddressConfidentialityMode parseStrict(String raw) {
            if (raw == null || raw.isBlank()) {
                return STANDARD;
            }
            String clean = raw.trim().toLowerCase(Locale.ROOT);
            return switch (clean) {
                case "standard" -> STANDARD;
                case "acp_substitute" -> ACP_SUBSTITUTE;
                case "shelter_suppressed" -> SHELTER_SUPPRESSED;
                default -> throw new IllegalArgumentException("Unsupported address confidentiality mode: " + raw);
            };
        }
    }

    /** Export-safe address resolved through {@link HouseholdAddressPolicy}. */
    public record SafeAddress(
            String streetLine1,
            String streetLine2,
            String city,
            String stateCode,
            String postalCode,
            AddressConfidentialityMode effectiveMode,
            boolean suppressed) {

        public static final SafeAddress SUPPRESSED = new SafeAddress(
                "", "", "", "", "", AddressConfidentialityMode.SHELTER_SUPPRESSED, true);

        public SafeAddress {
            streetLine1 = clean(streetLine1);
            streetLine2 = clean(streetLine2);
            city = clean(city);
            stateCode = clean(stateCode);
            postalCode = clean(postalCode);
            effectiveMode = effectiveMode == null ? AddressConfidentialityMode.STANDARD : effectiveMode;
        }

        public String street() {
            return streetLine1;
        }

        public String state() {
            return stateCode;
        }

        public String zip() {
            return postalCode;
        }
    }

    /**
     * Resolves a single-line household address for external export (contractor CSV, print label, CA-60).
     */
    public static SafeAddress resolveForExternalExport(
            AddressConfidentialityMode mode,
            String street,
            String city,
            String state,
            String zip) {
        return resolveForExternalExport(mode, street, "", city, state, zip);
    }

    /**
     * Resolves a two-line household address for external export (contractor CSV, print label, CA-60).
     *
     * <p>For {@link AddressConfidentialityMode#STANDARD} and {@link AddressConfidentialityMode#ACP_SUBSTITUTE},
     * returns the plaintext columns (for ACP, those hold the DTMB substitute address only). For
     * {@link AddressConfidentialityMode#SHELTER_SUPPRESSED}, returns {@link SafeAddress#SUPPRESSED}.
     */
    public static SafeAddress resolveForExternalExport(
            AddressConfidentialityMode mode,
            String streetLine1,
            String streetLine2,
            String city,
            String stateCode,
            String postalCode) {
        AddressConfidentialityMode effective = mode == null ? AddressConfidentialityMode.STANDARD : mode;
        if (effective == AddressConfidentialityMode.SHELTER_SUPPRESSED) {
            return SafeAddress.SUPPRESSED;
        }
        return new SafeAddress(
                clean(streetLine1),
                clean(streetLine2),
                clean(city),
                clean(stateCode),
                clean(postalCode),
                effective,
                false);
    }

    /**
     * Resolves a single-line household address while automatically suppressing raw shelter street addresses
     * whenever {@code isConfidentialShelterCase == true} OR {@code mode == SHELTER_SUPPRESSED}.
     */
    public static SafeAddress resolveHouseholdAddress(
            AddressConfidentialityMode mode,
            String street,
            String city,
            String state,
            String zip,
            boolean isConfidentialShelterCase) {
        return resolveHouseholdAddress(mode, street, "", city, state, zip, isConfidentialShelterCase);
    }

    /**
     * Resolves a two-line household address while automatically suppressing raw shelter street addresses
     * whenever {@code isConfidentialShelterCase == true} OR {@code mode == SHELTER_SUPPRESSED}.
     */
    public static SafeAddress resolveHouseholdAddress(
            AddressConfidentialityMode mode,
            String streetLine1,
            String streetLine2,
            String city,
            String stateCode,
            String postalCode,
            boolean isConfidentialShelterCase) {
        if (isConfidentialShelterCase || mode == AddressConfidentialityMode.SHELTER_SUPPRESSED) {
            return SafeAddress.SUPPRESSED;
        }
        return resolveForExternalExport(mode, streetLine1, streetLine2, city, stateCode, postalCode);
    }

    /** Convenience overload accepting the raw database string for {@code address_confidentiality_mode}. */
    public static SafeAddress resolveHouseholdAddress(
            String rawMode,
            String streetLine1,
            String streetLine2,
            String city,
            String stateCode,
            String postalCode,
            boolean isConfidentialShelterCase) {
        return resolveHouseholdAddress(
                AddressConfidentialityMode.fromDb(rawMode),
                streetLine1, streetLine2, city, stateCode, postalCode,
                isConfidentialShelterCase);
    }

    private static String clean(String value) {
        return value == null ? "" : value.trim();
    }
}
