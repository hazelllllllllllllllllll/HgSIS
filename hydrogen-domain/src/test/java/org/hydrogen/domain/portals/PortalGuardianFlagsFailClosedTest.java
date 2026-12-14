package org.hydrogen.domain.portals;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** {@link GuardianPortalFlags} must deny, never open, for any {@code flags_json} it cannot recognize. */
class PortalGuardianFlagsFailClosedTest {

    @Test
    void scalarQuotedAndOtherNonContainerShapesFailClosed() {
        for (String shape : new String[] {"null", "true", "false", "42", "\"no_portal_access\"", "garbage", "\"\""}) {
            GuardianPortalFlags flags = GuardianPortalFlags.fromLink(true, shape);
            assertThat(flags.hasPortalAccess()).as(shape).isFalse();
            assertThat(flags.canViewGrades()).as(shape).isFalse();
            assertThat(flags.canViewAttendance()).as(shape).isFalse();
            assertThat(flags.custodyRestrictions()).as(shape).isTrue();
        }
    }

    @Test
    void recognizedShapesAndEmptyValuesStillBehaveAsBefore() {
        assertThat(GuardianPortalFlags.fromLink(true, null).hasPortalAccess()).isTrue();
        assertThat(GuardianPortalFlags.fromLink(true, "  ").hasPortalAccess()).isTrue();
        assertThat(GuardianPortalFlags.fromLink(true, "[]").canViewGrades()).isTrue();
        assertThat(GuardianPortalFlags.fromLink(true, "{}").canViewGrades()).isTrue();
        assertThat(GuardianPortalFlags.fromLink(true, "[\"no_grades\"]").canViewGrades()).isFalse();
        assertThat(GuardianPortalFlags.fromLink(true, "{\"has_portal_access\": false}").hasPortalAccess()).isFalse();
    }
}
