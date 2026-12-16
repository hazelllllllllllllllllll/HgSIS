package org.hydrogen.domain.printing;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.documents.AveryMailingLabelsDocument;
import org.hydrogen.documents.AveryMailingLabelsDocument.LabelEntry;
import org.hydrogen.documents.AveryMailingLabelsDocument.LabelFormat;
import org.hydrogen.documents.AveryMailingLabelsDocument.LabelMode;
import org.hydrogen.documents.MailMergeLettersDocument;
import org.hydrogen.documents.MailMergeLettersDocument.LetterPage;
import org.hydrogen.documents.PhotoIdBadgeSheetDocument;
import org.hydrogen.documents.PhotoIdBadgeSheetDocument.BadgeCard;
import org.hydrogen.documents.PhotoIdBadgeSheetDocument.BadgeLayout;
import org.hydrogen.documents.PrintStudioRenderer;
import org.hydrogen.domain.ferpa.FerpaComplianceModels;
import org.hydrogen.domain.ferpa.FerpaComplianceModels.StudentEligibility;
import org.hydrogen.domain.ferpa.FerpaComplianceService;
import org.hydrogen.domain.outreach.OutreachComplianceGuard;
import org.hydrogen.domain.portals.GuardianPortalFlags;
import org.hydrogen.domain.printing.PrintStudioModels.LetterTemplateRow;
import org.hydrogen.domain.printing.PrintStudioModels.OptionItem;
import org.hydrogen.domain.printing.PrintStudioModels.PrintStudioSnapshot;
import org.hydrogen.domain.printing.PrintStudioModels.SaveLetterTemplateCommand;
import org.hydrogen.domain.printing.PrintStudioModels.StudioFilter;
import org.hydrogen.domain.printing.PrintStudioModels.StudioStudentPreview;
import org.hydrogen.domain.roles.PermissionCatalog;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.roles.StudentScopeService.ScopeFilter;
import org.hydrogen.domain.search.StudentPhotoService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Domain service for Print Studio: CR80 Student Photo ID Badges, Avery 5160/5163 Mailing &amp; Folder
 * Labels, and Batch Personalized #10 Envelope Mail-Merge Letters ({@code V059}).
 *
 * <p><b>Security &amp; Privacy Invariants:</b>
 * <ul>
 *   <li>Every student query and dropdown strictly enforces {@link StudentScopeService#viewFilter(DataSource, long)}.</li>
 *   <li>All writes to {@code dbo.print_letter_templates} execute inside {@link ActorContextConnection}
 *       so SQL Server's set-based audit trigger captures {@code sis_actor_user_id}.</li>
 *   <li>Zero N+1 queries: all student enrichments execute in batched {@code IN (...)} chunks of 200,
 *       and batch PDF runs are capped at {@value #MAX_BATCH_STUDENTS} students.</li>
 *   <li>NEVER reads Tier-3 confidential data (health/clinical, SpEd/IEP, McKinney-Vento/stability,
 *       discipline, or meal eligibility).</li>
 * </ul>
 */
@Service
public class PrintStudioService {

    public static final int MAX_BATCH_STUDENTS = 1_000;
    public static final int MAX_PREVIEW_STUDENTS = 100;

    private static final int BATCH_CHUNK_SIZE = 200;
    private static final int SQL_INVALID_OBJECT_NAME = 208;
    private static final int SQL_UNIQUE_VIOLATION = 2627;
    private static final int SQL_DUPLICATE_KEY = 2601;

    private static final int MAX_TEMPLATE_KEY_LENGTH = 64;
    private static final int MAX_TEMPLATE_NAME_LENGTH = 140;
    private static final int MAX_SUBJECT_LENGTH = 200;
    private static final int MAX_BODY_LENGTH = 20_000;

    private static final String UNASSIGNED = "Unassigned";
    private static final String MIME_JPEG = "image/jpeg";
    private static final String MIME_PNG = "image/png";

    private static final Set<String> ALLOWED_CATEGORIES = Set.of(
            "welcome", "attendance", "academic", "enrollment", "general");
    private static final Pattern SLUG_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9_-]{1,63}$");
    private static final Pattern MERGE_TOKEN_PATTERN = Pattern.compile("\\{\\{\\s*([a-zA-Z0-9_]+)\\s*\\}\\}");
    private static final Pattern PARAGRAPH_SPLIT = Pattern.compile("\\r?\\n\\s*\\r?\\n");
    private static final DateTimeFormatter LONG_DATE = DateTimeFormatter.ofPattern("MMMM d, yyyy", Locale.US);

    private final StudentScopeService studentScope;
    private final StudentPhotoService studentPhotoService;
    private final PrintStudioRenderer renderer;
    private final Clock clock;
    private final FerpaComplianceService ferpaService;

    @Autowired
    public PrintStudioService(StudentScopeService studentScope, StudentPhotoService studentPhotoService) {
        this(studentScope, studentPhotoService, new PrintStudioRenderer(), Clock.systemUTC(), new FerpaComplianceService());
    }

    public PrintStudioService(
            StudentScopeService studentScope,
            StudentPhotoService studentPhotoService,
            PrintStudioRenderer renderer,
            Clock clock) {
        this(studentScope, studentPhotoService, renderer, clock, new FerpaComplianceService());
    }

    public PrintStudioService(
            StudentScopeService studentScope,
            StudentPhotoService studentPhotoService,
            PrintStudioRenderer renderer,
            Clock clock,
            FerpaComplianceService ferpaService) {
        this.studentScope = Objects.requireNonNull(studentScope, "studentScope");
        this.studentPhotoService = Objects.requireNonNull(studentPhotoService, "studentPhotoService");
        this.renderer = Objects.requireNonNull(renderer, "renderer");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.ferpaService = Objects.requireNonNull(ferpaService, "ferpaService");
    }

    public PrintStudioService() {
        this(new StudentScopeService(), new StudentPhotoService(), new PrintStudioRenderer(), Clock.systemUTC(), new FerpaComplianceService());
    }

    // ---- Permission Check -------------------------------------------------------------------------------

    /**
     * Returns {@code true} if {@code actorUserId} is an active user with an active, non-ended role
     * assignment holding {@code printing.mail_merge}, {@code students.edit_details}, or
     * {@code district.settings}.
     */
    public boolean canUseStudio(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0) {
            return false;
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
                          AND u.status COLLATE DATABASE_DEFAULT = N'active'
                          AND rp.permission_key COLLATE DATABASE_DEFAULT IN (?, ?, ?)
                        """)
                .params(
                        actorUserId,
                        PrintStudioModels.PERM_MAIL_MERGE,
                        PermissionCatalog.STUDENTS_EDIT_DETAILS,
                        PermissionCatalog.DISTRICT_SETTINGS)
                .query(Long.class)
                .single();
        return count != null && count > 0;
    }

    // ---- Studio Snapshot & Filter Options ---------------------------------------------------------------

    /**
     * Loads scoped dropdown options, active {@code dbo.print_letter_templates}, up to 100 matched
     * student preview rows, and exact total/photo/address counts for Print Studio.
     */
    public PrintStudioSnapshot loadStudioSnapshot(DataSource ds, long actorUserId, StudioFilter rawFilter) {
        Objects.requireNonNull(ds, "ds");
        boolean authorized = canUseStudio(ds, actorUserId);
        if (!authorized) {
            return new PrintStudioSnapshot(
                    List.of(), List.of(), List.of(), List.of(), List.of(), 0, 0, 0, false);
        }

        StudioFilter filter = normalizeFilter(rawFilter);
        JdbcClient jdbc = JdbcClient.create(ds);
        List<LetterTemplateRow> templates = loadActiveTemplates(jdbc);

        ScopeFilter scope = studentScope.viewFilter(ds, actorUserId);
        if (scope.isNone()) {
            return new PrintStudioSnapshot(
                    List.of(), List.of(), List.of(), templates, List.of(), 0, 0, 0, true);
        }

        Long currentYearId = resolveCurrentSchoolYearId(jdbc);
        List<OptionItem> schools = loadScopedSchools(jdbc, scope);
        List<OptionItem> grades = loadScopedGrades(jdbc, scope, currentYearId, filter.schoolId());
        List<OptionItem> homerooms = currentYearId == null
                ? List.of()
                : loadScopedHomerooms(jdbc, scope, currentYearId, filter.schoolId());

        MatchCounts counts = countMatchedStudents(jdbc, scope, currentYearId, filter);
        if (counts.totalMatched() == 0) {
            return new PrintStudioSnapshot(
                    schools, grades, homerooms, templates, List.of(), 0, 0, 0, true);
        }

        List<BaseStudent> previewStudents = loadBaseStudents(jdbc, scope, currentYearId, filter, MAX_PREVIEW_STUDENTS);
        List<Long> previewIds = previewStudents.stream().map(BaseStudent::studentId).toList();

        LocalDate today = today();
        Map<Long, String> homeroomsByStudent = loadHomeroomsBatched(jdbc, previewIds, currentYearId);
        Set<Long> photoIds = studentPhotoService.findStudentIdsWithPhotos(ds, previewIds);
        Set<Long> photoOptOutIds = ferpaService.findDirectoryOptedOutStudentIds(
                ds, previewIds, FerpaComplianceModels.USE_KEY_STUDENT_PHOTOS);
        Map<Long, StudentEligibility> eligibilityByStudent = ferpaService.loadStudentEligibilityBatch(ds, previewIds);
        Set<String> activeWaivers = ferpaService.loadActiveWaiverPairs(ds, previewIds, today);
        Map<Long, HouseholdAddress> addressesByStudent = loadPrimaryAddressesBatched(
                jdbc, previewIds, eligibilityByStudent, activeWaivers, today);

        List<StudioStudentPreview> previews = new ArrayList<>(previewStudents.size());
        for (BaseStudent st : previewStudents) {
            HouseholdAddress addr = addressesByStudent.get(st.studentId());
            previews.add(new StudioStudentPreview(
                    st.studentId(),
                    st.displayName(),
                    st.localId(),
                    st.gradeLevel(),
                    st.schoolName(),
                    homeroomsByStudent.getOrDefault(st.studentId(), UNASSIGNED),
                    photoIds.contains(st.studentId()),
                    addr == null ? "" : addr.singleLineSummary(),
                    photoOptOutIds.contains(st.studentId())));
        }

        return new PrintStudioSnapshot(
                schools,
                grades,
                homerooms,
                templates,
                previews,
                counts.totalMatched(),
                counts.withPhotos(),
                counts.withAddresses(),
                true);
    }

    // ---- Letter Template CRUD ---------------------------------------------------------------------------

    /**
     * Validates and inserts or updates a mail-merge letter template in {@code dbo.print_letter_templates}
     * via {@link ActorContextConnection}.
     */
    public LetterTemplateRow saveLetterTemplate(
            DataSource ds, long actorUserId, SaveLetterTemplateCommand command) {
        Objects.requireNonNull(ds, "ds");
        requireStudioAccess(ds, actorUserId);
        if (command == null) {
            throw new IllegalArgumentException("SaveLetterTemplateCommand is required");
        }

        String templateKey = validateSlug(command.templateKey());
        String name = requireTrimmed(command.name(), "Template name", MAX_TEMPLATE_NAME_LENGTH);
        String category = validateCategory(command.category());
        String subjectLine = requireTrimmed(command.subjectLine(), "Subject line", MAX_SUBJECT_LENGTH);
        String bodyTemplate = validateBody(command.bodyTemplate());
        boolean includeReturnAddress = command.includeReturnAddress();
        Long existingId = (command.id() != null && command.id() > 0) ? command.id() : null;

        try {
            long savedId = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                if (existingId == null) {
                    try (PreparedStatement ps = conn.prepareStatement("""
                            INSERT INTO dbo.print_letter_templates
                                (template_key, name, category, subject_line, body_template,
                                 include_return_address, active, updated_by_user_id)
                            VALUES (?, ?, ?, ?, ?, ?, 1, ?)
                            """, Statement.RETURN_GENERATED_KEYS)) {
                        ps.setString(1, templateKey);
                        ps.setString(2, name);
                        ps.setString(3, category);
                        ps.setString(4, subjectLine);
                        ps.setString(5, bodyTemplate);
                        ps.setBoolean(6, includeReturnAddress);
                        ps.setLong(7, actorUserId);
                        ps.executeUpdate();
                        try (ResultSet keys = ps.getGeneratedKeys()) {
                            if (!keys.next()) {
                                throw new SQLException("Failed to read generated id from dbo.print_letter_templates");
                            }
                            return keys.getLong(1);
                        }
                    }
                } else {
                    try (PreparedStatement ps = conn.prepareStatement("""
                            UPDATE dbo.print_letter_templates
                            SET template_key = ?,
                                name = ?,
                                category = ?,
                                subject_line = ?,
                                body_template = ?,
                                include_return_address = ?,
                                active = 1,
                                updated_by_user_id = ?,
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)) {
                        ps.setString(1, templateKey);
                        ps.setString(2, name);
                        ps.setString(3, category);
                        ps.setString(4, subjectLine);
                        ps.setString(5, bodyTemplate);
                        ps.setBoolean(6, includeReturnAddress);
                        ps.setLong(7, actorUserId);
                        ps.setLong(8, existingId);
                        int updated = ps.executeUpdate();
                        if (updated == 0) {
                            throw new IllegalArgumentException("Letter template not found: " + existingId);
                        }
                        return existingId;
                    }
                }
            });
            return loadTemplateById(JdbcClient.create(ds), savedId, false);
        } catch (SQLException ex) {
            if (ex.getErrorCode() == SQL_UNIQUE_VIOLATION || ex.getErrorCode() == SQL_DUPLICATE_KEY) {
                throw new IllegalArgumentException(
                        "A letter template with key '" + templateKey + "' already exists.", ex);
            }
            throw new IllegalStateException("Failed to save print letter template", ex);
        }
    }

    /**
     * Soft-deactivates ({@code active = 0}) a letter template in {@code dbo.print_letter_templates}
     * via {@link ActorContextConnection}.
     */
    public void deleteLetterTemplate(DataSource ds, long actorUserId, long templateId) {
        Objects.requireNonNull(ds, "ds");
        requireStudioAccess(ds, actorUserId);
        if (templateId <= 0) {
            throw new IllegalArgumentException("templateId must be positive");
        }
        try {
            new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.print_letter_templates
                        SET active = 0,
                            updated_by_user_id = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                          AND active = 1
                        """)) {
                    ps.setLong(1, actorUserId);
                    ps.setLong(2, templateId);
                    return ps.executeUpdate();
                }
            });
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to deactivate letter template " + templateId, ex);
        }
    }

    // ---- 1. CR80 Student Photo ID Badges PDF ------------------------------------------------------------

    /**
     * Loads up to {@value #MAX_BATCH_STUDENTS} scoped students, enriches homerooms and validated
     * JPEG/PNG portraits in batches of 200, and renders a CR80 Photo ID Badge PDF.
     */
    public byte[] renderBadgesPdf(
            DataSource ds,
            long actorUserId,
            StudioFilter filter,
            String districtName,
            String schoolYearLabel,
            String layoutMode,
            boolean includeBarcode) {
        return renderBadgesPdf(ds, actorUserId, filter, districtName, schoolYearLabel, layoutMode, includeBarcode, false);
    }

    /**
     * Renders a CR80 Photo ID Badge PDF, optionally excluding students who have opted out of
     * {@code student_photos} or {@code all_directory} (used for external/directory packets while keeping
     * internal school ID badges available).
     */
    public byte[] renderBadgesPdf(
            DataSource ds,
            long actorUserId,
            StudioFilter filter,
            String districtName,
            String schoolYearLabel,
            String layoutMode,
            boolean includeBarcode,
            boolean excludeDirectoryOptOuts) {
        PhotoIdBadgeSheetDocument doc = buildBadgesDocument(
                ds, actorUserId, filter, districtName, schoolYearLabel, layoutMode, includeBarcode, excludeDirectoryOptOuts);
        return renderer.renderBadgesPdf(doc);
    }

    /** Returns the subset of {@code studentIds} opted out of {@code student_photos} or {@code all_directory}. */
    public Set<Long> findDirectoryPhotoOptedOutStudentIds(DataSource ds, Collection<Long> studentIds) {
        return ferpaService.findDirectoryOptedOutStudentIds(ds, studentIds, FerpaComplianceModels.USE_KEY_STUDENT_PHOTOS);
    }

    PhotoIdBadgeSheetDocument buildBadgesDocument(
            DataSource ds,
            long actorUserId,
            StudioFilter rawFilter,
            String districtName,
            String schoolYearLabel,
            String layoutMode,
            boolean includeBarcode) {
        return buildBadgesDocument(
                ds, actorUserId, rawFilter, districtName, schoolYearLabel, layoutMode, includeBarcode, false);
    }

    PhotoIdBadgeSheetDocument buildBadgesDocument(
            DataSource ds,
            long actorUserId,
            StudioFilter rawFilter,
            String districtName,
            String schoolYearLabel,
            String layoutMode,
            boolean includeBarcode,
            boolean excludeDirectoryOptOuts) {
        Objects.requireNonNull(ds, "ds");
        requireStudioAccess(ds, actorUserId);

        StudioFilter filter = normalizeFilter(rawFilter);
        JdbcClient jdbc = JdbcClient.create(ds);
        SchoolYearInfo currentYear = resolveCurrentSchoolYear(jdbc);
        Long currentYearId = currentYear != null ? currentYear.id() : null;
        String resolvedYearLabel = !nz(schoolYearLabel).isEmpty()
                ? nz(schoolYearLabel)
                : (currentYear != null ? currentYear.name() : "");
        String resolvedDistrict = resolveDistrictName(jdbc, districtName);
        BadgeLayout layout = parseBadgeLayout(layoutMode);

        ScopeFilter scope = studentScope.viewFilter(ds, actorUserId);
        if (scope.isNone()) {
            return new PhotoIdBadgeSheetDocument(
                    resolvedDistrict, resolvedYearLabel, today(), layout, includeBarcode, List.of());
        }

        List<BaseStudent> students = loadBaseStudents(jdbc, scope, currentYearId, filter, MAX_BATCH_STUDENTS);
        if (students.isEmpty()) {
            return new PhotoIdBadgeSheetDocument(
                    resolvedDistrict, resolvedYearLabel, today(), layout, includeBarcode, List.of());
        }

        if (excludeDirectoryOptOuts) {
            List<Long> allIds = students.stream().map(BaseStudent::studentId).toList();
            Set<Long> optedOutIds = ferpaService.findDirectoryOptedOutStudentIds(
                    ds, allIds, FerpaComplianceModels.USE_KEY_STUDENT_PHOTOS);
            if (!optedOutIds.isEmpty()) {
                students = students.stream()
                        .filter(st -> !optedOutIds.contains(st.studentId()))
                        .toList();
            }
            if (students.isEmpty()) {
                return new PhotoIdBadgeSheetDocument(
                        resolvedDistrict, resolvedYearLabel, today(), layout, includeBarcode, List.of());
            }
        }

        List<Long> studentIds = students.stream().map(BaseStudent::studentId).toList();
        Map<Long, String> homeroomsByStudent = loadHomeroomsBatched(jdbc, studentIds, currentYearId);
        Set<Long> photoStudentIds = studentPhotoService.findStudentIdsWithPhotos(ds, studentIds);
        Map<Long, RawPhoto> photosByStudent = loadEmbeddablePhotosBatched(jdbc, photoStudentIds);

        List<BadgeCard> cards = new ArrayList<>(students.size());
        for (BaseStudent st : students) {
            RawPhoto photo = photosByStudent.get(st.studentId());
            String contentType = photo == null ? "" : photo.contentType();
            byte[] photoBytes = photo == null ? new byte[0] : photo.bytes();
            String homeroom = homeroomsByStudent.getOrDefault(st.studentId(), "");
            if (UNASSIGNED.equalsIgnoreCase(homeroom)) {
                homeroom = "";
            }
            cards.add(new BadgeCard(
                    st.displayName(),
                    st.localId(),
                    st.gradeLevel(),
                    st.schoolName(),
                    homeroom,
                    st.initials(),
                    contentType,
                    photoBytes));
        }

        return new PhotoIdBadgeSheetDocument(
                resolvedDistrict, resolvedYearLabel, today(), layout, includeBarcode, cards);
    }

    // ---- 2. Avery 5160 & 5163 Mailing / Folder Labels PDF -----------------------------------------------

    /**
     * Loads up to {@value #MAX_BATCH_STUDENTS} scoped students and their primary guardian/household
     * mailing addresses in batches of 200, and renders an Avery 5160 or Avery 5163 label sheet PDF.
     */
    public byte[] renderLabelsPdf(
            DataSource ds,
            long actorUserId,
            StudioFilter filter,
            String labelFormat,
            String labelMode) {
        return renderLabelsPdf(ds, actorUserId, filter, labelFormat, labelMode, false, false);
    }

    /**
     * Loads up to {@value #MAX_BATCH_STUDENTS} scoped students and renders an Avery 5160 or
     * Avery 5163 label sheet PDF with optional missing-address skipping and household sibling
     * deduplication (applied in {@link LabelMode#HOUSEHOLD_MAILING} mode).
     */
    public byte[] renderLabelsPdf(
            DataSource ds,
            long actorUserId,
            StudioFilter filter,
            String labelFormat,
            String labelMode,
            boolean skipMissingAddress,
            boolean deduplicateHouseholds) {
        AveryMailingLabelsDocument doc = buildLabelsDocument(
                ds, actorUserId, filter, labelFormat, labelMode, skipMissingAddress, deduplicateHouseholds);
        return renderer.renderLabelsPdf(doc);
    }

    AveryMailingLabelsDocument buildLabelsDocument(
            DataSource ds,
            long actorUserId,
            StudioFilter rawFilter,
            String labelFormatRaw,
            String labelModeRaw) {
        return buildLabelsDocument(ds, actorUserId, rawFilter, labelFormatRaw, labelModeRaw, false, false);
    }

    AveryMailingLabelsDocument buildLabelsDocument(
            DataSource ds,
            long actorUserId,
            StudioFilter rawFilter,
            String labelFormatRaw,
            String labelModeRaw,
            boolean skipMissingAddress,
            boolean deduplicateHouseholds) {
        Objects.requireNonNull(ds, "ds");
        requireStudioAccess(ds, actorUserId);

        StudioFilter filter = normalizeFilter(rawFilter);
        LabelFormat format = parseLabelFormat(labelFormatRaw);
        LabelMode mode = parseLabelMode(labelModeRaw);

        ScopeFilter scope = studentScope.viewFilter(ds, actorUserId);
        if (scope.isNone()) {
            return new AveryMailingLabelsDocument(format, mode, today(), List.of());
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        Long currentYearId = resolveCurrentSchoolYearId(jdbc);
        List<BaseStudent> students = loadBaseStudents(jdbc, scope, currentYearId, filter, MAX_BATCH_STUDENTS);
        if (students.isEmpty()) {
            return new AveryMailingLabelsDocument(format, mode, today(), List.of());
        }

        List<Long> studentIds = students.stream().map(BaseStudent::studentId).toList();
        List<LabelEntry> entries = new ArrayList<>(students.size());

        if (mode == LabelMode.STUDENT_FOLDER) {
            Map<Long, String> homeroomsByStudent = loadHomeroomsBatched(jdbc, studentIds, currentYearId);
            for (BaseStudent st : students) {
                String folderName = formatLastFirstName(st);
                String idGrade = buildFolderIdGradeLine(st.localId(), st.gradeLevel());
                String homeroom = homeroomsByStudent.getOrDefault(st.studentId(), "");
                if (UNASSIGNED.equalsIgnoreCase(homeroom)) {
                    homeroom = "";
                }
                String tag = st.gradeLevel().isBlank() ? "STUDENT" : "GRADE " + st.gradeLevel();
                entries.add(new LabelEntry(folderName, idGrade, st.schoolName(), homeroom, tag));
            }
        } else {
            LocalDate today = today();
            Map<Long, StudentEligibility> eligibilityByStudent = ferpaService.loadStudentEligibilityBatch(ds, studentIds);
            Set<String> activeWaivers = ferpaService.loadActiveWaiverPairs(ds, studentIds, today);
            Map<Long, String> primaryGuardians = loadPrimaryGuardiansBatched(
                    jdbc, studentIds, eligibilityByStudent, activeWaivers, today);
            Map<Long, HouseholdAddress> addressesByStudent = loadPrimaryAddressesBatched(
                    jdbc, studentIds, eligibilityByStudent, activeWaivers, today);
            Set<Long> eligibleStudentIds = findEligibleStudentIds(eligibilityByStudent, today);

            if (!deduplicateHouseholds) {
                for (BaseStudent st : students) {
                    HouseholdAddress addr = addressesByStudent.get(st.studentId());
                    if (skipMissingAddress && !hasStreetAddress(addr)) {
                        continue;
                    }
                    String guardian = primaryGuardians.getOrDefault(st.studentId(), "");
                    String recipient;
                    if (!guardian.isBlank()) {
                        recipient = guardian;
                    } else if (eligibleStudentIds.contains(st.studentId())) {
                        // FERPA Age-18 / postsecondary student without parent waiver: address directly to student.
                        recipient = st.displayName();
                    } else {
                        recipient = "Parent/Guardian of " + st.displayName();
                    }
                    entries.add(buildMailingLabelEntry(recipient, addr, singleStudentTag(st)));
                }
            } else {
                Map<String, List<BaseStudent>> grouped = new LinkedHashMap<>();
                Map<String, HouseholdAddress> addressByGroup = new HashMap<>();
                for (BaseStudent st : students) {
                    HouseholdAddress addr = addressesByStudent.get(st.studentId());
                    if (skipMissingAddress && !hasStreetAddress(addr)) {
                        continue;
                    }
                    boolean unwaivedEligible = eligibleStudentIds.contains(st.studentId())
                            && primaryGuardians.getOrDefault(st.studentId(), "").isBlank();
                    String key;
                    if (unwaivedEligible) {
                        // Keep adult/postsecondary students without parent waivers separate so they are
                        // addressed directly rather than merged under a guardian household label.
                        key = "__eligible_" + st.studentId();
                    } else if (hasStreetAddress(addr)) {
                        key = normalizedAddressKey(addr);
                    } else {
                        key = "__missing_" + st.studentId();
                    }
                    grouped.computeIfAbsent(key, k -> new ArrayList<>()).add(st);
                    if (hasStreetAddress(addr)) {
                        addressByGroup.putIfAbsent(key, addr);
                    }
                }
                for (Map.Entry<String, List<BaseStudent>> group : grouped.entrySet()) {
                    List<BaseStudent> members = group.getValue();
                    HouseholdAddress addr = addressByGroup.get(group.getKey());
                    if (members.size() == 1) {
                        BaseStudent st = members.get(0);
                        String guardian = primaryGuardians.getOrDefault(st.studentId(), "");
                        String recipient;
                        if (!guardian.isBlank()) {
                            recipient = guardian;
                        } else if (eligibleStudentIds.contains(st.studentId())) {
                            recipient = st.displayName();
                        } else {
                            recipient = "Parent/Guardian of " + st.displayName();
                        }
                        entries.add(buildMailingLabelEntry(recipient, addr, singleStudentTag(st)));
                    } else {
                        String recipient = formatHouseholdRecipient(members, primaryGuardians);
                        String tag = formatHouseholdTag(members);
                        entries.add(buildMailingLabelEntry(recipient, addr, tag));
                    }
                }
            }
            if (skipMissingAddress && entries.isEmpty()) {
                throw new IllegalArgumentException("No matched students have a mailing address on file.");
            }
        }

        return new AveryMailingLabelsDocument(format, mode, today(), entries);
    }

    // ---- 3. Batch #10 Envelope Mail-Merge Letters PDF ---------------------------------------------------

    /**
     * Resolves a saved {@code dbo.print_letter_templates} entry or custom subject/body, substitutes
     * merge tokens per scoped student (up to {@value #MAX_BATCH_STUDENTS}), and renders a batch
     * {@code #10} business envelope mail-merge PDF.
     */
    public byte[] renderMailMergePdf(
            DataSource ds,
            long actorUserId,
            StudioFilter filter,
            String districtName,
            String returnAddress,
            long templateId,
            String customSubject,
            String customBody,
            String signatureName,
            String signatureTitle) {
        return renderMailMergePdf(
                ds,
                actorUserId,
                filter,
                districtName,
                returnAddress,
                templateId,
                customSubject,
                customBody,
                signatureName,
                signatureTitle,
                false);
    }

    /**
     * Resolves a saved {@code dbo.print_letter_templates} entry or custom subject/body, substitutes
     * merge tokens per scoped student (up to {@value #MAX_BATCH_STUDENTS}), optionally skipping
     * students without a street address on file, and renders a batch {@code #10} envelope mail-merge PDF.
     */
    public byte[] renderMailMergePdf(
            DataSource ds,
            long actorUserId,
            StudioFilter filter,
            String districtName,
            String returnAddress,
            long templateId,
            String customSubject,
            String customBody,
            String signatureName,
            String signatureTitle,
            boolean skipMissingAddress) {
        MailMergeLettersDocument doc = buildMailMergeDocument(
                ds,
                actorUserId,
                filter,
                districtName,
                returnAddress,
                templateId,
                customSubject,
                customBody,
                signatureName,
                signatureTitle,
                skipMissingAddress);
        return renderer.renderLettersPdf(doc);
    }

    MailMergeLettersDocument buildMailMergeDocument(
            DataSource ds,
            long actorUserId,
            StudioFilter rawFilter,
            String districtName,
            String returnAddress,
            long templateId,
            String customSubject,
            String customBody,
            String signatureName,
            String signatureTitle) {
        return buildMailMergeDocument(
                ds,
                actorUserId,
                rawFilter,
                districtName,
                returnAddress,
                templateId,
                customSubject,
                customBody,
                signatureName,
                signatureTitle,
                false);
    }

    MailMergeLettersDocument buildMailMergeDocument(
            DataSource ds,
            long actorUserId,
            StudioFilter rawFilter,
            String districtName,
            String returnAddress,
            long templateId,
            String customSubject,
            String customBody,
            String signatureName,
            String signatureTitle,
            boolean skipMissingAddress) {
        Objects.requireNonNull(ds, "ds");
        requireStudioAccess(ds, actorUserId);

        JdbcClient jdbc = JdbcClient.create(ds);
        LetterTemplateRow template = null;
        if (templateId > 0) {
            template = loadTemplateById(jdbc, templateId, true);
        }

        String rawSubject = !nz(customSubject).isEmpty()
                ? nz(customSubject)
                : (template != null ? template.subjectLine() : "");
        String rawBody = (customBody != null && !customBody.isBlank())
                ? customBody
                : (template != null ? template.bodyTemplate() : "");

        if (rawSubject.isBlank()) {
            throw new IllegalArgumentException("A letter subject line or saved template is required.");
        }
        if (rawBody.isBlank()) {
            throw new IllegalArgumentException("A letter body or saved template is required.");
        }

        boolean includeReturnAddress = template == null || template.includeReturnAddress();
        List<String> returnLines = includeReturnAddress ? splitNonBlankLines(returnAddress) : List.of();
        String resolvedDistrict = resolveDistrictName(jdbc, districtName);
        LocalDate letterDate = today();
        String formattedDate = LONG_DATE.format(letterDate);

        StudioFilter filter = normalizeFilter(rawFilter);
        ScopeFilter scope = studentScope.viewFilter(ds, actorUserId);
        if (scope.isNone()) {
            return new MailMergeLettersDocument(
                    resolvedDistrict, "", returnLines, letterDate, nz(signatureName), nz(signatureTitle), List.of());
        }

        Long currentYearId = resolveCurrentSchoolYearId(jdbc);
        List<BaseStudent> students = loadBaseStudents(jdbc, scope, currentYearId, filter, MAX_BATCH_STUDENTS);
        if (students.isEmpty()) {
            return new MailMergeLettersDocument(
                    resolvedDistrict, "", returnLines, letterDate, nz(signatureName), nz(signatureTitle), List.of());
        }

        List<Long> studentIds = students.stream().map(BaseStudent::studentId).toList();
        Map<Long, String> homeroomsByStudent = loadHomeroomsBatched(jdbc, studentIds, currentYearId);
        Map<Long, StudentEligibility> eligibilityByStudent = ferpaService.loadStudentEligibilityBatch(ds, studentIds);
        Set<String> activeWaivers = ferpaService.loadActiveWaiverPairs(ds, studentIds, letterDate);
        Map<Long, String> primaryGuardians = loadPrimaryGuardiansBatched(
                jdbc, studentIds, eligibilityByStudent, activeWaivers, letterDate);
        Map<Long, HouseholdAddress> addressesByStudent = loadPrimaryAddressesBatched(
                jdbc, studentIds, eligibilityByStudent, activeWaivers, letterDate);
        Set<Long> eligibleStudentIds = findEligibleStudentIds(eligibilityByStudent, letterDate);

        Set<String> distinctSchools = new LinkedHashSet<>();
        List<LetterPage> pages = new ArrayList<>(students.size());
        for (BaseStudent st : students) {
            HouseholdAddress addr = addressesByStudent.get(st.studentId());
            if (skipMissingAddress && !hasStreetAddress(addr)) {
                continue;
            }
            if (!st.schoolName().isBlank()) {
                distinctSchools.add(st.schoolName());
            }
            String guardian = primaryGuardians.getOrDefault(st.studentId(), "");
            boolean unwaivedEligible = eligibleStudentIds.contains(st.studentId()) && guardian.isBlank();
            String guardianTokenValue = !guardian.isBlank()
                    ? guardian
                    : (unwaivedEligible ? st.displayName() : "Parent/Guardian");
            String homeroom = homeroomsByStudent.getOrDefault(st.studentId(), UNASSIGNED);

            Map<String, String> tokens = new HashMap<>(12);
            tokens.put("student_name", st.displayName());
            tokens.put("first_name", st.effectiveFirstName());
            tokens.put("last_name", st.lastName());
            tokens.put("guardian_name", guardianTokenValue);
            tokens.put("school_name", st.schoolName());
            tokens.put("district_name", resolvedDistrict);
            tokens.put("grade_level", st.gradeLevel().isBlank() ? "-" : st.gradeLevel());
            tokens.put("local_id", st.localId().isBlank() ? "-" : st.localId());
            tokens.put("homeroom", homeroom);
            tokens.put("date", formattedDate);

            String mergedSubject = substituteTokens(rawSubject, tokens);
            String mergedBody = substituteTokens(rawBody, tokens);
            List<String> paragraphs = splitParagraphs(mergedBody);

            String recipientLine1 = !guardian.isBlank()
                    ? guardian
                    : (unwaivedEligible ? st.displayName() : "Parent/Guardian of " + st.displayName());
            String recipientLine2 = "";
            String recipientLine3 = "";
            if (addr != null) {
                recipientLine2 = addr.combinedStreet();
                recipientLine3 = addr.cityStateZip();
            }

            String studentRef = buildStudentReference(st);
            pages.add(new LetterPage(
                    recipientLine1,
                    recipientLine2,
                    recipientLine3,
                    studentRef,
                    mergedSubject,
                    paragraphs));
        }

        if (skipMissingAddress && pages.isEmpty()) {
            throw new IllegalArgumentException("No matched students have a mailing address on file.");
        }

        String headerSchoolName = distinctSchools.size() == 1 ? distinctSchools.iterator().next() : "";
        return new MailMergeLettersDocument(
                resolvedDistrict,
                headerSchoolName,
                returnLines,
                letterDate,
                nz(signatureName),
                nz(signatureTitle),
                pages);
    }

    // ---- Internal Records -------------------------------------------------------------------------------

    private record SchoolYearInfo(long id, String name) {}

    private record MatchCounts(int totalMatched, int withPhotos, int withAddresses) {}

    private record BaseStudent(
            long studentId,
            String firstName,
            String lastName,
            String preferredFirstName,
            String localId,
            String gradeLevel,
            long schoolId,
            String schoolName) {

        String effectiveFirstName() {
            return !preferredFirstName.isBlank() ? preferredFirstName : firstName;
        }

        String displayName() {
            return (effectiveFirstName() + " " + lastName).strip();
        }

        String initials() {
            String f = effectiveFirstName();
            String l = lastName;
            StringBuilder out = new StringBuilder(2);
            if (!f.isBlank()) {
                out.append(Character.toUpperCase(f.charAt(0)));
            }
            if (!l.isBlank()) {
                out.append(Character.toUpperCase(l.charAt(0)));
            }
            return out.isEmpty() ? "ST" : out.toString();
        }
    }

    private record RawHomeroomRow(
            long studentId,
            boolean periodIsHomeroom,
            boolean sectionIsHomeroom,
            String room,
            String teacherName) {}

    private record RawPhoto(String contentType, byte[] bytes) {}

    private record StudentPhotoRow(long studentId, String contentType, byte[] bytes) {}

    private record StudentGuardianRow(
            long studentId,
            long guardianId,
            String flagsJson,
            String fullName) {}

    private record StudentAddressRow(
            long studentId,
            Long guardianId,
            String flagsJson,
            HouseholdAddress address) {}

    private record HouseholdAddress(
            String streetLine1,
            String streetLine2,
            String city,
            String stateCode,
            String postalCode) {

        String combinedStreet() {
            if (!streetLine1.isBlank() && !streetLine2.isBlank()) {
                return streetLine1 + ", " + streetLine2;
            }
            return !streetLine1.isBlank() ? streetLine1 : streetLine2;
        }

        String cityStateZip() {
            StringBuilder sb = new StringBuilder();
            if (!city.isBlank()) {
                sb.append(city);
            }
            if (!stateCode.isBlank()) {
                if (!sb.isEmpty()) {
                    sb.append(", ");
                }
                sb.append(stateCode);
            }
            if (!postalCode.isBlank()) {
                if (!sb.isEmpty()) {
                    sb.append(' ');
                }
                sb.append(postalCode);
            }
            return sb.toString();
        }

        String singleLineSummary() {
            String street = combinedStreet();
            String csz = cityStateZip();
            if (!street.isBlank() && !csz.isBlank()) {
                return street + ", " + csz;
            }
            return !street.isBlank() ? street : csz;
        }
    }

    // ---- Scoped Dropdown & Student Queries --------------------------------------------------------------

    private void requireStudioAccess(DataSource ds, long actorUserId) {
        if (!canUseStudio(ds, actorUserId)) {
            throw new SecurityException(
                    "Not authorized to use Print Studio (requires printing.mail_merge, students.edit_details, or district.settings).");
        }
    }

    private SchoolYearInfo resolveCurrentSchoolYear(JdbcClient jdbc) {
        return jdbc.sql("""
                        SELECT TOP (1) id, name
                        FROM dbo.school_years
                        ORDER BY is_current DESC, starts_on DESC, id DESC
                        """)
                .query((rs, n) -> new SchoolYearInfo(rs.getLong("id"), nz(rs.getString("name"))))
                .optional()
                .orElse(null);
    }

    private Long resolveCurrentSchoolYearId(JdbcClient jdbc) {
        SchoolYearInfo info = resolveCurrentSchoolYear(jdbc);
        return info != null ? info.id() : null;
    }

    private String resolveDistrictName(JdbcClient jdbc, String requestedDistrictName) {
        String cleaned = nz(requestedDistrictName);
        if (!cleaned.isEmpty()) {
            return cleaned;
        }
        return jdbc.sql("SELECT TOP (1) name FROM dbo.districts ORDER BY id ASC")
                .query(String.class)
                .optional()
                .map(PrintStudioService::nz)
                .orElse("District");
    }

    private List<LetterTemplateRow> loadActiveTemplates(JdbcClient jdbc) {
        try {
            return jdbc.sql("""
                            SELECT id, template_key, name, category, subject_line, body_template,
                                   include_return_address, active, updated_at
                            FROM dbo.print_letter_templates
                            WHERE active = 1
                            ORDER BY category ASC, name ASC, id ASC
                            """)
                    .query(PrintStudioService::mapTemplateRow)
                    .list();
        } catch (DataAccessException ex) {
            if (isMissingObject(ex)) {
                return List.of();
            }
            throw ex;
        }
    }

    private LetterTemplateRow loadTemplateById(JdbcClient jdbc, long templateId, boolean activeOnly) {
        String sql = """
                SELECT id, template_key, name, category, subject_line, body_template,
                       include_return_address, active, updated_at
                FROM dbo.print_letter_templates
                WHERE id = ?
                """ + (activeOnly ? " AND active = 1" : "");
        return jdbc.sql(sql)
                .param(templateId)
                .query(PrintStudioService::mapTemplateRow)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Letter template not found: " + templateId));
    }

    private static LetterTemplateRow mapTemplateRow(ResultSet rs, int rowNum) throws SQLException {
        return new LetterTemplateRow(
                rs.getLong("id"),
                nz(rs.getString("template_key")),
                nz(rs.getString("name")),
                nz(rs.getString("category")),
                nz(rs.getString("subject_line")),
                rs.getString("body_template") == null ? "" : rs.getString("body_template"),
                rs.getBoolean("include_return_address"),
                rs.getBoolean("active"),
                readUtcInstant(rs, "updated_at"));
    }

    private List<OptionItem> loadScopedSchools(JdbcClient jdbc, ScopeFilter scope) {
        if (scope.isUnrestricted()) {
            return jdbc.sql("""
                            SELECT id, name
                            FROM dbo.schools
                            WHERE active = 1
                            ORDER BY name ASC, id ASC
                            """)
                    .query((rs, n) -> new OptionItem(Long.toString(rs.getLong("id")), nz(rs.getString("name"))))
                    .list();
        }
        return jdbc.sql("""
                        SELECT DISTINCT sc.id, sc.name
                        FROM dbo.schools AS sc
                        WHERE sc.active = 1
                          AND EXISTS (
                              SELECT 1
                              FROM dbo.students AS s
                              OUTER APPLY (
                                  SELECT TOP (1) enr_i.school_id
                                  FROM dbo.enrollments AS enr_i
                                  WHERE enr_i.student_id = s.id
                                    AND enr_i.end_date IS NULL
                                    AND (enr_i.is_primary = 1
                                         OR enr_i.enrollment_role COLLATE DATABASE_DEFAULT <> N'center_program')
                                  ORDER BY CASE WHEN enr_i.is_primary = 1 THEN 0 ELSE 1 END,
                                           enr_i.start_date DESC, enr_i.id DESC
                              ) AS enr
                              WHERE COALESCE(enr.school_id, s.school_id) = sc.id
                                AND (""" + scope.sql() + """
                        )
                          )
                        ORDER BY sc.name ASC, sc.id ASC
                        """)
                .params(scope.params())
                .query((rs, n) -> new OptionItem(Long.toString(rs.getLong("id")), nz(rs.getString("name"))))
                .list();
    }

    private List<OptionItem> loadScopedGrades(
            JdbcClient jdbc, ScopeFilter scope, Long schoolYearId, Long schoolId) {
        StringBuilder sql = new StringBuilder();
        List<Object> params = new ArrayList<>();
        sql.append("SELECT DISTINCT COALESCE(NULLIF(LTRIM(RTRIM(enr.grade_level)), N''), NULLIF(LTRIM(RTRIM(s.grade_level)), N'')) AS grade_level ");
        sql.append("FROM dbo.students AS s ");
        appendEnrollmentOuterApply(sql, params, schoolYearId);
        sql.append("WHERE s.status COLLATE DATABASE_DEFAULT = N'active' AND (").append(scope.sql()).append(") ");
        params.addAll(scope.params());
        if (schoolId != null) {
            sql.append("AND COALESCE(enr.school_id, s.school_id) = ? ");
            params.add(schoolId);
        }

        List<String> raw = jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> rs.getString("grade_level"))
                .list();

        Set<String> deduped = new LinkedHashSet<>();
        for (String g : raw) {
            if (g != null && !g.isBlank()) {
                deduped.add(g.strip());
            }
        }
        List<String> sorted = new ArrayList<>(deduped);
        sorted.sort(Comparator.comparingInt(StudentPrintPacketService::gradeSortRank)
                .thenComparing(String.CASE_INSENSITIVE_ORDER));

        List<OptionItem> options = new ArrayList<>(sorted.size());
        for (String g : sorted) {
            options.add(new OptionItem(g, formatGradeOptionLabel(g)));
        }
        return options;
    }

    private List<OptionItem> loadScopedHomerooms(
            JdbcClient jdbc, ScopeFilter scope, long schoolYearId, Long schoolId) {
        StringBuilder sql = new StringBuilder("""
                SELECT sec.id,
                       sec.room,
                       sec.section_number,
                       c.title AS course_title,
                       pt.teacher_name
                FROM dbo.sections AS sec
                JOIN dbo.courses AS c ON c.id = sec.course_id
                LEFT JOIN dbo.bell_periods AS bp ON bp.id = sec.bell_period_id
                OUTER APPLY (
                    SELECT TOP (1) u.display_name AS teacher_name
                    FROM dbo.section_teachers AS st
                    JOIN dbo.users AS u ON u.id = st.user_id
                    WHERE st.section_id = sec.id
                      AND st.active = 1
                    ORDER BY CASE st.teacher_role COLLATE DATABASE_DEFAULT
                                 WHEN N'primary' THEN 0
                                 WHEN N'co_teacher' THEN 1
                                 WHEN N'substitute' THEN 2
                                 ELSE 3
                             END,
                             st.id ASC
                ) AS pt
                WHERE sec.active = 1
                  AND sec.school_year_id = ?
                  AND (sec.is_homeroom = 1 OR COALESCE(bp.is_homeroom, 0) = 1)
                """);
        List<Object> params = new ArrayList<>();
        params.add(schoolYearId);
        if (schoolId != null) {
            sql.append(" AND sec.school_id = ?");
            params.add(schoolId);
        }
        if (!scope.isUnrestricted()) {
            sql.append("""
                     AND EXISTS (
                         SELECT 1
                         FROM dbo.student_schedules AS ss
                         JOIN dbo.students AS s ON s.id = ss.student_id
                         WHERE ss.section_id = sec.id
                           AND ss.status COLLATE DATABASE_DEFAULT = N'active'
                           AND (""").append(scope.sql()).append("))");
            params.addAll(scope.params());
        }

        List<OptionItem> items = jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> {
                    long secId = rs.getLong("id");
                    String label = formatHomeroomOptionLabel(
                            rs.getString("room"),
                            rs.getString("teacher_name"),
                            rs.getString("course_title"),
                            rs.getString("section_number"));
                    return new OptionItem(Long.toString(secId), label);
                })
                .list();

        List<OptionItem> sorted = new ArrayList<>(items);
        sorted.sort(Comparator.comparing(OptionItem::label, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(OptionItem::value));
        return sorted;
    }

    private MatchCounts countMatchedStudents(
            JdbcClient jdbc, ScopeFilter scope, Long schoolYearId, StudioFilter filter) {
        try {
            return queryMatchCounts(jdbc, scope, schoolYearId, filter, true);
        } catch (DataAccessException ex) {
            if (isMissingObject(ex)) {
                return queryMatchCounts(jdbc, scope, schoolYearId, filter, false);
            }
            throw ex;
        }
    }

    private MatchCounts queryMatchCounts(
            JdbcClient jdbc, ScopeFilter scope, Long schoolYearId, StudioFilter filter, boolean includePhotos) {
        StringBuilder sql = new StringBuilder();
        List<Object> params = new ArrayList<>();
        sql.append("SELECT COUNT(*) AS total_matched, COALESCE(SUM(has_photo), 0) AS with_photos, "
                + "COALESCE(SUM(has_address), 0) AS with_addresses FROM (SELECT ");
        if (includePhotos) {
            sql.append("""
                    CASE WHEN EXISTS (
                        SELECT 1 FROM dbo.student_photos AS sp
                        WHERE sp.student_id = s.id AND sp.is_current = 1
                    ) THEN 1 ELSE 0 END AS has_photo, """);
        } else {
            sql.append("0 AS has_photo, ");
        }
        sql.append("""
                CASE WHEN EXISTS (
                    SELECT 1
                    FROM dbo.household_members AS hm
                    JOIN dbo.households AS h ON h.id = hm.household_id
                    WHERE hm.student_id = s.id
                      AND LEN(LTRIM(RTRIM(COALESCE(h.street_line_1, N'')))) > 0
                ) OR EXISTS (
                    SELECT 1
                    FROM dbo.student_guardians AS sg
                    JOIN dbo.household_members AS hmg ON hmg.guardian_id = sg.guardian_id
                    JOIN dbo.households AS h2 ON h2.id = hmg.household_id
                    WHERE sg.student_id = s.id
                      AND sg.ended_at IS NULL
                      AND ISJSON(COALESCE(sg.flags_json, N'[]')) = 1
                      AND LEFT(LTRIM(COALESCE(sg.flags_json, N'[]')), 1) = N'['
                      AND NOT EXISTS (
                          SELECT 1
                          FROM OPENJSON(COALESCE(sg.flags_json, N'[]')) AS f
                          WHERE LOWER(CAST(f.value AS NVARCHAR(100))) COLLATE DATABASE_DEFAULT IN (
                              N'no_contact', N'do_not_release', N'custody_restricted', N'custody_order',
                              N'custody_restriction', N'custody_restrictions', N'custody_no_contact',
                              N'court_order_no_contact', N'restricted_custody', N'restricted_contact', N'do_not_contact'
                          )
                      )
                      AND LEN(LTRIM(RTRIM(COALESCE(h2.street_line_1, N'')))) > 0
                ) THEN 1 ELSE 0 END AS has_address
                FROM dbo.students AS s """);
        appendEnrollmentOuterApply(sql, params, schoolYearId);
        sql.append("JOIN dbo.schools AS sc ON sc.id = COALESCE(enr.school_id, s.school_id) ");
        sql.append("WHERE s.status COLLATE DATABASE_DEFAULT = N'active' AND (").append(scope.sql()).append(") ");
        params.addAll(scope.params());
        appendFilterPredicates(sql, params, filter, schoolYearId);
        sql.append(") AS matched_rows");

        return jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> new MatchCounts(
                        rs.getInt("total_matched"),
                        rs.getInt("with_photos"),
                        rs.getInt("with_addresses")))
                .single();
    }

    private List<BaseStudent> loadBaseStudents(
            JdbcClient jdbc, ScopeFilter scope, Long schoolYearId, StudioFilter filter, int limit) {
        StringBuilder sql = new StringBuilder("SELECT TOP (" + limit + ") ");
        sql.append("""
                s.id AS student_id,
                s.first_name,
                s.last_name,
                s.preferred_first_name,
                s.sis_id,
                COALESCE(NULLIF(LTRIM(RTRIM(enr.grade_level)), N''), NULLIF(LTRIM(RTRIM(s.grade_level)), N''), N'') AS grade_level,
                COALESCE(enr.school_id, s.school_id) AS school_id,
                sc.name AS school_name
                FROM dbo.students AS s """);
        List<Object> params = new ArrayList<>();
        appendEnrollmentOuterApply(sql, params, schoolYearId);
        sql.append("JOIN dbo.schools AS sc ON sc.id = COALESCE(enr.school_id, s.school_id) ");
        sql.append("WHERE s.status COLLATE DATABASE_DEFAULT = N'active' AND (").append(scope.sql()).append(") ");
        params.addAll(scope.params());
        appendFilterPredicates(sql, params, filter, schoolYearId);
        sql.append("ORDER BY s.last_name ASC, s.first_name ASC, s.sis_id ASC, s.id ASC");

        return jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> new BaseStudent(
                        rs.getLong("student_id"),
                        nz(rs.getString("first_name")),
                        nz(rs.getString("last_name")),
                        nz(rs.getString("preferred_first_name")),
                        nz(rs.getString("sis_id")),
                        nz(rs.getString("grade_level")),
                        rs.getLong("school_id"),
                        nz(rs.getString("school_name"))))
                .list();
    }

    private static void appendEnrollmentOuterApply(StringBuilder sql, List<Object> params, Long schoolYearId) {
        sql.append(" OUTER APPLY ( ");
        sql.append("SELECT TOP (1) e.school_id, e.grade_level ");
        sql.append("FROM dbo.enrollments AS e ");
        sql.append("WHERE e.student_id = s.id ");
        sql.append("AND (e.is_primary = 1 OR e.enrollment_role COLLATE DATABASE_DEFAULT <> N'center_program') ");
        if (schoolYearId != null) {
            sql.append("AND (e.school_year_id = ? OR e.end_date IS NULL) ");
            params.add(schoolYearId);
            sql.append("ORDER BY CASE WHEN e.school_year_id = ? THEN 0 WHEN e.school_year_id IS NULL THEN 1 ELSE 2 END, ");
            params.add(schoolYearId);
        } else {
            sql.append("ORDER BY ");
        }
        sql.append("CASE WHEN e.end_date IS NULL THEN 0 ELSE 1 END, ");
        sql.append("CASE WHEN e.is_primary = 1 THEN 0 ELSE 1 END, ");
        sql.append("e.start_date DESC, e.id DESC ");
        sql.append(") AS enr ");
    }

    private static void appendFilterPredicates(
            StringBuilder sql, List<Object> params, StudioFilter filter, Long schoolYearId) {
        if (filter.schoolId() != null) {
            sql.append("AND COALESCE(enr.school_id, s.school_id) = ? ");
            params.add(filter.schoolId());
        }
        if (filter.gradeLevel() != null && !filter.gradeLevel().isBlank()) {
            List<String> candidates = gradeFilterCandidates(filter.gradeLevel());
            sql.append("AND UPPER(LTRIM(RTRIM(COALESCE(NULLIF(LTRIM(RTRIM(enr.grade_level)), N''), s.grade_level, N'')))) COLLATE DATABASE_DEFAULT IN (")
                    .append(placeholders(candidates.size()))
                    .append(") ");
            params.addAll(candidates);
        }
        if (filter.homeroom() != null && !filter.homeroom().isBlank()) {
            String hr = filter.homeroom().strip();
            Long sectionId = parsePositiveLongOrNull(hr);
            if (sectionId != null) {
                sql.append("""
                        AND EXISTS (
                            SELECT 1
                            FROM dbo.student_schedules AS ss_hr
                            JOIN dbo.sections AS sec_hr ON sec_hr.id = ss_hr.section_id
                            WHERE ss_hr.student_id = s.id
                              AND ss_hr.section_id = ?
                              AND ss_hr.status COLLATE DATABASE_DEFAULT = N'active'
                              AND sec_hr.active = 1
                        ) """);
                params.add(sectionId);
            } else {
                String pattern = "%" + escapeLike(hr) + "%";
                sql.append("""
                        AND EXISTS (
                            SELECT 1
                            FROM dbo.student_schedules AS ss_hr
                            JOIN dbo.sections AS sec_hr ON sec_hr.id = ss_hr.section_id
                            LEFT JOIN dbo.bell_periods AS bp_hr ON bp_hr.id = sec_hr.bell_period_id
                            WHERE ss_hr.student_id = s.id
                              AND ss_hr.status COLLATE DATABASE_DEFAULT = N'active'
                              AND sec_hr.active = 1
                              AND (sec_hr.is_homeroom = 1 OR COALESCE(bp_hr.is_homeroom, 0) = 1)
                        """);
                if (schoolYearId != null) {
                    sql.append(" AND sec_hr.school_year_id = ? ");
                    params.add(schoolYearId);
                }
                sql.append("""
                              AND (
                                  LTRIM(RTRIM(COALESCE(sec_hr.room, N''))) COLLATE DATABASE_DEFAULT = ?
                                  OR CONCAT(N'Rm ', LTRIM(RTRIM(COALESCE(sec_hr.room, N'')))) COLLATE DATABASE_DEFAULT LIKE ? ESCAPE N'\\'
                                  OR EXISTS (
                                      SELECT 1
                                      FROM dbo.section_teachers AS st_hr
                                      JOIN dbo.users AS u_hr ON u_hr.id = st_hr.user_id
                                      WHERE st_hr.section_id = sec_hr.id
                                        AND st_hr.active = 1
                                        AND u_hr.display_name COLLATE DATABASE_DEFAULT LIKE ? ESCAPE N'\\'
                                  )
                              )
                        ) """);
                params.add(hr);
                params.add(pattern);
                params.add(pattern);
            }
        }
        if (filter.search() != null && !filter.search().isBlank()) {
            String pattern = "%" + escapeLike(filter.search().strip()) + "%";
            sql.append("""
                    AND (s.first_name COLLATE DATABASE_DEFAULT LIKE ? ESCAPE N'\\'
                         OR s.last_name COLLATE DATABASE_DEFAULT LIKE ? ESCAPE N'\\'
                         OR s.preferred_first_name COLLATE DATABASE_DEFAULT LIKE ? ESCAPE N'\\'
                         OR s.sis_id COLLATE DATABASE_DEFAULT LIKE ? ESCAPE N'\\'
                         OR CONCAT(s.first_name, N' ', s.last_name) COLLATE DATABASE_DEFAULT LIKE ? ESCAPE N'\\'
                         OR CONCAT(s.last_name, N', ', s.first_name) COLLATE DATABASE_DEFAULT LIKE ? ESCAPE N'\\') """);
            for (int i = 0; i < 6; i++) {
                params.add(pattern);
            }
        }
    }

    // ---- Batched Enrichments (Chunks of 200, Zero N+1 Queries) ------------------------------------------

    private Map<Long, String> loadHomeroomsBatched(
            JdbcClient jdbc, List<Long> studentIds, Long schoolYearId) {
        if (studentIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, List<RawHomeroomRow>> rowsByStudent = new HashMap<>();
        for (List<Long> chunk : partition(studentIds, BATCH_CHUNK_SIZE)) {
            StringBuilder sql = new StringBuilder("""
                    SELECT ss.student_id,
                           COALESCE(bp.is_homeroom, 0) AS period_is_homeroom,
                           sec.is_homeroom AS section_is_homeroom,
                           sec.room,
                           pt.teacher_name
                    FROM dbo.student_schedules AS ss
                    JOIN dbo.sections AS sec ON sec.id = ss.section_id
                    LEFT JOIN dbo.bell_periods AS bp ON bp.id = sec.bell_period_id
                    OUTER APPLY (
                        SELECT TOP (1) u.display_name AS teacher_name
                        FROM dbo.section_teachers AS st
                        JOIN dbo.users AS u ON u.id = st.user_id
                        WHERE st.section_id = sec.id
                          AND st.active = 1
                        ORDER BY CASE st.teacher_role COLLATE DATABASE_DEFAULT
                                     WHEN N'primary' THEN 0
                                     WHEN N'co_teacher' THEN 1
                                     WHEN N'substitute' THEN 2
                                     ELSE 3
                                 END,
                                 st.id ASC
                    ) AS pt
                    WHERE ss.student_id IN (""").append(placeholders(chunk.size())).append("""
                    )
                      AND ss.status COLLATE DATABASE_DEFAULT = N'active'
                      AND sec.active = 1
                    """);
            List<Object> params = new ArrayList<>(chunk);
            if (schoolYearId != null) {
                sql.append(" AND sec.school_year_id = ?");
                params.add(schoolYearId);
            }
            sql.append("""
                     ORDER BY ss.student_id ASC,
                              COALESCE(bp.is_homeroom, 0) DESC,
                              sec.is_homeroom DESC,
                              COALESCE(bp.sort_order, 999999) ASC,
                              COALESCE(bp.period_number, 999999) ASC,
                              sec.id ASC
                    """);

            List<RawHomeroomRow> rows = jdbc.sql(sql.toString())
                    .params(params)
                    .query((rs, n) -> new RawHomeroomRow(
                            rs.getLong("student_id"),
                            rs.getBoolean("period_is_homeroom"),
                            rs.getBoolean("section_is_homeroom"),
                            nz(rs.getString("room")),
                            nz(rs.getString("teacher_name"))))
                    .list();
            for (RawHomeroomRow row : rows) {
                rowsByStudent.computeIfAbsent(row.studentId(), k -> new ArrayList<>()).add(row);
            }
        }

        Map<Long, String> resolved = new HashMap<>(rowsByStudent.size());
        for (Map.Entry<Long, List<RawHomeroomRow>> entry : rowsByStudent.entrySet()) {
            List<RawHomeroomRow> list = entry.getValue();
            if (!list.isEmpty()) {
                RawHomeroomRow best = list.get(0);
                resolved.put(entry.getKey(), formatHomeroomLabel(best.room(), best.teacherName()));
            }
        }
        return resolved;
    }

    private Map<Long, RawPhoto> loadEmbeddablePhotosBatched(JdbcClient jdbc, Set<Long> photoStudentIds) {
        if (photoStudentIds == null || photoStudentIds.isEmpty()) {
            return Map.of();
        }
        List<Long> idList = new ArrayList<>(photoStudentIds);
        Map<Long, RawPhoto> photos = new HashMap<>(idList.size());
        try {
            for (List<Long> chunk : partition(idList, BATCH_CHUNK_SIZE)) {
                String sql = """
                        SELECT student_id, content_type, photo_bytes
                        FROM dbo.student_photos
                        WHERE is_current = 1
                          AND student_id IN (""" + placeholders(chunk.size()) + """
                        )
                        ORDER BY student_id ASC, id DESC
                        """;
                List<StudentPhotoRow> rows = jdbc.sql(sql)
                        .params(chunk)
                        .query((rs, n) -> new StudentPhotoRow(
                                rs.getLong("student_id"),
                                nz(rs.getString("content_type")).toLowerCase(Locale.ROOT),
                                rs.getBytes("photo_bytes")))
                        .list();
                for (StudentPhotoRow row : rows) {
                    if ((MIME_JPEG.equals(row.contentType()) || MIME_PNG.equals(row.contentType()))
                            && row.bytes() != null
                            && row.bytes().length > 0) {
                        photos.putIfAbsent(row.studentId(), new RawPhoto(row.contentType(), row.bytes()));
                    }
                }
            }
        } catch (DataAccessException ex) {
            if (isMissingObject(ex)) {
                return Map.of();
            }
            throw ex;
        }
        return photos;
    }

    private static boolean isCustodyBlocked(String flagsJson) {
        return GuardianPortalFlags.hasCustodyOrReleaseBlock(flagsJson)
                || OutreachComplianceGuard.hasCustodyRestriction(flagsJson);
    }

    private static Set<Long> findEligibleStudentIds(
            Map<Long, StudentEligibility> eligibilityByStudent, LocalDate today) {
        Set<Long> eligible = new LinkedHashSet<>();
        for (Map.Entry<Long, StudentEligibility> entry : eligibilityByStudent.entrySet()) {
            StudentEligibility elig = entry.getValue();
            if (elig != null && FerpaComplianceService.isEligibleStudent(
                    elig.birthDate(), elig.postsecondaryEligible(), today)) {
                eligible.add(entry.getKey());
            }
        }
        return eligible;
    }

    private static boolean isGuardianAllowedForStudent(
            long studentId,
            long guardianId,
            String flagsJson,
            Map<Long, StudentEligibility> eligibilityByStudent,
            Set<String> activeWaivers,
            LocalDate today) {
        if (isCustodyBlocked(flagsJson)) {
            return false;
        }
        StudentEligibility elig = eligibilityByStudent.get(studentId);
        if (elig != null && FerpaComplianceService.isEligibleStudent(
                elig.birthDate(), elig.postsecondaryEligible(), today)) {
            return activeWaivers.contains(FerpaComplianceService.waiverKey(studentId, guardianId));
        }
        return true;
    }

    private Map<Long, String> loadPrimaryGuardiansBatched(
            JdbcClient jdbc,
            List<Long> studentIds,
            Map<Long, StudentEligibility> eligibilityByStudent,
            Set<String> activeWaivers,
            LocalDate today) {
        if (studentIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, String> guardians = new HashMap<>();
        for (List<Long> chunk : partition(studentIds, BATCH_CHUNK_SIZE)) {
            String sql = """
                    SELECT sg.student_id,
                           sg.guardian_id,
                           sg.flags_json,
                           g.first_name,
                           g.last_name
                    FROM dbo.student_guardians AS sg
                    JOIN dbo.guardians AS g ON g.id = sg.guardian_id
                    WHERE sg.student_id IN (""" + placeholders(chunk.size()) + """
                    )
                      AND sg.ended_at IS NULL
                    ORDER BY sg.student_id ASC,
                             sg.lives_with DESC,
                             COALESCE(sg.educational_rights, 0) DESC,
                             COALESCE(sg.emergency_priority, 99) ASC,
                             sg.id ASC
                    """;
            List<StudentGuardianRow> rows = jdbc.sql(sql)
                    .params(chunk)
                    .query((rs, n) -> new StudentGuardianRow(
                            rs.getLong("student_id"),
                            rs.getLong("guardian_id"),
                            rs.getString("flags_json"),
                            (nz(rs.getString("first_name")) + " " + nz(rs.getString("last_name"))).strip()))
                    .list();
            for (StudentGuardianRow row : rows) {
                if (row.fullName().isEmpty()) {
                    continue;
                }
                if (!isGuardianAllowedForStudent(
                        row.studentId(), row.guardianId(), row.flagsJson(),
                        eligibilityByStudent, activeWaivers, today)) {
                    continue;
                }
                guardians.putIfAbsent(row.studentId(), row.fullName());
            }
        }
        return guardians;
    }

    private Map<Long, HouseholdAddress> loadPrimaryAddressesBatched(
            JdbcClient jdbc,
            List<Long> studentIds,
            Map<Long, StudentEligibility> eligibilityByStudent,
            Set<String> activeWaivers,
            LocalDate today) {
        if (studentIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, HouseholdAddress> addresses = new HashMap<>();

        // Pass 1: Direct student household memberships
        for (List<Long> chunk : partition(studentIds, BATCH_CHUNK_SIZE)) {
            String sql = """
                    SELECT hm.student_id,
                           h.street_line_1,
                           h.street_line_2,
                           h.city,
                           h.state_code,
                           h.postal_code
                    FROM dbo.household_members AS hm
                    JOIN dbo.households AS h ON h.id = hm.household_id
                    WHERE hm.student_id IN (""" + placeholders(chunk.size()) + """
                    )
                      AND LEN(LTRIM(RTRIM(COALESCE(h.street_line_1, N'')))) > 0
                    ORDER BY hm.student_id ASC, h.updated_at DESC, h.id DESC
                    """;
            List<StudentAddressRow> rows = jdbc.sql(sql)
                    .params(chunk)
                    .query((rs, n) -> new StudentAddressRow(
                            rs.getLong("student_id"),
                            null,
                            null,
                            new HouseholdAddress(
                                    nz(rs.getString("street_line_1")),
                                    nz(rs.getString("street_line_2")),
                                    nz(rs.getString("city")),
                                    nz(rs.getString("state_code")),
                                    nz(rs.getString("postal_code")))))
                    .list();
            for (StudentAddressRow row : rows) {
                addresses.putIfAbsent(row.studentId(), row.address());
            }
        }

        // Pass 2: Fallback via active guardian household memberships for students without direct household row
        List<Long> missing = new ArrayList<>();
        for (Long id : studentIds) {
            if (!addresses.containsKey(id)) {
                missing.add(id);
            }
        }
        if (!missing.isEmpty()) {
            for (List<Long> chunk : partition(missing, BATCH_CHUNK_SIZE)) {
                String sql = """
                        SELECT sg.student_id,
                               sg.guardian_id,
                               sg.flags_json,
                               h.street_line_1,
                               h.street_line_2,
                               h.city,
                               h.state_code,
                               h.postal_code
                        FROM dbo.student_guardians AS sg
                        JOIN dbo.household_members AS hm ON hm.guardian_id = sg.guardian_id
                        JOIN dbo.households AS h ON h.id = hm.household_id
                        WHERE sg.student_id IN (""" + placeholders(chunk.size()) + """
                        )
                          AND sg.ended_at IS NULL
                          AND LEN(LTRIM(RTRIM(COALESCE(h.street_line_1, N'')))) > 0
                        ORDER BY sg.student_id ASC,
                                 sg.lives_with DESC,
                                 COALESCE(sg.educational_rights, 0) DESC,
                                 COALESCE(sg.emergency_priority, 99) ASC,
                                 h.updated_at DESC,
                                 h.id DESC
                        """;
                List<StudentAddressRow> rows = jdbc.sql(sql)
                        .params(chunk)
                        .query((rs, n) -> new StudentAddressRow(
                                rs.getLong("student_id"),
                                rs.getLong("guardian_id"),
                                rs.getString("flags_json"),
                                new HouseholdAddress(
                                        nz(rs.getString("street_line_1")),
                                        nz(rs.getString("street_line_2")),
                                        nz(rs.getString("city")),
                                        nz(rs.getString("state_code")),
                                        nz(rs.getString("postal_code")))))
                        .list();
                for (StudentAddressRow row : rows) {
                    if (row.guardianId() != null && !isGuardianAllowedForStudent(
                            row.studentId(), row.guardianId(), row.flagsJson(),
                            eligibilityByStudent, activeWaivers, today)) {
                        continue;
                    }
                    addresses.putIfAbsent(row.studentId(), row.address());
                }
            }
        }

        return addresses;
    }

    // ---- Token Substitution & Validation Helpers --------------------------------------------------------

    static String substituteTokens(String template, Map<String, String> values) {
        if (template == null || template.isEmpty()) {
            return "";
        }
        Matcher matcher = MERGE_TOKEN_PATTERN.matcher(template);
        StringBuilder sb = new StringBuilder(template.length() + 32);
        while (matcher.find()) {
            String key = matcher.group(1).toLowerCase(Locale.ROOT);
            String replacement = values.get(key);
            if (replacement != null) {
                matcher.appendReplacement(sb, Matcher.quoteReplacement(replacement));
            } else {
                matcher.appendReplacement(sb, Matcher.quoteReplacement(matcher.group(0)));
            }
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

    private static List<String> splitParagraphs(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        String[] raw = PARAGRAPH_SPLIT.split(text.strip());
        List<String> out = new ArrayList<>(raw.length);
        for (String p : raw) {
            String trimmed = p.strip();
            if (!trimmed.isEmpty()) {
                out.add(trimmed);
            }
        }
        return out;
    }

    private static List<String> splitNonBlankLines(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        String[] raw = text.replace("\r\n", "\n").replace("\r", "\n").split("\n");
        List<String> out = new ArrayList<>(raw.length);
        for (String line : raw) {
            String trimmed = line.strip();
            if (!trimmed.isEmpty()) {
                out.add(trimmed);
            }
        }
        return out;
    }

    private static String validateSlug(String rawKey) {
        String key = nz(rawKey).toLowerCase(Locale.ROOT);
        if (key.isEmpty()) {
            throw new IllegalArgumentException("Template key is required.");
        }
        if (key.length() > MAX_TEMPLATE_KEY_LENGTH || !SLUG_PATTERN.matcher(key).matches()) {
            throw new IllegalArgumentException(
                    "Template key must be 2-64 lowercase letters, digits, hyphens, or underscores starting with a letter or digit.");
        }
        return key;
    }

    private static String validateCategory(String rawCategory) {
        String cat = nz(rawCategory).toLowerCase(Locale.ROOT);
        if (cat.isEmpty()) {
            return "general";
        }
        if (!ALLOWED_CATEGORIES.contains(cat)) {
            throw new IllegalArgumentException(
                    "Invalid template category '" + rawCategory + "'; allowed: " + ALLOWED_CATEGORIES);
        }
        return cat;
    }

    private static String requireTrimmed(String raw, String fieldLabel, int maxLength) {
        String cleaned = nz(raw);
        if (cleaned.isEmpty()) {
            throw new IllegalArgumentException(fieldLabel + " is required.");
        }
        if (cleaned.length() > maxLength) {
            throw new IllegalArgumentException(fieldLabel + " must be at most " + maxLength + " characters.");
        }
        return cleaned;
    }

    private static String validateBody(String rawBody) {
        if (rawBody == null || rawBody.isBlank()) {
            throw new IllegalArgumentException("Template body is required.");
        }
        String trimmed = rawBody.strip();
        if (trimmed.length() > MAX_BODY_LENGTH) {
            throw new IllegalArgumentException("Template body must be at most " + MAX_BODY_LENGTH + " characters.");
        }
        return trimmed;
    }

    private static BadgeLayout parseBadgeLayout(String raw) {
        String normalized = nz(raw).toUpperCase(Locale.ROOT);
        return switch (normalized) {
            case "SINGLE_CR80", "SINGLE", "CR80", "THERMAL" -> BadgeLayout.SINGLE_CR80;
            default -> BadgeLayout.SHEET_8UP;
        };
    }

    private static LabelFormat parseLabelFormat(String raw) {
        String normalized = nz(raw).toUpperCase(Locale.ROOT);
        return switch (normalized) {
            case "AVERY_5163", "5163" -> LabelFormat.AVERY_5163;
            default -> LabelFormat.AVERY_5160;
        };
    }

    private static LabelMode parseLabelMode(String raw) {
        String normalized = nz(raw).toUpperCase(Locale.ROOT);
        return switch (normalized) {
            case "STUDENT_FOLDER", "FOLDER", "STUDENT" -> LabelMode.STUDENT_FOLDER;
            default -> LabelMode.HOUSEHOLD_MAILING;
        };
    }

    private static StudioFilter normalizeFilter(StudioFilter raw) {
        if (raw == null) {
            return new StudioFilter(null, null, null, null);
        }
        Long schoolId = (raw.schoolId() != null && raw.schoolId() > 0) ? raw.schoolId() : null;
        return new StudioFilter(
                schoolId,
                emptyToNull(raw.gradeLevel()),
                emptyToNull(raw.homeroom()),
                emptyToNull(raw.search()));
    }

    private static String formatGradeOptionLabel(String grade) {
        String g = grade.strip().toUpperCase(Locale.ROOT);
        return switch (g) {
            case "PK", "PREK", "PRE-K" -> "Pre-K";
            case "TK", "DK", "Y5" -> "Young 5s / TK";
            case "K", "KG" -> "Kindergarten";
            default -> {
                if (g.matches("\\d{1,2}")) {
                    yield "Grade " + Integer.parseInt(g);
                }
                yield grade.strip();
            }
        };
    }

    private static String formatHomeroomLabel(String rawRoom, String rawTeacher) {
        String room = formatRoomPrefix(rawRoom);
        String teacher = nz(rawTeacher);
        if (!room.isBlank() && !teacher.isBlank()) {
            return room + " \u00B7 " + teacher;
        }
        if (!room.isBlank()) {
            return room;
        }
        if (!teacher.isBlank()) {
            return teacher;
        }
        return UNASSIGNED;
    }

    private static String formatHomeroomOptionLabel(
            String rawRoom, String rawTeacher, String courseTitle, String sectionNumber) {
        String label = formatHomeroomLabel(rawRoom, rawTeacher);
        if (!UNASSIGNED.equals(label)) {
            return label;
        }
        String course = nz(courseTitle);
        String sec = nz(sectionNumber);
        if (!course.isBlank() && !sec.isBlank()) {
            return course + " (" + sec + ")";
        }
        return !course.isBlank() ? course : (!sec.isBlank() ? "Section " + sec : UNASSIGNED);
    }

    private static String formatRoomPrefix(String rawRoom) {
        String room = nz(rawRoom);
        if (room.isBlank()) {
            return "";
        }
        String lower = room.toLowerCase(Locale.ROOT);
        if (lower.startsWith("rm ") || lower.startsWith("rm.") || lower.startsWith("room ")) {
            return room;
        }
        return "Rm " + room;
    }

    private static boolean hasStreetAddress(HouseholdAddress addr) {
        return addr != null && !addr.streetLine1().isBlank();
    }

    private static LabelEntry buildMailingLabelEntry(String recipient, HouseholdAddress addr, String tag) {
        String line2 = "";
        String line3 = "";
        String line4 = "";
        if (addr != null) {
            line2 = addr.streetLine1();
            if (!addr.streetLine2().isBlank()) {
                line3 = addr.streetLine2();
                line4 = addr.cityStateZip();
            } else {
                line3 = addr.cityStateZip();
            }
        }
        return new LabelEntry(recipient, line2, line3, line4, tag);
    }

    private static String singleStudentTag(BaseStudent st) {
        return st.gradeLevel().isBlank()
                ? st.displayName()
                : st.displayName() + " \u00B7 Gr " + st.gradeLevel();
    }

    private static String normalizedAddressKey(HouseholdAddress addr) {
        if (!hasStreetAddress(addr)) {
            return "";
        }
        return normalizeAddressPart(addr.streetLine1())
                + "|" + normalizeAddressPart(addr.streetLine2())
                + "|" + normalizeAddressPart(addr.city())
                + "|" + normalizeAddressPart(addr.stateCode())
                + "|" + normalizePostalCode(addr.postalCode());
    }

    private static String normalizeAddressPart(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String cleaned = raw.strip()
                .toUpperCase(Locale.ROOT)
                .replace(".", "")
                .replace(",", " ");
        return cleaned.replaceAll("\\s+", " ").strip();
    }

    private static String normalizePostalCode(String raw) {
        String part = normalizeAddressPart(raw);
        if (part.length() >= 5 && part.substring(0, 5).chars().allMatch(Character::isDigit)) {
            return part.substring(0, 5);
        }
        return part;
    }

    private static String formatHouseholdRecipient(
            List<BaseStudent> members, Map<Long, String> primaryGuardians) {
        String sharedGuardian = null;
        boolean guardiansDiffer = false;
        for (BaseStudent st : members) {
            String g = nz(primaryGuardians.get(st.studentId()));
            if (g.isEmpty()) {
                continue;
            }
            if (sharedGuardian == null) {
                sharedGuardian = g;
            } else if (!sharedGuardian.equalsIgnoreCase(g)) {
                guardiansDiffer = true;
                break;
            }
        }
        if (sharedGuardian != null && !guardiansDiffer) {
            return sharedGuardian;
        }

        String commonLastName = commonLastName(members);
        if (!commonLastName.isEmpty()) {
            if (members.size() == 2) {
                String combined = "To the Parent/Guardian of "
                        + members.get(0).effectiveFirstName()
                        + " & "
                        + members.get(1).effectiveFirstName()
                        + " "
                        + commonLastName;
                if (combined.length() <= 50) {
                    return combined;
                }
            }
            return "To the " + commonLastName + " Family";
        }

        if (members.size() == 2) {
            return "To the Parent/Guardian of "
                    + members.get(0).displayName()
                    + " & "
                    + members.get(1).displayName();
        }
        return "To the Parent/Guardian of "
                + members.get(0).effectiveFirstName()
                + ", "
                + members.get(1).effectiveFirstName()
                + " +"
                + (members.size() - 2);
    }

    private static String formatHouseholdTag(List<BaseStudent> members) {
        String commonLastName = commonLastName(members);
        if (members.size() == 2) {
            if (!commonLastName.isEmpty()) {
                return members.get(0).effectiveFirstName()
                        + " & "
                        + members.get(1).effectiveFirstName()
                        + " "
                        + commonLastName;
            }
            return members.get(0).effectiveFirstName() + " & " + members.get(1).effectiveFirstName();
        }
        return members.get(0).effectiveFirstName()
                + ", "
                + members.get(1).effectiveFirstName()
                + " +"
                + (members.size() - 2);
    }

    private static String commonLastName(List<BaseStudent> members) {
        String firstLast = nz(members.get(0).lastName());
        if (firstLast.isEmpty()) {
            return "";
        }
        for (int i = 1; i < members.size(); i++) {
            if (!firstLast.equalsIgnoreCase(nz(members.get(i).lastName()))) {
                return "";
            }
        }
        return firstLast;
    }

    private static String formatLastFirstName(BaseStudent st) {
        if (!st.lastName().isBlank() && !st.effectiveFirstName().isBlank()) {
            return st.lastName() + ", " + st.effectiveFirstName();
        }
        return st.displayName();
    }

    private static String buildFolderIdGradeLine(String localId, String gradeLevel) {
        StringBuilder sb = new StringBuilder();
        if (!localId.isBlank()) {
            sb.append("ID: ").append(localId);
        }
        if (!gradeLevel.isBlank()) {
            if (!sb.isEmpty()) {
                sb.append(" \u00B7 ");
            }
            sb.append("Grade ").append(gradeLevel);
        }
        return sb.toString();
    }

    private static String buildStudentReference(BaseStudent st) {
        StringBuilder sb = new StringBuilder("Re: ");
        sb.append(st.displayName());
        if (!st.gradeLevel().isBlank()) {
            sb.append(" \u00B7 Grade ").append(st.gradeLevel());
        }
        if (!st.localId().isBlank()) {
            sb.append(" \u00B7 ID ").append(st.localId());
        }
        return sb.toString();
    }

    private static List<String> gradeFilterCandidates(String rawGrade) {
        String g = rawGrade.strip().toUpperCase(Locale.ROOT);
        if (g.length() == 1 && g.charAt(0) >= '1' && g.charAt(0) <= '9') {
            return List.of(g, "0" + g);
        }
        if (g.length() == 2 && g.charAt(0) == '0' && g.charAt(1) >= '1' && g.charAt(1) <= '9') {
            return List.of(g, g.substring(1));
        }
        return List.of(g);
    }

    private static Long parsePositiveLongOrNull(String raw) {
        try {
            long parsed = Long.parseLong(raw);
            return parsed > 0 ? parsed : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static <T> List<List<T>> partition(List<T> items, int chunkSize) {
        if (items.isEmpty()) {
            return List.of();
        }
        List<List<T>> chunks = new ArrayList<>((items.size() + chunkSize - 1) / chunkSize);
        for (int i = 0; i < items.size(); i += chunkSize) {
            chunks.add(items.subList(i, Math.min(i + chunkSize, items.size())));
        }
        return chunks;
    }

    private static String placeholders(int count) {
        return String.join(", ", Collections.nCopies(count, "?"));
    }

    private static String escapeLike(String raw) {
        return raw.replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_")
                .replace("[", "\\[");
    }

    private LocalDate today() {
        return LocalDate.now(clock);
    }

    private static Instant readUtcInstant(ResultSet rs, String column) throws SQLException {
        LocalDateTime ldt = rs.getObject(column, LocalDateTime.class);
        if (ldt != null) {
            return ldt.toInstant(ZoneOffset.UTC);
        }
        Timestamp ts = rs.getTimestamp(column);
        return ts != null ? ts.toInstant() : Instant.EPOCH;
    }

    private static boolean isMissingObject(DataAccessException ex) {
        Throwable cur = ex;
        while (cur != null) {
            if (cur instanceof SQLException sqlEx && sqlEx.getErrorCode() == SQL_INVALID_OBJECT_NAME) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    private static String emptyToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.strip();
    }

    private static String nz(String value) {
        return value == null ? "" : value.strip();
    }
}
