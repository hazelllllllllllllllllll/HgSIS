package org.hydrogen.web.portals;

import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.portals.PortalAccessService.PortalHomeView;
import org.hydrogen.domain.portals.PortalAccessService.ViewerRole;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Shared loader that populates {@link PortalChromeModel} for every {@code /portal/**} controller using
 * {@link PortalAccessService#resolvePortalHome(DataSource, long)}.
 *
 * <p>Degrades gracefully to {@link PortalChromeModel#defaults(boolean, Long, String)} when invoked without a
 * database or session in minimal controller slice tests.
 */
@Component
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
public class PortalChromeLoader {

    private final PortalAccessService portalAccessService;

    @Autowired
    public PortalChromeLoader(ObjectProvider<PortalAccessService> portalAccessServiceProvider) {
        this(portalAccessServiceProvider != null
                ? portalAccessServiceProvider.getIfAvailable(PortalAccessService::new)
                : new PortalAccessService());
    }

    public PortalChromeLoader(PortalAccessService portalAccessService) {
        this.portalAccessService = portalAccessService;
    }

    public PortalChromeModel load(DataSource ds, long actorUserId, Long activeStudentId, String activeTab) {
        return load(ds, actorUserId, activeStudentId, activeTab, true, true, true, true, 0);
    }

    public PortalChromeModel load(
            DataSource ds,
            long actorUserId,
            Long activeStudentId,
            String activeTab,
            boolean showAcademics,
            boolean showAttendance,
            boolean showHousehold,
            boolean showSupport,
            int pendingActionCount) {
        if (portalAccessService == null || ds == null || actorUserId <= 0) {
            return PortalChromeModel.defaults(false, activeStudentId, activeTab);
        }
        try {
            PortalHomeView home = portalAccessService.resolvePortalHome(ds, actorUserId);
            return fromHome(
                    home,
                    activeStudentId,
                    activeTab,
                    showAcademics,
                    showAttendance,
                    showHousehold,
                    showSupport,
                    pendingActionCount);
        } catch (RuntimeException ignored) {
            return PortalChromeModel.defaults(false, activeStudentId, activeTab);
        }
    }

    public PortalChromeModel fromHome(
            PortalHomeView home,
            Long activeStudentId,
            String activeTab,
            boolean showAcademics,
            boolean showAttendance,
            boolean showHousehold,
            boolean showSupport,
            int pendingActionCount) {
        if (home == null) {
            return PortalChromeModel.defaults(false, activeStudentId, activeTab);
        }
        boolean studentViewer = home.primaryRole() == ViewerRole.STUDENT;
        String label = studentViewer ? "Student Portal" : "Family Portal";
        return new PortalChromeModel(
                label,
                studentViewer,
                home.linkedStudents(),
                activeStudentId,
                activeTab,
                showAcademics,
                showAttendance,
                showHousehold,
                showSupport,
                pendingActionCount);
    }
}
