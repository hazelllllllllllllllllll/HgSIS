package org.hydrogen.voice.twilio;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class PhoneNormalizerTest {

    @Test
    void normalizesUsAndNorthAmericanFormatsToE164() {
        assertThat(PhoneNormalizer.normalize("(734) 555-0199")).contains("+17345550199");
        assertThat(PhoneNormalizer.normalize("1-734-555-0199")).contains("+17345550199");
        assertThat(PhoneNormalizer.normalize("734-555-0199")).contains("+17345550199");
        assertThat(PhoneNormalizer.normalize("734.555.0199")).contains("+17345550199");
        assertThat(PhoneNormalizer.normalize("17345550199")).contains("+17345550199");
        assertThat(PhoneNormalizer.normalize("+17345550199")).contains("+17345550199");
        assertThat(PhoneNormalizer.normalize(" +1 (734) 555-0199 ")).contains("+17345550199");
    }

    @Test
    void normalizesInternationalE164Numbers() {
        assertThat(PhoneNormalizer.normalize("+44 20 7946 0958")).contains("+442079460958");
        assertThat(PhoneNormalizer.normalize("+52 55 1234 5678")).contains("+525512345678");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            "   ",
            "555-0199",
            "12345",
            "abc-def-ghij",
            "27345550199",
            "07345550199",
            "+1734555019",
            "+173455501999",
            "734-555-0199 ext 4",
            "+10345550199"
    })
    void rejectsInvalidPhoneStrings(String raw) {
        assertThat(PhoneNormalizer.normalize(raw)).isEmpty();
    }
}
