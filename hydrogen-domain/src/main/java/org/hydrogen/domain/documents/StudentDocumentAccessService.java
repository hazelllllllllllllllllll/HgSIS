package org.hydrogen.domain.documents;

import static org.hydrogen.domain.documents.StudentDocumentModels.LINK_SUPPORT_PLAN;
import static org.hydrogen.domain.documents.StudentDocumentModels.PERM_CUSTODY_FLAGS_MANAGE;
import static org.hydrogen.domain.documents.StudentDocumentModels.PERM_DOCUMENTS_CONFIDENTIAL;
import static org.hydrogen.domain.documents.StudentDocumentModels.PERM_DOCUMENTS_MANAGE;
import static org.hydrogen.domain.documents.StudentDocumentModels.PERM_DOCUMENTS_VIEW;
import static org.hydrogen.domain.documents.StudentDocumentModels.PERM_ENROLLMENT_CODES_RECORD;
import static org.hydrogen.domain.documents.StudentDocumentModels.PERM_HEALTH_DESK;
import static org.hydrogen.domain.documents.StudentDocumentModels.PERM_HEALTH_IMMUNIZATIONS;

import java.sql.SQLException;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.documents.StudentDocumentModels.ConfidentialityTier;
import org.hydrogen.domain.documents.StudentDocumentModels.DocumentAccessDecision;
import org.hydrogen.domain.documents.StudentDocumentModels.DocumentCategory;
import org.hydrogen.domain.documents.StudentDocumentModels.DocumentSummary;
import org.hydrogen.domain.health.HealthAccessService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.sped.SpedAccessDecision;
import org.hydrogen.domain.sped.SpedAccessService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Three-tier fail-closed confidentiality and legal-hold authorization service for
 * student cumulative folder documents ({@code V082}).
 *
 * <ul>
 *   <li><strong>Tier 1 ({@code tier1_standard}):</strong> requires {@code students.documents_view}
 *       (or {@code students.documents_manage}) + student reach ({@link StudentScopeService});</li>
 *   <li><strong>Tier 2 ({@code tier2_restricted}):</strong> requires Tier 1 access PLUS category-aligned
 *       entitlement ({@code health.immunizations}/{@code health.desk} for health items;
 *       {@code enrollment_codes.record} or {@code students.documents_manage} for residency);</li>
 *   <li><strong>Tier 3 ({@code tier3_confidential}):</strong> requires {@code students.documents_confidential}
 *       (or {@code students.custody_flags_manage} for {@code custody_court_order};
 *       {@link SpedAccessService} full-plan/clinical tier for {@code iep_consent} and
 *       {@code section_504_doc}) + school scope verification;</li>
 *   <li><strong>Legal Hold:</strong> checks active {@code dbo.student_legal_holds} ({@code hold_active = 1})
 *       and {@code dbo.ferpa_inspection_requests} ({@code destruction_hold_active = 1}) from {@code V072}.</li>
 * </ul>
 */
@Service
public class StudentDocumentAccessService {

    private static final int SQL_INVALID_OBJECT_NAME = 208;

    private final StudentScopeService studentScope;
    private final HealthAccessService healthAccess;
    private final SpedAccessService spedAccess;

    @Autowired
    public StudentDocumentAccessService(
            StudentScopeService studentScope,
            ObjectProvider<HealthAccessService> healthAccessProvider,
            ObjectProvider<SpedAccessService> spedAccessProvider) {
        this.studentScope = Objects.requireNonNull(studentScope, "studentScope");
        this.healthAccess = healthAccessProvider != null
                ? healthAccessProvider.getIfAvailable(() -> new HealthAccessService(studentScope))
                : new HealthAccessService(studentScope);
        this.spedAccess = spedAccessProvider != null
                ? spedAccessProvider.getIfAvailable(SpedAccessService::new)
                : new SpedAccessService();
    }

    public StudentDocumentAccessService(
            StudentScopeService studentScope,
            HealthAccessService healthAccess,
            SpedAccessService spedAccess) {
        this.studentScope = Objects.requireNonNull(studentScope, "studentScope");
        this.healthAccess = Objects.requireNonNull(healthAccess, "healthAccess");
        this.spedAccess = Objects.requireNonNull(spedAccess, "spedAccess");
    }

    public StudentDocumentAccessService() {
        this(new StudentScopeService(), new HealthAccessService(new StudentScopeService()), new SpedAccessService());
    }

    /**
     * Evaluates overall document tab permissions and active legal-hold status for {@code actorUserId}
     * on {@code studentId}.
     */
    public DocumentAccessDecision evaluateForStudent(DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || studentId <= 0) {
            return new DocumentAccessDecision(false, false, false, false);
        }
        Optional<Long> schoolIdOpt = findStudentSchoolId(ds, studentId);
        if (schoolIdOpt.isEmpty()) {
            return new DocumentAccessDecision(false, false, false, false);
        }
        long schoolId = schoolIdOpt.get();
        boolean inReach = studentScope.canView(ds, actorUserId, studentId);
        boolean hasSpedFullPlan = spedAccess.evaluateStudentAccess(ds, actorUserId, studentId).tier().canViewFullPlan();

        boolean hasViewPerm = hasAnyPermissionAtSchool(
                ds, actorUserId, schoolId, Set.of(PERM_DOCUMENTS_VIEW, PERM_DOCUMENTS_MANAGE, PERM_DOCUMENTS_CONFIDENTIAL));
        boolean hasManagePerm = hasAnyPermissionAtSchool(ds, actorUserId, schoolId, Set.of(PERM_DOCUMENTS_MANAGE));
        boolean hasConfPerm = hasAnyPermissionAtSchool(ds, actorUserId, schoolId, Set.of(PERM_DOCUMENTS_CONFIDENTIAL));

        boolean canView = (inReach && hasViewPerm)
                || (hasSpedFullPlan && hasAnyPermissionAtSchool(ds, actorUserId, schoolId, Set.of(PERM_DOCUMENTS_VIEW)));
        boolean canManage = inReach && hasManagePerm;
        boolean canViewConfidential = inReach && hasConfPerm;
        boolean legalHoldActive = isLegalHoldActive(ds, studentId);

        return new DocumentAccessDecision(canView, canManage, canViewConfidential, legalHoldActive);
    }

    /**
     * Enforces 3-tier confidentiality, school reach, and category-aligned entitlements for a specific document.
     * Fail-closed on any missing scope, inactive user, or unknown tier/category.
     */
    public boolean canViewDocument(DataSource ds, long actorUserId, DocumentSummary doc) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || doc == null || doc.schoolId() <= 0) {
            return false;
        }
        final DocumentCategory category;
        final ConfidentialityTier storedTier;
        try {
            category = DocumentCategory.fromKey(doc.categoryKey());
            storedTier = ConfidentialityTier.fromKey(doc.confidentialityTier());
        } catch (IllegalArgumentException ex) {
            return false;
        }

        // Defense-in-depth: never honor a stored tier lower than the category's mandatory minimum.
        ConfidentialityTier effectiveTier = ConfidentialityTier.max(storedTier, category.minimumTier());
        long schoolId = doc.schoolId();

        if (doc.studentId() != null) {
            return canViewStudentDocument(ds, actorUserId, doc, doc.studentId(), schoolId, category, effectiveTier);
        }
        if (doc.preEnrollmentPacketId() != null) {
            return canViewPacketDocument(ds, actorUserId, schoolId, category, effectiveTier);
        }
        return false;
    }

    /**
     * Returns {@code true} when {@code actorUserId} reaches {@code studentId} and holds active
     * {@code students.documents_manage} covering the student's school.
     */
    public boolean canManageStudentDocuments(DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || studentId <= 0) {
            return false;
        }
        Optional<Long> schoolIdOpt = findStudentSchoolId(ds, studentId);
        if (schoolIdOpt.isEmpty()) {
            return false;
        }
        return studentScope.canView(ds, actorUserId, studentId)
                && hasAnyPermissionAtSchool(ds, actorUserId, schoolIdOpt.get(), Set.of(PERM_DOCUMENTS_MANAGE));
    }

    /**
     * Returns {@code true} when {@code studentId} has either an active litigation/audit hold in
     * {@code dbo.student_legal_holds} ({@code hold_active = 1}) or an active FERPA inspection
     * destruction hold in {@code dbo.ferpa_inspection_requests} ({@code destruction_hold_active = 1}).
     */
    public boolean isLegalHoldActive(DataSource ds, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (studentId <= 0) {
            return false;
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        if (hasActiveRows(jdbc, """
                SELECT COUNT(*)
                FROM dbo.student_legal_holds
                WHERE student_id = ?
                  AND hold_active = 1
                """, studentId)) {
            return true;
        }
        return hasActiveRows(jdbc, """
                SELECT COUNT(*)
                FROM dbo.ferpa_inspection_requests
                WHERE student_id = ?
                  AND destruction_hold_active = 1
                """, studentId);
    }

    /** School-scoped manage check for pre-enrollment packet attachments prior to promotion. */
    public boolean canManagePacketDocuments(DataSource ds, long actorUserId, long schoolId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || schoolId <= 0) {
            return false;
        }
        return hasAnyPermissionAtSchool(ds, actorUserId, schoolId, Set.of(PERM_DOCUMENTS_MANAGE));
    }

    /** School-scoped promotion check allowing document managers or enrollment registrars to promote packet docs. */
    public boolean canPromotePacketDocuments(DataSource ds, long actorUserId, long schoolId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || schoolId <= 0) {
            return false;
        }
        return hasAnyPermissionAtSchool(
                ds, actorUserId, schoolId, Set.of(PERM_DOCUMENTS_MANAGE, PERM_ENROLLMENT_CODES_RECORD));
    }

    // ---- Internal Tier Evaluation ----------------------------------------------------------------------

    private boolean canViewStudentDocument(
            DataSource ds,
            long actorUserId,
            DocumentSummary doc,
            long studentId,
            long schoolId,
            DocumentCategory category,
            ConfidentialityTier effectiveTier) {
        boolean inReach = studentScope.canView(ds, actorUserId, studentId);

        return switch (effectiveTier) {
            case TIER1_STANDARD ->
                    inReach && hasAnyPermissionAtSchool(
                            ds, actorUserId, schoolId, Set.of(PERM_DOCUMENTS_VIEW, PERM_DOCUMENTS_MANAGE));

            case TIER2_RESTRICTED -> {
                if (!inReach) {
                    yield false;
                }
                boolean hasBaseView = hasAnyPermissionAtSchool(
                        ds, actorUserId, schoolId, Set.of(PERM_DOCUMENTS_VIEW, PERM_DOCUMENTS_MANAGE));
                if (!hasBaseView) {
                    yield false;
                }
                yield switch (category) {
                    case IMMUNIZATION_RECORD, SPORTS_PHYSICAL ->
                            hasAnyPermissionAtSchool(ds, actorUserId, schoolId, Set.of(PERM_HEALTH_IMMUNIZATIONS, PERM_HEALTH_DESK))
                                    || healthAccess.studentAccessFor(ds, actorUserId, studentId).canViewTier2A();
                    case RESIDENCY_PROOF ->
                            hasAnyPermissionAtSchool(ds, actorUserId, schoolId, Set.of(PERM_ENROLLMENT_CODES_RECORD, PERM_DOCUMENTS_MANAGE));
                    default ->
                            hasAnyPermissionAtSchool(ds, actorUserId, schoolId, Set.of(PERM_DOCUMENTS_MANAGE, PERM_DOCUMENTS_CONFIDENTIAL));
                };
            }

            case TIER3_CONFIDENTIAL -> switch (category) {
                case BIRTH_CERTIFICATE ->
                        inReach && hasAnyPermissionAtSchool(ds, actorUserId, schoolId, Set.of(PERM_DOCUMENTS_CONFIDENTIAL));

                case CUSTODY_COURT_ORDER ->
                        inReach && hasAnyPermissionAtSchool(
                                ds, actorUserId, schoolId, Set.of(PERM_DOCUMENTS_CONFIDENTIAL, PERM_CUSTODY_FLAGS_MANAGE));

                case IEP_CONSENT, SECTION_504_DOC -> {
                    if (inReach && hasAnyPermissionAtSchool(ds, actorUserId, schoolId, Set.of(PERM_DOCUMENTS_CONFIDENTIAL))) {
                        yield true;
                    }
                    yield hasSpedFullPlanAccess(ds, actorUserId, studentId, doc);
                }

                default ->
                        inReach && hasAnyPermissionAtSchool(ds, actorUserId, schoolId, Set.of(PERM_DOCUMENTS_CONFIDENTIAL));
            };
        };
    }

    private boolean canViewPacketDocument(
            DataSource ds,
            long actorUserId,
            long schoolId,
            DocumentCategory category,
            ConfidentialityTier effectiveTier) {
        return switch (effectiveTier) {
            case TIER1_STANDARD ->
                    hasAnyPermissionAtSchool(ds, actorUserId, schoolId, Set.of(PERM_DOCUMENTS_VIEW, PERM_DOCUMENTS_MANAGE));

            case TIER2_RESTRICTED -> {
                if (!hasAnyPermissionAtSchool(ds, actorUserId, schoolId, Set.of(PERM_DOCUMENTS_VIEW, PERM_DOCUMENTS_MANAGE))) {
                    yield false;
                }
                yield switch (category) {
                    case IMMUNIZATION_RECORD, SPORTS_PHYSICAL ->
                            hasAnyPermissionAtSchool(ds, actorUserId, schoolId, Set.of(PERM_HEALTH_IMMUNIZATIONS, PERM_HEALTH_DESK));
                    case RESIDENCY_PROOF ->
                            hasAnyPermissionAtSchool(ds, actorUserId, schoolId, Set.of(PERM_ENROLLMENT_CODES_RECORD, PERM_DOCUMENTS_MANAGE));
                    default ->
                            hasAnyPermissionAtSchool(ds, actorUserId, schoolId, Set.of(PERM_DOCUMENTS_MANAGE, PERM_DOCUMENTS_CONFIDENTIAL));
                };
            }

            case TIER3_CONFIDENTIAL -> switch (category) {
                case CUSTODY_COURT_ORDER ->
                        hasAnyPermissionAtSchool(ds, actorUserId, schoolId, Set.of(PERM_DOCUMENTS_CONFIDENTIAL, PERM_CUSTODY_FLAGS_MANAGE));
                default ->
                        hasAnyPermissionAtSchool(ds, actorUserId, schoolId, Set.of(PERM_DOCUMENTS_CONFIDENTIAL));
            };
        };
    }

    private boolean hasSpedFullPlanAccess(DataSource ds, long actorUserId, long studentId, DocumentSummary doc) {
        SpedAccessDecision decision;
        if (LINK_SUPPORT_PLAN.equals(doc.linkedEntityKind()) && doc.linkedEntityId() != null) {
            decision = spedAccess.evaluatePlanAccess(ds, actorUserId, studentId, doc.linkedEntityId());
        } else {
            decision = spedAccess.evaluateStudentAccess(ds, actorUserId, studentId);
        }
        return decision.tier().canViewFullPlan();
    }

    boolean hasAnyPermissionAtSchool(DataSource ds, long actorUserId, long schoolId, Set<String> permissionKeys) {
        if (actorUserId <= 0 || schoolId <= 0 || permissionKeys == null || permissionKeys.isEmpty()) {
            return false;
        }
        String placeholders = String.join(", ", java.util.Collections.nCopies(permissionKeys.size(), "?"));
        Object[] params = new Object[2 + permissionKeys.size()];
        params[0] = actorUserId;
        params[1] = schoolId;
        int idx = 2;
        for (String key : permissionKeys) {
            params[idx++] = key;
        }
        Long count = JdbcClient.create(ds)
                .sql("""
                        SELECT COUNT(*)
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.role_permissions AS rp ON rp.role_id = ura.role_id
                        JOIN dbo.users AS u ON u.id = ura.user_id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND u.status = N'active'
                          AND (ura.school_id IS NULL OR ura.school_id = ?)
                          AND rp.permission_key COLLATE DATABASE_DEFAULT IN (""" + placeholders + ")")
                .params(params)
                .query(Long.class)
                .single();
        return count != null && count > 0;
    }

    private Optional<Long> findStudentSchoolId(DataSource ds, long studentId) {
        return JdbcClient.create(ds)
                .sql("SELECT school_id FROM dbo.students WHERE id = ?")
                .param(studentId)
                .query(Long.class)
                .optional();
    }

    private static boolean hasActiveRows(JdbcClient jdbc, String sql, long studentId) {
        try {
            Long count = jdbc.sql(sql).param(studentId).query(Long.class).single();
            return count != null && count > 0;
        } catch (DataAccessException ex) {
            if (isMissingObject(ex)) {
                return false;
            }
            throw ex;
        }
    }

    private static boolean isMissingObject(Throwable ex) {
        for (Throwable cur = ex; cur != null; cur = cur.getCause()) {
            if (cur instanceof SQLException sqlEx && sqlEx.getErrorCode() == SQL_INVALID_OBJECT_NAME) {
                return true;
            }
        }
        return false;
    }
}
