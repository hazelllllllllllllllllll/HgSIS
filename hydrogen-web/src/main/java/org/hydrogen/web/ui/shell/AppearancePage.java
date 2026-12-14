package org.hydrogen.web.ui.shell;

import java.util.List;

/**
 * View model for {@code ui/appearance.jte} (Shell Gallery &amp; District Default Shell administration).
 */
public record AppearancePage(
        String districtName,
        boolean privacyBlurred,
        UiShell activeShell,
        UiShell districtDefaultShell,
        boolean allowUserOverride,
        boolean canManageDistrict,
        List<UiShell> shells,
        String notice,
        String noticeTone) {}
