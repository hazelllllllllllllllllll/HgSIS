package org.hydrogen.voice.twilio;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import org.junit.jupiter.api.Test;

class QuietHoursGuardTest {

    private static final ZoneId DETROIT = ZoneId.of("America/Detroit");

    @Test
    void enforcesOvernightQuietHoursInDistrictTimeZone() {
        QuietHoursGuard guard = new QuietHoursGuard(LocalTime.of(21, 0), LocalTime.of(7, 0), DETROIT);

        Instant beforeQuiet = ZonedDateTime.of(2026, 12, 13, 20, 59, 59, 0, DETROIT).toInstant();
        Instant startOfQuiet = ZonedDateTime.of(2026, 12, 13, 21, 0, 0, 0, DETROIT).toInstant();
        Instant midnight = ZonedDateTime.of(2026, 12, 14, 0, 15, 0, 0, DETROIT).toInstant();
        Instant justBeforeEnd = ZonedDateTime.of(2026, 12, 14, 6, 59, 59, 0, DETROIT).toInstant();
        Instant endOfQuiet = ZonedDateTime.of(2026, 12, 14, 7, 0, 0, 0, DETROIT).toInstant();

        assertThat(guard.isQuietNow(beforeQuiet)).isFalse();
        assertThat(guard.isQuietNow(startOfQuiet)).isTrue();
        assertThat(guard.isQuietNow(midnight)).isTrue();
        assertThat(guard.isQuietNow(justBeforeEnd)).isTrue();
        assertThat(guard.isQuietNow(endOfQuiet)).isFalse();
    }

    @Test
    void blocksRoutineAndAttendanceDuringQuietHoursButAllowsEmergency() {
        QuietHoursGuard guard = new QuietHoursGuard(LocalTime.of(21, 0), LocalTime.of(7, 0), DETROIT);
        Instant lateNight = ZonedDateTime.of(2026, 12, 13, 22, 30, 0, 0, DETROIT).toInstant();
        Instant daytime = ZonedDateTime.of(2026, 12, 13, 14, 0, 0, 0, DETROIT).toInstant();

        assertThat(guard.isBlocked(lateNight, Priority.ROUTINE)).isTrue();
        assertThat(guard.isBlocked(lateNight, Priority.ATTENDANCE)).isTrue();
        assertThat(guard.isBlocked(lateNight, Priority.EMERGENCY)).isFalse();

        assertThat(guard.isBlocked(daytime, Priority.ROUTINE)).isFalse();
        assertThat(guard.isBlocked(daytime, Priority.ATTENDANCE)).isFalse();
        assertThat(guard.isBlocked(daytime, Priority.EMERGENCY)).isFalse();
    }

    @Test
    void convertsUtcInstantsCorrectlyAcrossTimeZones() {
        // 02:00 UTC in December (EST = UTC-5) is 21:00 America/Detroit -> quiet
        // 01:59 UTC in December is 20:59 America/Detroit -> not quiet
        QuietHoursGuard guard = new QuietHoursGuard(LocalTime.of(21, 0), LocalTime.of(7, 0), DETROIT);

        assertThat(guard.isQuietNow(Instant.parse("2026-12-14T01:59:59Z"))).isFalse();
        assertThat(guard.isQuietNow(Instant.parse("2026-12-14T02:00:00Z"))).isTrue();
    }
}
