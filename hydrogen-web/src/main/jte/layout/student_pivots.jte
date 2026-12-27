@import org.hydrogen.web.ui.shell.UiShellContext
@import org.hydrogen.web.students.StudentFrame
@param long studentId
@param String qSuffix = ""
@param String current
<%-- Student record pivots: primary tabs inline on one row, with secondary tabs in a keyboard-accessible More
     overflow menu. Every module-backed tab is gated on UiShellContext.isModuleActive(...) for zero-leakage
     modular licensing and Crossover Mode. If a secondary tab is currently active, it is promoted onto the
     primary row right before More so the active page is always highlighted with aria-current="page". --%>
!{
    String c = current == null ? "" : current;
    boolean isMtssStandalone = UiShellContext.isMtssStandalone();
    boolean modCoreSis = UiShellContext.isModuleActive("core_sis");
    boolean modSpecialEd = UiShellContext.isModuleActive("special_ed");
    boolean modMtss = UiShellContext.isModuleActive("mtss");
    boolean modBehavior = UiShellContext.isModuleActive("behavior");
    boolean modHealth = UiShellContext.isModuleActive("health");
    boolean modCounseling = UiShellContext.isModuleActive("counseling");
    boolean modTransportation = UiShellContext.isModuleActive("transportation");
    boolean modCafeteria = UiShellContext.isModuleActive("cafeteria");
    boolean modFees = UiShellContext.isModuleActive("fees");
    boolean modAssets = UiShellContext.isModuleActive("assets");
    String reqPath = UiShellContext.currentRequestPath();
    boolean mtssTabActive = "mtss".equals(c) || reqPath.contains("/counseling/mtss");
    boolean ewsTabActive = "ews".equals(c) || reqPath.contains("/counseling/ews");
    boolean counselingDirectActive = !mtssTabActive && !ewsTabActive && "counseling".equals(c);
    boolean assessmentsTabActive = isMtssStandalone && ("assessments".equals(c) || reqPath.contains("/assessments"));
    boolean behaviorTabActive = isMtssStandalone && ("discipline".equals(c) || reqPath.contains("/discipline") || reqPath.contains("/pbis"));
    boolean counselingTabActive = isMtssStandalone && !mtssTabActive && !ewsTabActive && ("counseling".equals(c) || reqPath.contains("/counseling"));
    boolean documentsTabActive = isMtssStandalone && ("documents".equals(c) || reqPath.contains("/documents"));
    boolean portalTabActive = isMtssStandalone && ("portal-access".equals(c) || reqPath.contains("/portal-access"));
    boolean overviewTabActive = isMtssStandalone && ("record".equals(c)
            || (!mtssTabActive && !ewsTabActive && !assessmentsTabActive && !behaviorTabActive
                && !counselingTabActive && !documentsTabActive && !portalTabActive));
    var nav = UiShellContext.navigation();
    boolean canDiscipline = modBehavior && ("discipline".equals(c) || nav == null || nav.hasModule("Discipline"));
    boolean canHealth = modHealth && ("health".equals(c) || nav == null || nav.hasModule("Health")
            || StudentFrame.canViewStudentHealth(studentId));
    boolean canCounseling = modCounseling && ("counseling".equals(c) || nav == null || nav.hasModule("Counseling"));
    boolean canTransportation = modTransportation && ("transportation".equals(c) || nav == null || nav.hasModule("Transportation"));
    boolean canCafeteria = modCafeteria && ("cafeteria".equals(c) || nav == null || nav.hasModule("Cafeteria"));
    boolean canFees = modFees && ("fees".equals(c) || nav == null || nav.hasModule("Fees"));
    boolean canAssets = modAssets && ("assets".equals(c) || nav == null || nav.hasModule("Assets"));
    boolean canViewStudentDocuments = "documents".equals(c) || nav == null
            || StudentFrame.canViewStudentDocuments(studentId);
    boolean canPortalAccess = "portal-access".equals(c) || nav == null
            || StudentFrame.canViewStudentPortalAccess(studentId);
    String activeSecondaryLabel = null;
    String activeSecondaryPath = null;
    if ("enrollments".equals(c) && modCoreSis) {
        activeSecondaryLabel = "Enrollment";
        activeSecondaryPath = "enrollments";
    } else if (mtssTabActive && modCoreSis && modMtss) {
        activeSecondaryLabel = "MTSS & IRIP";
        activeSecondaryPath = "counseling/mtss";
    } else if (ewsTabActive && modCoreSis && modMtss) {
        activeSecondaryLabel = "Early Warning";
        activeSecondaryPath = "counseling/ews";
    } else if ("discipline".equals(c) && modBehavior) {
        activeSecondaryLabel = "Discipline";
        activeSecondaryPath = "discipline";
    } else if ("health".equals(c) && modHealth) {
        activeSecondaryLabel = "Health";
        activeSecondaryPath = "health";
    } else if (counselingDirectActive && modCounseling) {
        activeSecondaryLabel = "Counseling";
        activeSecondaryPath = "counseling";
    } else if ("transportation".equals(c) && modTransportation) {
        activeSecondaryLabel = "Transportation";
        activeSecondaryPath = "transportation";
    } else if ("cafeteria".equals(c) && modCafeteria) {
        activeSecondaryLabel = "Cafeteria";
        activeSecondaryPath = "cafeteria";
    } else if ("fees".equals(c) && modFees) {
        activeSecondaryLabel = "Fees";
        activeSecondaryPath = "fees";
    } else if ("assets".equals(c) && modAssets) {
        activeSecondaryLabel = "Devices";
        activeSecondaryPath = "assets";
    } else if ("documents".equals(c)) {
        activeSecondaryLabel = "Documents";
        activeSecondaryPath = "documents";
    } else if ("portal-access".equals(c)) {
        activeSecondaryLabel = "Portal access";
        activeSecondaryPath = "portal-access";
    } else if ("history".equals(c)) {
        activeSecondaryLabel = "History";
        activeSecondaryPath = "history";
    }
}
@if (isMtssStandalone)
    @template.layout.pivot(label = "Overview", href = "/students/" + studentId + "/record" + qSuffix, current = overviewTabActive)
    @if (modMtss)
        @template.layout.pivot(label = "MTSS & IRIP", href = "/students/" + studentId + "/counseling/mtss" + qSuffix, current = mtssTabActive)
        @template.layout.pivot(label = "Early Warning", href = "/students/" + studentId + "/counseling/ews" + qSuffix, current = ewsTabActive)
    @endif
    @if (modCoreSis || modMtss)
        @template.layout.pivot(label = "Assessments", href = "/students/" + studentId + "/assessments" + qSuffix, current = assessmentsTabActive)
    @endif
    @if (modBehavior)
        @template.layout.pivot(label = "Behavior & PBIS", href = "/students/" + studentId + "/discipline" + qSuffix, current = behaviorTabActive)
    @endif
    @if (modCounseling)
        @template.layout.pivot(label = "Counseling", href = "/students/" + studentId + "/counseling" + qSuffix, current = counselingTabActive)
    @endif
    @if (canViewStudentDocuments)
        @template.layout.pivot(label = "Documents", href = "/students/" + studentId + "/documents" + qSuffix, current = documentsTabActive)
    @endif
    @if (canPortalAccess)
        @template.layout.pivot(label = "Family Portal", href = "/students/" + studentId + "/portal-access" + qSuffix, current = portalTabActive)
    @endif
@else
    @template.layout.pivot(label = "Demographics", href = "/students/" + studentId + "/record" + qSuffix, current = "record".equals(c))
    @if (modCoreSis)
        @template.layout.pivot(label = "Attendance", href = "/students/" + studentId + "/attendance" + qSuffix, current = "attendance".equals(c))
        @template.layout.pivot(label = "Schedule", href = "/students/" + studentId + "/schedule" + qSuffix, current = "schedule".equals(c))
    @endif
    @template.layout.pivot(label = "Parents & Guardians", href = "/students/" + studentId + "/guardians" + qSuffix, current = "guardians".equals(c))
    @if (modSpecialEd)
        @template.layout.pivot(label = "IEP / 504 Plans", href = "/students/" + studentId + "/sped" + qSuffix, current = "plans".equals(c) || "sped".equals(c))
    @endif
    @if (modCoreSis)
        @template.layout.pivot(label = "Transcript", href = "/students/" + studentId + "/transcript" + qSuffix, current = "transcript".equals(c))
    @endif
    @if (!modCoreSis && modMtss)
        @template.layout.pivot(label = "MTSS & IRIP", href = "/students/" + studentId + "/counseling/mtss" + qSuffix, current = mtssTabActive)
        @template.layout.pivot(label = "Early Warning", href = "/students/" + studentId + "/counseling/ews" + qSuffix, current = ewsTabActive)
    @endif
    @if (activeSecondaryLabel != null)
        @template.layout.pivot(label = activeSecondaryLabel, href = "/students/" + studentId + "/" + activeSecondaryPath + qSuffix, current = true)
    @endif
    <details class="b3c-pivots__more b3c-pivots-more">
        <summary class="app-pivot">More ▾</summary>
        <div class="b3c-pivots__menu">
            @if (modCoreSis && !"enrollments".equals(c))<a href="/students/${studentId}/enrollments${qSuffix}">Enrollment</a>@endif
            @if (modCoreSis && modMtss && !mtssTabActive)<a href="/students/${studentId}/counseling/mtss${qSuffix}">MTSS &amp; IRIP</a>@endif
            @if (modCoreSis && modMtss && !ewsTabActive)<a href="/students/${studentId}/counseling/ews${qSuffix}">Early Warning</a>@endif
            @if (!"discipline".equals(c) && canDiscipline)<a href="/students/${studentId}/discipline${qSuffix}">Discipline</a>@endif
            @if (!"health".equals(c) && canHealth)<a href="/students/${studentId}/health${qSuffix}">Health</a>@endif
            @if (!counselingDirectActive && canCounseling)<a href="/students/${studentId}/counseling${qSuffix}">Counseling</a>@endif
            @if (!"transportation".equals(c) && canTransportation)<a href="/students/${studentId}/transportation${qSuffix}">Transportation</a>@endif
            @if (!"cafeteria".equals(c) && canCafeteria)<a href="/students/${studentId}/cafeteria${qSuffix}">Cafeteria</a>@endif
            @if (!"fees".equals(c) && canFees)<a href="/students/${studentId}/fees${qSuffix}">Fees</a>@endif
            @if (!"assets".equals(c) && canAssets)<a href="/students/${studentId}/assets${qSuffix}">Devices</a>@endif
            @if (!"documents".equals(c) && canViewStudentDocuments)<a href="/students/${studentId}/documents${qSuffix}">Documents</a>@endif
            @if (!"portal-access".equals(c) && canPortalAccess)<a href="/students/${studentId}/portal-access${qSuffix}">Portal access</a>@endif
            @if (!"history".equals(c))<a href="/students/${studentId}/history${qSuffix}">History</a>@endif
        </div>
    </details>
@endif
