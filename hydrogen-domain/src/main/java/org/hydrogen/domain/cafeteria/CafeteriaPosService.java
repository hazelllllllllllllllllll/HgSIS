package org.hydrogen.domain.cafeteria;

import static org.hydrogen.domain.cafeteria.CafeteriaPhase2Models.centsToDollars;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.cafeteria.CafeteriaAccessService.DeskAccess;
import org.hydrogen.domain.cafeteria.CafeteriaPhase2Models.*;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.spi.cafeteria.ChildNutritionCompliancePack;
import org.hydrogen.spi.cafeteria.ChildNutritionCompliancePack.MealPriceCalculation;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Serving-line Point of Sale (POS) service for Cafeteria Phase 2 ({@code V026}/{@code V027}).
 *
 * <p>Enforces:
 * <ul>
 *   <li>Sub-second serving-line lookup by SIS ID, barcode token, lunch PIN digest, name, or homeroom
 *       gated on {@code cafeteria.pos_operate} and school reach;</li>
 *   <li>Strict USDA 7 CFR 245.8 zero-overt-identification: POS callers receive opaque {@code T1}/{@code T2}/{@code T3}
 *       keys and numeric {@link BigDecimal} prices only (never Free/Reduced/Paid strings);</li>
 *   <li>Live {@code V017} {@code dbo.health_alerts} severe-allergy hard-stop requiring explicit
 *       {@code allergyConfirmed = true} before posting a tray;</li>
 *   <li>Idempotent {@code client_txn_uuid} checkout posting into append-only
 *       {@code dbo.cafeteria_ledger_transactions} serialized per student via {@link AppLockService};</li>
 *   <li>Offline IndexedDB batch synchronization with duplicate-reimbursable-meal conflict queueing and
 *       Director resolution (reclassify as 2nd meal, void with offsetting ledger entry, or dismiss).</li>
 * </ul>
 */
public class CafeteriaPosService {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {};
    private static final int LOCK_TIMEOUT_SECONDS = 10;
    private static final int DEFAULT_BREAKFAST_PAID_CENTS = 200;
    private static final int DEFAULT_BREAKFAST_REDUCED_CENTS = 30;
    private static final int DEFAULT_LUNCH_PAID_CENTS = 325;
    private static final int DEFAULT_LUNCH_REDUCED_CENTS = 40;

    private final CafeteriaAccessService access;
    private final ChildNutritionCompliancePack nutritionPack;
    private final AppLockService locks;
    private final Clock clock;
    private final ZoneId districtZone;

    public CafeteriaPosService(
            CafeteriaAccessService access,
            ChildNutritionCompliancePack nutritionPack,
            AppLockService locks) {
        this(access, nutritionPack, locks,
                Clock.system(PortalAccessService.DISTRICT_ZONE), PortalAccessService.DISTRICT_ZONE);
    }

    public CafeteriaPosService(
            CafeteriaAccessService access,
            ChildNutritionCompliancePack nutritionPack,
            AppLockService locks,
            Clock clock,
            ZoneId districtZone) {
        this.access = Objects.requireNonNull(access, "access");
        this.nutritionPack = Objects.requireNonNull(nutritionPack, "nutritionPack");
        this.locks = Objects.requireNonNull(locks, "locks");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.districtZone = Objects.requireNonNull(districtZone, "districtZone");
    }

    /** Thrown when a student has an active V017 severe-allergy or dietary hard-stop and confirmation was omitted. */
    public static final class AllergyConfirmationRequiredException extends IllegalStateException {

        private static final long serialVersionUID = 1L;
        private final long studentId;
        private final List<PosAllergyFlag> flags;

        public AllergyConfirmationRequiredException(long studentId, List<PosAllergyFlag> flags) {
            super("Tray safety confirmation is required for active allergy alerts before completing this sale.");
            this.studentId = studentId;
            this.flags = flags == null ? List.of() : List.copyOf(flags);
        }

        public long studentId() {
            return studentId;
        }

        public List<PosAllergyFlag> flags() {
            return flags;
        }
    }

    /** Computes deterministic SHA-256 hex digest for serving-line lunch PIN lookup ({@code pos_pin_hmac}). */
    public static String pinDigest(String rawPin) {
        if (rawPin == null || rawPin.isBlank()) {
            throw new IllegalArgumentException("PIN must not be blank.");
        }
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(("cafeteria-pin:" + rawPin.trim()).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    // ---- 1. Serving-Line Student Lookup & Homeroom Monogram Roster -------------------------------------

    /**
     * Sub-second serving-line lookup by exact SIS ID, barcode token, lunch PIN, or student name prefix.
     *
     * <p>Returns strictly stigma-free {@link PosStudentCard} entries (opaque {@code T1}/{@code T2}/{@code T3}
     * tier keys and numeric prices only).
     */
    public List<PosStudentCard> lookupStudents(
            DataSource ds, long actorUserId, long schoolId, String query, int limit) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = requirePosAccess(ds, actorUserId, schoolId);
        String q = query == null ? "" : query.trim();
        if (q.isEmpty()) {
            return List.of();
        }
        int capped = Math.max(1, Math.min(limit <= 0 ? 15 : limit, 50));
        JdbcClient jdbc = JdbcClient.create(ds);
        String pinHash = isNumericPin(q) ? pinDigest(q) : "";
        String like = "%" + q + "%";

        List<Long> studentIds = jdbc.sql("""
                        SELECT TOP (?) s.id
                        FROM dbo.students AS s
                        LEFT JOIN dbo.cafeteria_accounts AS a
                               ON a.student_id = s.id AND a.account_type = N'student'
                        WHERE s.status = N'active'
                          AND s.school_id = ?
                          AND (
                              s.sis_id = ?
                              OR a.barcode_token = ?
                              OR (LEN(?) > 0 AND a.pos_pin_hmac = ?)
                              OR s.last_name LIKE ?
                              OR s.first_name LIKE ?
                              OR (s.first_name + N' ' + s.last_name) LIKE ?
                          )
                        ORDER BY
                            CASE WHEN s.sis_id = ? OR a.barcode_token = ? OR (LEN(?) > 0 AND a.pos_pin_hmac = ?) THEN 0 ELSE 1 END,
                            s.last_name, s.first_name
                        """)
                .params(capped, schoolId, q, q, pinHash, pinHash, like, like, like, q, q, pinHash, pinHash)
                .query(Long.class)
                .list();

        return buildStudentCards(jdbc, schoolId, studentIds, desk);
    }

    /** Loads a single student's stigma-free POS card by student ID within the cashier's school reach. */
    public Optional<PosStudentCard> loadStudentCard(DataSource ds, long actorUserId, long schoolId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = requirePosAccess(ds, actorUserId, schoolId);
        if (studentId <= 0) {
            return Optional.empty();
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        List<PosStudentCard> cards = buildStudentCards(jdbc, schoolId, List.of(studentId), desk);
        return cards.isEmpty() ? Optional.empty() : Optional.of(cards.getFirst());
    }

    /** Lists homeroom sections at a school for the elementary monogram tap-grid. */
    public List<HomeroomOption> listHomerooms(DataSource ds, long actorUserId, long schoolId) {
        Objects.requireNonNull(ds, "ds");
        requirePosAccess(ds, actorUserId, schoolId);
        JdbcClient jdbc = JdbcClient.create(ds);
        long yearId = currentSchoolYearId(jdbc);
        if (yearId <= 0) {
            return List.of();
        }
        return jdbc.sql("""
                        SELECT sec.id,
                               COALESCE(
                                   NULLIF(LTRIM(RTRIM(sec.room COLLATE DATABASE_DEFAULT)), N''),
                                   sec.section_number COLLATE DATABASE_DEFAULT) AS room_label,
                               c.title AS course_title,
                               COALESCE(u.display_name COLLATE DATABASE_DEFAULT, N'Unassigned') AS teacher_name
                        FROM dbo.sections AS sec
                        JOIN dbo.courses AS c ON c.id = sec.course_id
                        LEFT JOIN dbo.bell_periods AS bp ON bp.id = sec.bell_period_id
                        LEFT JOIN dbo.section_teachers AS st
                               ON st.section_id = sec.id AND st.active = 1 AND st.teacher_role = N'primary'
                        LEFT JOIN dbo.users AS u ON u.id = st.user_id
                        WHERE sec.school_id = ?
                          AND sec.school_year_id = ?
                          AND sec.active = 1
                        ORDER BY CASE WHEN COALESCE(bp.is_homeroom, 0) = 1 THEN 0 ELSE 1 END,
                                 COALESCE(bp.sort_order, 0), sec.room, sec.section_number
                        """)
                .params(schoolId, yearId)
                .query((rs, n) -> {
                    String room = rs.getString("room_label");
                    String teacher = rs.getString("teacher_name");
                    String title = rs.getString("course_title");
                    String label = room + " · " + teacher + " (" + title + ")";
                    return new HomeroomOption(rs.getLong("id"), label, room, teacher);
                })
                .list();
    }

    /** Loads the elementary homeroom monogram tap-grid roster for one section. */
    public List<PosStudentCard> loadHomeroomRoster(DataSource ds, long actorUserId, long schoolId, long sectionId) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = requirePosAccess(ds, actorUserId, schoolId);
        JdbcClient jdbc = JdbcClient.create(ds);
        List<Long> studentIds = jdbc.sql("""
                        SELECT ss.student_id
                        FROM dbo.student_schedules AS ss
                        JOIN dbo.sections AS sec ON sec.id = ss.section_id
                        JOIN dbo.students AS s ON s.id = ss.student_id
                        WHERE ss.section_id = ?
                          AND sec.school_id = ?
                          AND ss.status = N'active'
                          AND s.status = N'active'
                        ORDER BY s.last_name, s.first_name
                        """)
                .params(sectionId, schoolId)
                .query(Long.class)
                .list();
        return buildStudentCards(jdbc, schoolId, studentIds, desk);
    }

    /**
     * Lists active POS menu items priced numerically for the given student (or standard paid prices if no student
     * is selected yet), flagging FDA Big-9 allergen intersections and duplicate-reimbursable 2nd-meal fallback.
     */
    public List<PosMenuItem> listMenuItemsForStudent(
            DataSource ds, long actorUserId, long schoolId, Long studentId, String mealPeriod) {
        Objects.requireNonNull(ds, "ds");
        requirePosAccess(ds, actorUserId, schoolId);
        String period = normalizeMealPeriod(mealPeriod);
        JdbcClient jdbc = JdbcClient.create(ds);

        DistrictPolicy policy = loadDistrictPolicy(jdbc);
        SchoolProgram schoolProg = loadSchoolProgram(jdbc, schoolId);
        LocalDate today = LocalDate.now(clock.withZone(districtZone));

        String internalElig = ChildNutritionCompliancePack.STATUS_PAID;
        boolean alreadyClaimed = false;
        Set<String> studentAllergens = Set.of();

        if (studentId != null && studentId > 0) {
            long yearId = currentSchoolYearId(jdbc);
            internalElig = loadInternalEligibility(jdbc, studentId, yearId, today);
            alreadyClaimed = hasClaimedReimbursableMeal(jdbc, studentId, today, period);
            List<PosAllergyFlag> flags = loadAllergyFlags(jdbc, studentId);
            Set<String> tags = new LinkedHashSet<>();
            for (PosAllergyFlag f : flags) {
                for (String t : f.allergenTags()) {
                    tags.add(t.toLowerCase(Locale.ROOT));
                }
            }
            studentAllergens = tags;
        }

        record RawMenu(long id, String code, String name, String category, boolean reimbursable,
                       String mealPeriod, int paidCents, int reducedCents, String allergenJson) {}
        List<RawMenu> items = jdbc.sql("""
                        SELECT id, item_code, display_name, category, is_reimbursable, meal_period,
                               paid_price_cents, reduced_price_cents, allergen_tags_json
                        FROM dbo.cafeteria_menu_items
                        WHERE active = 1
                          AND (school_id IS NULL OR school_id = ?)
                          AND (meal_period = ? OR meal_period = N'any')
                        ORDER BY is_reimbursable DESC, sort_order ASC, display_name ASC
                        """)
                .params(schoolId, period)
                .query((rs, n) -> new RawMenu(
                        rs.getLong("id"),
                        rs.getString("item_code"),
                        rs.getString("display_name"),
                        rs.getString("category"),
                        rs.getBoolean("is_reimbursable"),
                        rs.getString("meal_period"),
                        rs.getInt("paid_price_cents"),
                        rs.getInt("reduced_price_cents"),
                        rs.getString("allergen_tags_json")))
                .list();

        List<PosMenuItem> out = new ArrayList<>(items.size());
        for (RawMenu item : items) {
            List<String> itemTags = parseStringList(item.allergenJson());
            boolean conflict = false;
            for (String tag : itemTags) {
                if (studentAllergens.contains(tag.toLowerCase(Locale.ROOT))) {
                    conflict = true;
                    break;
                }
            }
            int payableCents;
            boolean secondMealFallback = false;
            if (item.reimbursable()) {
                boolean isFirst = !alreadyClaimed;
                secondMealFallback = alreadyClaimed;
                MealPriceCalculation calc = nutritionPack.calculateMealPricing(
                        schoolProg.mealProgramMode(),
                        policy.stateUniversalFreeMeals(),
                        internalElig,
                        isFirst,
                        item.paidCents(),
                        item.reducedCents());
                payableCents = calc.studentPayableCents();
            } else {
                payableCents = item.paidCents();
            }
            out.add(new PosMenuItem(
                    item.id(),
                    item.code(),
                    item.name(),
                    item.category(),
                    item.reimbursable(),
                    item.mealPeriod(),
                    payableCents,
                    centsToDollars(payableCents),
                    itemTags,
                    conflict,
                    secondMealFallback));
        }
        return out;
    }

    // ---- 2. Idempotent POS Checkout (AppLockService + V017 Allergy Hard-Stop + Append-Only Ledger) -----

    /**
     * Posts a serving-line POS sale atomically under a per-student SQL Server application lock.
     *
     * <p>Guarantees:
     * <ul>
     *   <li>Idempotent on {@code client_txn_uuid}: replays return the original receipt without double-charging.</li>
     *   <li>Rejects trays for students with active {@code V017} severe allergies or hard-stop dietary notes
     *       unless {@code allergyConfirmed = true}.</li>
     *   <li>Writes exact integer cents to {@code dbo.cafeteria_pos_sales}, {@code dbo.cafeteria_pos_sale_items},
     *       and append-only {@code dbo.cafeteria_ledger_transactions}, updating {@code dbo.cafeteria_accounts}
     *       and shift cash/check expected totals in one transaction.</li>
     *   <li>When {@code offlineCaptured = true} and a duplicate reimbursable meal already exists for the
     *       student/date/period, commits the sale with {@code sync_conflict = 1} and inserts an open
     *       {@code dbo.cafeteria_sync_conflicts} row for Director resolution.</li>
     * </ul>
     */
    public PosSaleReceipt postSale(DataSource ds, long actorUserId, PosSaleRequest request) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(request, "request");
        requirePosAccess(ds, actorUserId, request.schoolId());

        if (request.studentId() <= 0) {
            throw new IllegalArgumentException("studentId must be positive.");
        }
        if (request.shiftId() <= 0) {
            throw new IllegalArgumentException("An open shiftId is required to post a POS sale.");
        }
        if (request.items().isEmpty()) {
            throw new IllegalArgumentException("At least one menu item is required.");
        }
        String mealPeriod = normalizeMealPeriod(request.mealPeriod());
        String tenderType = normalizeTenderType(request.tenderType());
        String clientTxnUuid = (request.clientTxnUuid() == null || request.clientTxnUuid().isBlank())
                ? UUID.randomUUID().toString()
                : request.clientTxnUuid().trim();
        if (clientTxnUuid.length() > 36) {
            throw new IllegalArgumentException("clientTxnUuid must be at most 36 characters.");
        }

        String lockKey = "cafeteria:student:" + request.studentId();
        return locks.withTransactionLock(ds, lockKey, LOCK_TIMEOUT_SECONDS, jdbc -> {
            // 1. Idempotency check by client_txn_uuid.
            Optional<PosSaleReceipt> existing = findExistingSaleReceipt(jdbc, clientTxnUuid);
            if (existing.isPresent()) {
                return existing.get();
            }

            // 2. Validate student belongs to the requested school (or enrolled there).
            Long studentSchoolId = jdbc.sql("SELECT school_id FROM dbo.students WHERE id = ? AND status = N'active'")
                    .param(request.studentId())
                    .query(Long.class)
                    .optional()
                    .orElseThrow(() -> new IllegalArgumentException("Active student not found: " + request.studentId()));
            if (studentSchoolId != request.schoolId()) {
                throw new SecurityException("Student does not belong to the active POS school.");
            }

            // 3. Validate shift belongs to this school and is open (offline sync permits submitted shifts at same school).
            record ShiftInfo(long schoolId, LocalDate serviceDate, String status) {}
            ShiftInfo shift = jdbc.sql("SELECT school_id, service_date, status FROM dbo.cafeteria_pos_shifts WHERE id = ?")
                    .param(request.shiftId())
                    .query((rs, n) -> new ShiftInfo(
                            rs.getLong("school_id"),
                            rs.getDate("service_date").toLocalDate(),
                            rs.getString("status")))
                    .optional()
                    .orElseThrow(() -> new IllegalArgumentException("POS shift not found: " + request.shiftId()));
            if (shift.schoolId() != request.schoolId()) {
                throw new SecurityException("POS shift belongs to a different school.");
            }
            if (!request.offlineCaptured() && !"open".equals(shift.status())) {
                throw new IllegalStateException("POS shift is already closed; open a new shift before ringing sales.");
            }

            // 4. V017 Severe-Allergy & Dietary Hard-Stop Gate.
            List<PosAllergyFlag> allergyFlags = loadAllergyFlags(jdbc, request.studentId());
            boolean hardStopPresent = allergyFlags.stream().anyMatch(PosAllergyFlag::hardStop);
            if (hardStopPresent && !request.allergyConfirmed()) {
                throw new AllergyConfirmationRequiredException(request.studentId(), allergyFlags);
            }

            // 5. Load district/school policy, internal eligibility, and student account.
            DistrictPolicy policy = loadDistrictPolicy(jdbc);
            SchoolProgram schoolProg = loadSchoolProgram(jdbc, request.schoolId());
            long yearId = currentSchoolYearId(jdbc);
            LocalDate serviceDate = shift.serviceDate();
            String internalElig = loadInternalEligibility(jdbc, request.studentId(), yearId, serviceDate);
            boolean alreadyClaimedReimbursable = hasClaimedReimbursableMeal(jdbc, request.studentId(), serviceDate, mealPeriod);

            // 6. Price each line item via ChildNutritionCompliancePack.
            record PricedLine(long menuItemId, String name, String category, int qty, int unitCents,
                              int lineTotalCents, boolean isReimbursable, boolean isSecondMeal,
                              String claimingTier, boolean stateUniversalSubsidized) {}
            List<PricedLine> pricedLines = new ArrayList<>();
            boolean claimedInThisSale = false;
            boolean duplicateReimbursableConflict = false;
            boolean hasNonReimbursableItem = false;
            int totalCents = 0;
            String saleClaimingTier = mapClaimingTier(schoolProg.mealProgramMode(), internalElig);
            boolean saleStateUniversal = false;

            for (PosSaleLineInput input : request.items()) {
                record MenuRow(long id, String name, String category, boolean reimbursable,
                               int paidCents, int reducedCents) {}
                MenuRow item = jdbc.sql("""
                                SELECT id, display_name, category, is_reimbursable, paid_price_cents, reduced_price_cents
                                FROM dbo.cafeteria_menu_items
                                WHERE id = ? AND active = 1 AND (school_id IS NULL OR school_id = ?)
                                """)
                        .params(input.menuItemId(), request.schoolId())
                        .query((rs, n) -> new MenuRow(
                                rs.getLong("id"),
                                rs.getString("display_name"),
                                rs.getString("category"),
                                rs.getBoolean("is_reimbursable"),
                                rs.getInt("paid_price_cents"),
                                rs.getInt("reduced_price_cents")))
                        .optional()
                        .orElseThrow(() -> new IllegalArgumentException("Menu item not found: " + input.menuItemId()));

                if (item.reimbursable()) {
                    boolean isDuplicate = alreadyClaimedReimbursable || claimedInThisSale;
                    if (isDuplicate && request.offlineCaptured()) {
                        // Offline sync never silently drops a real food transaction; commit and flag conflict.
                        duplicateReimbursableConflict = true;
                        MealPriceCalculation calc = nutritionPack.calculateMealPricing(
                                schoolProg.mealProgramMode(), policy.stateUniversalFreeMeals(),
                                internalElig, true, item.paidCents(), item.reducedCents());
                        int lineTotal = Math.multiplyExact(calc.studentPayableCents(), input.quantity());
                        totalCents = Math.addExact(totalCents, lineTotal);
                        saleClaimingTier = mapBucketToSnapshot(calc.federalClaimBucket(), schoolProg.mealProgramMode(), internalElig);
                        saleStateUniversal = saleStateUniversal || calc.stateUniversalSubsidized();
                        pricedLines.add(new PricedLine(
                                item.id(), item.name(), item.category(), input.quantity(),
                                calc.studentPayableCents(), lineTotal, true, false,
                                saleClaimingTier, calc.stateUniversalSubsidized()));
                        claimedInThisSale = true;
                    } else if (isDuplicate) {
                        // Online register automatically switches duplicate reimbursable tap to 2nd meal pricing.
                        MealPriceCalculation calc = nutritionPack.calculateMealPricing(
                                schoolProg.mealProgramMode(), policy.stateUniversalFreeMeals(),
                                internalElig, false, item.paidCents(), item.reducedCents());
                        int lineTotal = Math.multiplyExact(calc.studentPayableCents(), input.quantity());
                        totalCents = Math.addExact(totalCents, lineTotal);
                        hasNonReimbursableItem = true;
                        pricedLines.add(new PricedLine(
                                item.id(), item.name(), item.category(), input.quantity(),
                                calc.studentPayableCents(), lineTotal, false, true,
                                "paid", false));
                    } else {
                        MealPriceCalculation calc = nutritionPack.calculateMealPricing(
                                schoolProg.mealProgramMode(), policy.stateUniversalFreeMeals(),
                                internalElig, true, item.paidCents(), item.reducedCents());
                        int lineTotal = Math.multiplyExact(calc.studentPayableCents(), input.quantity());
                        totalCents = Math.addExact(totalCents, lineTotal);
                        saleClaimingTier = mapBucketToSnapshot(calc.federalClaimBucket(), schoolProg.mealProgramMode(), internalElig);
                        saleStateUniversal = saleStateUniversal || calc.stateUniversalSubsidized();
                        pricedLines.add(new PricedLine(
                                item.id(), item.name(), item.category(), input.quantity(),
                                calc.studentPayableCents(), lineTotal, true, false,
                                saleClaimingTier, calc.stateUniversalSubsidized()));
                        claimedInThisSale = true;
                    }
                } else {
                    hasNonReimbursableItem = true;
                    int lineTotal = Math.multiplyExact(item.paidCents(), input.quantity());
                    totalCents = Math.addExact(totalCents, lineTotal);
                    pricedLines.add(new PricedLine(
                            item.id(), item.name(), item.category(), input.quantity(),
                            item.paidCents(), lineTotal, false, false,
                            "paid", false));
                }
            }

            // 7. Ensure student account exists and evaluate parent restrictions & anti-shaming rules.
            long accountId = ensureStudentAccount(ds, actorUserId, request.studentId(), request.schoolId());
            record AcctState(long balanceCents, boolean alacarteBlocked, boolean secondMealBlocked) {}
            AcctState acct = jdbc.sql("""
                            SELECT balance_cents, alacarte_blocked, second_meal_blocked
                            FROM dbo.cafeteria_accounts
                            WHERE id = ?
                            """)
                    .param(accountId)
                    .query((rs, n) -> new AcctState(
                            rs.getLong("balance_cents"),
                            rs.getBoolean("alacarte_blocked"),
                            rs.getBoolean("second_meal_blocked")))
                    .single();

            boolean restrictionConflict = false;
            if (hasNonReimbursableItem && acct.alacarteBlocked()) {
                if (request.offlineCaptured()) {
                    restrictionConflict = true;
                } else {
                    throw new IllegalStateException("Non-reimbursable items are restricted by family account settings.");
                }
            }
            if (pricedLines.stream().anyMatch(PricedLine::isSecondMeal) && acct.secondMealBlocked()) {
                if (request.offlineCaptured()) {
                    restrictionConflict = true;
                } else {
                    throw new IllegalStateException("Second meals are restricted by family account settings.");
                }
            }

            // Anti-shaming policy: never deny a reimbursable meal for negative balance when allow_reimbursable_negative = 1.
            String effectiveTender = totalCents == 0 ? "zero_dollar" : tenderType;
            int cashTendered = Math.max(0, request.cashTenderedCents());
            int changeDue = ("cash".equals(effectiveTender) && cashTendered > totalCents)
                    ? cashTendered - totalCents : 0;
            long accountDebitCents = switch (effectiveTender) {
                case "account" -> totalCents;
                case "mixed" -> Math.max(0, totalCents - cashTendered);
                default -> 0L;
            };
            long projectedBalance = acct.balanceCents() - accountDebitCents;
            if (!request.offlineCaptured() && hasNonReimbursableItem && accountDebitCents > 0
                    && projectedBalance < policy.blockAlacarteBelowCents()) {
                throw new IllegalStateException(
                        "A la carte items are unavailable at the current balance; reimbursable meals remain available.");
            }
            if (!request.offlineCaptured() && !policy.allowReimbursableNegative() && accountDebitCents > 0
                    && projectedBalance < 0) {
                throw new IllegalStateException("Account balance is insufficient for this charge.");
            }

            boolean syncConflict = duplicateReimbursableConflict || restrictionConflict;
            Instant now = clock.instant();
            LocalDateTime nowUtc = LocalDateTime.ofInstant(now, ZoneOffset.UTC);
            LocalDateTime offlineAtUtc = request.offlineCaptured()
                    ? LocalDateTime.ofInstant(
                            request.offlineCapturedAt() != null ? request.offlineCapturedAt() : now,
                            ZoneOffset.UTC)
                    : null;

            // 8. Persist sale header, items, append-only ledger transaction, account balance, shift totals, and conflict.
            final int finalTotalCents = totalCents;
            final boolean finalClaimedInThisSale = claimedInThisSale;
            final String finalSaleClaimingTier = saleClaimingTier;
            final boolean finalSaleStateUniversal = saleStateUniversal;
            final boolean finalDuplicateReimbursableConflict = duplicateReimbursableConflict;
            try {
                return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                    long saleId;
                    try (PreparedStatement ps = conn.prepareStatement("""
                            INSERT INTO dbo.cafeteria_pos_sales (
                                client_txn_uuid, school_id, shift_id, account_id, service_date, meal_period,
                                total_cents, total_dollars, tender_type, cash_tendered_cents, change_due_cents,
                                contains_reimbursable_meal, claiming_tier_snapshot, state_universal_subsidized,
                                allergy_alert_present, allergy_alert_acknowledged, allergy_ack_user_id, allergy_ack_at,
                                offline_captured, offline_captured_at, sync_conflict, status, cashier_user_id, created_at
                            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, N'completed', ?, ?)
                            """, Statement.RETURN_GENERATED_KEYS)) {
                        ps.setString(1, clientTxnUuid);
                        ps.setLong(2, request.schoolId());
                        ps.setLong(3, request.shiftId());
                        ps.setLong(4, accountId);
                        ps.setDate(5, Date.valueOf(serviceDate));
                        ps.setString(6, mealPeriod);
                        ps.setInt(7, finalTotalCents);
                        ps.setBigDecimal(8, centsToDollars(finalTotalCents));
                        ps.setString(9, effectiveTender);
                        ps.setInt(10, cashTendered);
                        ps.setInt(11, changeDue);
                        ps.setBoolean(12, finalClaimedInThisSale);
                        ps.setString(13, finalSaleClaimingTier);
                        ps.setBoolean(14, finalSaleStateUniversal);
                        ps.setBoolean(15, hardStopPresent);
                        ps.setBoolean(16, hardStopPresent && request.allergyConfirmed());
                        if (hardStopPresent && request.allergyConfirmed()) {
                            ps.setLong(17, actorUserId);
                            ps.setObject(18, nowUtc);
                        } else {
                            ps.setNull(17, Types.BIGINT);
                            ps.setNull(18, Types.TIMESTAMP);
                        }
                        ps.setBoolean(19, request.offlineCaptured());
                        if (offlineAtUtc != null) {
                            ps.setObject(20, offlineAtUtc);
                        } else {
                            ps.setNull(20, Types.TIMESTAMP);
                        }
                        ps.setBoolean(21, syncConflict);
                        ps.setLong(22, actorUserId);
                        ps.setObject(23, nowUtc);
                        ps.executeUpdate();
                        try (ResultSet keys = ps.getGeneratedKeys()) {
                            keys.next();
                            saleId = keys.getLong(1);
                        }
                    }

                    try (PreparedStatement ps = conn.prepareStatement("""
                            INSERT INTO dbo.cafeteria_pos_sale_items (
                                sale_id, menu_item_id, item_name_snapshot, category_snapshot,
                                quantity, unit_price_cents, line_total_cents, is_reimbursable, is_second_meal
                            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                            """)) {
                        for (PricedLine line : pricedLines) {
                            ps.setLong(1, saleId);
                            ps.setLong(2, line.menuItemId());
                            ps.setString(3, line.name());
                            ps.setString(4, line.category());
                            ps.setShort(5, (short) line.qty());
                            ps.setInt(6, line.unitCents());
                            ps.setInt(7, line.lineTotalCents());
                            ps.setBoolean(8, line.isReimbursable());
                            ps.setBoolean(9, line.isSecondMeal());
                            ps.addBatch();
                        }
                        ps.executeBatch();
                    }

                    long balanceAfter = acct.balanceCents() - accountDebitCents;
                    long ledgerDelta = -accountDebitCents;
                    if (accountDebitCents != 0) {
                        try (PreparedStatement ps = conn.prepareStatement("""
                                UPDATE dbo.cafeteria_accounts
                                SET balance_cents = ?, balance_dollars = ?, updated_at = ?
                                WHERE id = ?
                                """)) {
                            ps.setLong(1, balanceAfter);
                            ps.setBigDecimal(2, centsToDollars(balanceAfter));
                            ps.setObject(3, nowUtc);
                            ps.setLong(4, accountId);
                            ps.executeUpdate();
                        }
                    }

                    try (PreparedStatement ps = conn.prepareStatement("""
                            INSERT INTO dbo.cafeteria_ledger_transactions (
                                account_id, entry_type, amount_cents, amount_dollars,
                                balance_after_cents, balance_after_dollars,
                                sale_id, shift_id, external_ref, memo, created_by_user_id, created_at
                            ) VALUES (?, N'pos_sale', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                            """)) {
                        ps.setLong(1, accountId);
                        ps.setLong(2, ledgerDelta);
                        ps.setBigDecimal(3, centsToDollars(ledgerDelta));
                        ps.setLong(4, balanceAfter);
                        ps.setBigDecimal(5, centsToDollars(balanceAfter));
                        ps.setLong(6, saleId);
                        ps.setLong(7, request.shiftId());
                        ps.setString(8, clientTxnUuid);
                        ps.setString(9, "POS " + mealPeriod + " sale (" + effectiveTender + ")");
                        ps.setLong(10, actorUserId);
                        ps.setObject(11, nowUtc);
                        ps.executeUpdate();
                    }

                    // Update shift expected cash/check drawer totals when cash or check was tendered.
                    int netCashCollected = ("cash".equals(effectiveTender) || "mixed".equals(effectiveTender))
                            ? Math.max(0, cashTendered - changeDue) : 0;
                    int netCheckCollected = "check".equals(effectiveTender) ? finalTotalCents : 0;
                    if (netCashCollected > 0 || netCheckCollected > 0) {
                        try (PreparedStatement ps = conn.prepareStatement("""
                                UPDATE dbo.cafeteria_pos_shifts
                                SET expected_cash_cents = expected_cash_cents + ?,
                                    expected_check_cents = expected_check_cents + ?
                                WHERE id = ?
                                """)) {
                            ps.setLong(1, netCashCollected);
                            ps.setLong(2, netCheckCollected);
                            ps.setLong(3, request.shiftId());
                            ps.executeUpdate();
                        }
                    }

                    Long conflictId = null;
                    if (syncConflict) {
                        String conflictType = finalDuplicateReimbursableConflict
                                ? "duplicate_reimbursable_meal"
                                : "restriction_violated_offline";
                        String detailsJson = JSON.writeValueAsString(Map.of(
                                "clientTxnUuid", clientTxnUuid,
                                "mealPeriod", mealPeriod,
                                "serviceDate", serviceDate.toString(),
                                "reason", finalDuplicateReimbursableConflict
                                        ? "Student already had a completed reimbursable meal for this date and period."
                                        : "Family account restriction detected during offline sync."));
                        try (PreparedStatement ps = conn.prepareStatement("""
                                INSERT INTO dbo.cafeteria_sync_conflicts (
                                    sale_id, school_id, account_id, conflict_type, details_json, status, created_at
                                ) VALUES (?, ?, ?, ?, ?, N'open', ?)
                                """, Statement.RETURN_GENERATED_KEYS)) {
                            ps.setLong(1, saleId);
                            ps.setLong(2, request.schoolId());
                            ps.setLong(3, accountId);
                            ps.setString(4, conflictType);
                            ps.setString(5, detailsJson);
                            ps.setObject(6, nowUtc);
                            ps.executeUpdate();
                            try (ResultSet keys = ps.getGeneratedKeys()) {
                                keys.next();
                                conflictId = keys.getLong(1);
                            }
                        }
                    }

                    return new PosSaleReceipt(
                            saleId,
                            clientTxnUuid,
                            accountId,
                            request.studentId(),
                            mealPeriod,
                            finalTotalCents,
                            centsToDollars(finalTotalCents),
                            balanceAfter,
                            centsToDollars(balanceAfter),
                            false,
                            syncConflict,
                            conflictId,
                            hardStopPresent && request.allergyConfirmed(),
                            now);
                });
            } catch (SQLException e) {
                throw new IllegalStateException("Failed to post POS sale.", e);
            }
        });
    }

    // ---- 3. Offline Batch Sync & Conflict Queue Resolution ---------------------------------------------

    /** Flushes a batch of IndexedDB offline-queued sales idempotently. */
    public PosBatchSyncResult syncOfflineBatch(DataSource ds, long actorUserId, List<PosSaleRequest> batch) {
        Objects.requireNonNull(ds, "ds");
        if (batch == null || batch.isEmpty()) {
            return new PosBatchSyncResult(0, 0, 0, 0, 0, List.of(), List.of());
        }
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.posEnabled() || !desk.canOperatePos()) {
            throw new SecurityException("Not authorized to sync offline POS sales.");
        }

        List<PosSaleReceipt> receipts = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        int posted = 0;
        int duplicates = 0;
        int conflicts = 0;
        int failed = 0;

        for (PosSaleRequest raw : batch) {
            if (raw == null) {
                failed++;
                errors.add("Null offline sale payload.");
                continue;
            }
            PosSaleRequest offlineReq = new PosSaleRequest(
                    raw.clientTxnUuid(),
                    raw.schoolId(),
                    raw.shiftId(),
                    raw.studentId(),
                    raw.mealPeriod(),
                    raw.tenderType(),
                    raw.cashTenderedCents(),
                    raw.allergyConfirmed(),
                    true,
                    raw.offlineCapturedAt() != null ? raw.offlineCapturedAt() : clock.instant(),
                    raw.items());
            try {
                PosSaleReceipt receipt = postSale(ds, actorUserId, offlineReq);
                receipts.add(receipt);
                if (receipt.duplicateIdempotentReplay()) {
                    duplicates++;
                } else {
                    posted++;
                    if (receipt.syncConflict()) {
                        conflicts++;
                    }
                }
            } catch (RuntimeException e) {
                failed++;
                errors.add((raw.clientTxnUuid() == null ? "unknown" : raw.clientTxnUuid()) + ": " + e.getMessage());
            }
        }
        return new PosBatchSyncResult(batch.size(), posted, duplicates, conflicts, failed, receipts, errors);
    }

    /** Lists offline sync conflicts within the viewer's school reach. */
    public List<SyncConflictRow> listSyncConflicts(DataSource ds, long actorUserId, Long schoolId, boolean openOnly) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.posEnabled()
                || (!desk.canVoidAdjust() && !desk.canViewAccounts() && !desk.canOperatePos())) {
            throw new SecurityException("Not authorized to view POS sync conflicts.");
        }
        if (schoolId != null && !desk.allowsSchool(schoolId)) {
            throw new SecurityException("School is outside your cafeteria reach.");
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        StringBuilder sql = new StringBuilder("""
                SELECT c.id, c.sale_id, c.school_id, sc.name AS school_name, c.account_id,
                       a.student_id,
                       CASE WHEN st.id IS NOT NULL THEN (st.first_name + N' ' + st.last_name)
                            ELSE COALESCE(a.display_label, N'Account') END AS student_name,
                       st.sis_id, c.conflict_type, c.status, c.details_json,
                       c.resolution_note, c.created_at, c.resolved_at
                FROM dbo.cafeteria_sync_conflicts AS c
                JOIN dbo.schools AS sc ON sc.id = c.school_id
                JOIN dbo.cafeteria_accounts AS a ON a.id = c.account_id
                LEFT JOIN dbo.students AS st ON st.id = a.student_id
                WHERE 1 = 1
                """);
        List<Object> params = new ArrayList<>();
        if (openOnly) {
            sql.append(" AND c.status = N'open'");
        }
        if (schoolId != null) {
            sql.append(" AND c.school_id = ?");
            params.add(schoolId);
        } else if (!desk.districtWide()) {
            if (desk.schoolIds().isEmpty()) {
                return List.of();
            }
            sql.append(" AND c.school_id IN (");
            appendPlaceholders(sql, desk.schoolIds().size());
            sql.append(")");
            params.addAll(desk.schoolIds());
        }
        sql.append(" ORDER BY CASE WHEN c.status = N'open' THEN 0 ELSE 1 END, c.created_at DESC");

        return jdbc.sql(sql.toString()).params(params)
                .query((rs, n) -> {
                    long sid = rs.getLong("student_id");
                    Long studentIdVal = rs.wasNull() ? null : sid;
                    LocalDateTime created = rs.getObject("created_at", LocalDateTime.class);
                    LocalDateTime resolved = rs.getObject("resolved_at", LocalDateTime.class);
                    return new SyncConflictRow(
                            rs.getLong("id"),
                            rs.getLong("sale_id"),
                            rs.getLong("school_id"),
                            rs.getString("school_name"),
                            rs.getLong("account_id"),
                            studentIdVal,
                            rs.getString("student_name"),
                            rs.getString("sis_id"),
                            rs.getString("conflict_type"),
                            rs.getString("status"),
                            rs.getString("details_json"),
                            rs.getString("resolution_note"),
                            created == null ? null : created.toInstant(ZoneOffset.UTC),
                            resolved == null ? null : resolved.toInstant(ZoneOffset.UTC));
                })
                .list();
    }

    /**
     * Resolves an open offline sync conflict ({@code reclassified_second_meal}, {@code voided}, or {@code dismissed}).
     *
     * <p>Requires {@code cafeteria.pos_void_adjust}. Voiding posts an offsetting {@code pos_void} credit in
     * append-only {@code dbo.cafeteria_ledger_transactions} under {@link AppLockService}.
     */
    public SyncConflictRow resolveSyncConflict(
            DataSource ds, long actorUserId, long conflictId, String resolutionAction, String resolutionNote) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.posEnabled() || !desk.canVoidAdjust()) {
            throw new SecurityException("Not authorized to resolve POS sync conflicts.");
        }
        String action = resolutionAction == null ? "" : resolutionAction.trim().toLowerCase(Locale.ROOT);
        if (!Set.of("reclassified_second_meal", "voided", "dismissed").contains(action)) {
            throw new IllegalArgumentException("Unsupported conflict resolution action: " + resolutionAction);
        }

        JdbcClient outerJdbc = JdbcClient.create(ds);
        record ConflictMeta(long saleId, long schoolId, long accountId, Long studentId, String status) {}
        ConflictMeta meta = outerJdbc.sql("""
                        SELECT c.sale_id, c.school_id, c.account_id, a.student_id, c.status
                        FROM dbo.cafeteria_sync_conflicts AS c
                        JOIN dbo.cafeteria_accounts AS a ON a.id = c.account_id
                        WHERE c.id = ?
                        """)
                .param(conflictId)
                .query((rs, n) -> {
                    long st = rs.getLong("student_id");
                    return new ConflictMeta(
                            rs.getLong("sale_id"),
                            rs.getLong("school_id"),
                            rs.getLong("account_id"),
                            rs.wasNull() ? null : st,
                            rs.getString("status"));
                })
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Sync conflict not found: " + conflictId));

        if (!desk.allowsSchool(meta.schoolId())) {
            throw new SecurityException("Sync conflict is outside your school reach.");
        }
        if (!"open".equals(meta.status())) {
            throw new IllegalStateException("Sync conflict is already resolved.");
        }

        String lockKey = meta.studentId() != null
                ? "cafeteria:student:" + meta.studentId()
                : "cafeteria:account:" + meta.accountId();
        String note = (resolutionNote == null || resolutionNote.isBlank())
                ? "Resolved as " + action : resolutionNote.trim();
        LocalDateTime nowUtc = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);

        locks.withTransactionLock(ds, lockKey, LOCK_TIMEOUT_SECONDS, jdbc -> {
            try {
                new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                    if ("reclassified_second_meal".equals(action)) {
                        try (PreparedStatement ps = conn.prepareStatement("""
                                UPDATE dbo.cafeteria_pos_sales
                                SET contains_reimbursable_meal = 0, claiming_tier_snapshot = N'paid', sync_conflict = 0
                                WHERE id = ?
                                """)) {
                            ps.setLong(1, meta.saleId());
                            ps.executeUpdate();
                        }
                        try (PreparedStatement ps = conn.prepareStatement("""
                                UPDATE dbo.cafeteria_pos_sale_items
                                SET is_reimbursable = 0, is_second_meal = 1
                                WHERE sale_id = ? AND is_reimbursable = 1
                                """)) {
                            ps.setLong(1, meta.saleId());
                            ps.executeUpdate();
                        }
                    } else if ("voided".equals(action)) {
                        try (PreparedStatement ps = conn.prepareStatement("""
                                UPDATE dbo.cafeteria_pos_sales
                                SET status = N'voided', sync_conflict = 0,
                                    voided_by_user_id = ?, voided_at = ?, void_reason = ?
                                WHERE id = ?
                                """)) {
                            ps.setLong(1, actorUserId);
                            ps.setObject(2, nowUtc);
                            ps.setString(3, note);
                            ps.setLong(4, meta.saleId());
                            ps.executeUpdate();
                        }
                        // Post offsetting pos_void ledger entry if account was debited.
                        long originalDebit = 0L;
                        long shiftId = 0L;
                        try (PreparedStatement ps = conn.prepareStatement("""
                                SELECT amount_cents, shift_id
                                FROM dbo.cafeteria_ledger_transactions
                                WHERE sale_id = ? AND entry_type = N'pos_sale'
                                """)) {
                            ps.setLong(1, meta.saleId());
                            try (ResultSet rs = ps.executeQuery()) {
                                if (rs.next()) {
                                    originalDebit = rs.getLong("amount_cents");
                                    shiftId = rs.getLong("shift_id");
                                }
                            }
                        }
                        long offsetCents = -originalDebit; // positive credit if original was negative
                        long currentBal = 0L;
                        try (PreparedStatement ps = conn.prepareStatement(
                                "SELECT balance_cents FROM dbo.cafeteria_accounts WHERE id = ?")) {
                            ps.setLong(1, meta.accountId());
                            try (ResultSet rs = ps.executeQuery()) {
                                if (rs.next()) {
                                    currentBal = rs.getLong(1);
                                }
                            }
                        }
                        long newBal = currentBal + offsetCents;
                        if (offsetCents != 0) {
                            try (PreparedStatement ps = conn.prepareStatement("""
                                    UPDATE dbo.cafeteria_accounts
                                    SET balance_cents = ?, balance_dollars = ?, updated_at = ?
                                    WHERE id = ?
                                    """)) {
                                ps.setLong(1, newBal);
                                ps.setBigDecimal(2, centsToDollars(newBal));
                                ps.setObject(3, nowUtc);
                                ps.setLong(4, meta.accountId());
                                ps.executeUpdate();
                            }
                        }
                        try (PreparedStatement ps = conn.prepareStatement("""
                                INSERT INTO dbo.cafeteria_ledger_transactions (
                                    account_id, entry_type, amount_cents, amount_dollars,
                                    balance_after_cents, balance_after_dollars,
                                    sale_id, shift_id, memo, created_by_user_id, created_at
                                ) VALUES (?, N'pos_void', ?, ?, ?, ?, ?, ?, ?, ?, ?)
                                """)) {
                            ps.setLong(1, meta.accountId());
                            ps.setLong(2, offsetCents);
                            ps.setBigDecimal(3, centsToDollars(offsetCents));
                            ps.setLong(4, newBal);
                            ps.setBigDecimal(5, centsToDollars(newBal));
                            ps.setLong(6, meta.saleId());
                            if (shiftId > 0) {
                                ps.setLong(7, shiftId);
                            } else {
                                ps.setNull(7, Types.BIGINT);
                            }
                            ps.setString(8, "Void sale #" + meta.saleId() + ": " + note);
                            ps.setLong(9, actorUserId);
                            ps.setObject(10, nowUtc);
                            ps.executeUpdate();
                        }
                    } else {
                        try (PreparedStatement ps = conn.prepareStatement(
                                "UPDATE dbo.cafeteria_pos_sales SET sync_conflict = 0 WHERE id = ?")) {
                            ps.setLong(1, meta.saleId());
                            ps.executeUpdate();
                        }
                    }

                    try (PreparedStatement ps = conn.prepareStatement("""
                            UPDATE dbo.cafeteria_sync_conflicts
                            SET status = ?, resolved_by_user_id = ?, resolved_at = ?, resolution_note = ?
                            WHERE id = ?
                            """)) {
                        ps.setString(1, action);
                        ps.setLong(2, actorUserId);
                        ps.setObject(3, nowUtc);
                        ps.setString(4, note);
                        ps.setLong(5, conflictId);
                        ps.executeUpdate();
                    }
                });
            } catch (SQLException e) {
                throw new IllegalStateException("Failed to resolve sync conflict.", e);
            }
            return null;
        });

        return listSyncConflicts(ds, actorUserId, meta.schoolId(), false).stream()
                .filter(c -> c.conflictId() == conflictId)
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("Resolved sync conflict could not be reloaded."));
    }

    // ---- Internal Helpers ------------------------------------------------------------------------------

    private List<PosStudentCard> buildStudentCards(
            JdbcClient jdbc, long schoolId, List<Long> studentIds, DeskAccess desk) {
        if (studentIds.isEmpty()) {
            return List.of();
        }
        DistrictPolicy policy = loadDistrictPolicy(jdbc);
        SchoolProgram schoolProg = loadSchoolProgram(jdbc, schoolId);
        long yearId = currentSchoolYearId(jdbc);
        LocalDate today = LocalDate.now(clock.withZone(districtZone));

        int breakfastPaid = findBaseMealPrice(jdbc, schoolId, "breakfast", true, DEFAULT_BREAKFAST_PAID_CENTS);
        int breakfastReduced = findBaseMealPrice(jdbc, schoolId, "breakfast", false, DEFAULT_BREAKFAST_REDUCED_CENTS);
        int lunchPaid = findBaseMealPrice(jdbc, schoolId, "lunch", true, DEFAULT_LUNCH_PAID_CENTS);
        int lunchReduced = findBaseMealPrice(jdbc, schoolId, "lunch", false, DEFAULT_LUNCH_REDUCED_CENTS);

        List<PosStudentCard> out = new ArrayList<>(studentIds.size());
        for (Long studentId : studentIds) {
            record BaseStudent(long id, String sisId, String firstName, String lastName, String grade,
                               long schoolId, String schoolName, Long accountId, long balanceCents,
                               String barcode, boolean alacarteBlocked, boolean secondMealBlocked,
                               Integer dailyLimit, String cashierNote) {}
            Optional<BaseStudent> opt = jdbc.sql("""
                            SELECT s.id, s.sis_id, s.first_name, s.last_name, s.grade_level,
                                   s.school_id, sc.name AS school_name,
                                   a.id AS account_id, COALESCE(a.balance_cents, 0) AS balance_cents,
                                   COALESCE(a.barcode_token, s.sis_id) AS barcode_token,
                                   COALESCE(a.alacarte_blocked, 0) AS alacarte_blocked,
                                   COALESCE(a.second_meal_blocked, 0) AS second_meal_blocked,
                                   a.daily_alacarte_limit_cents,
                                   a.parent_cashier_note
                            FROM dbo.students AS s
                            JOIN dbo.schools AS sc ON sc.id = s.school_id
                            LEFT JOIN dbo.cafeteria_accounts AS a
                                   ON a.student_id = s.id AND a.account_type = N'student'
                            WHERE s.id = ? AND s.school_id = ? AND s.status = N'active'
                            """)
                    .params(studentId, schoolId)
                    .query((rs, n) -> {
                        long aid = rs.getLong("account_id");
                        Long acctIdVal = rs.wasNull() ? null : aid;
                        int dl = rs.getInt("daily_alacarte_limit_cents");
                        Integer dailyLimitVal = rs.wasNull() ? null : dl;
                        return new BaseStudent(
                                rs.getLong("id"),
                                rs.getString("sis_id"),
                                rs.getString("first_name"),
                                rs.getString("last_name"),
                                rs.getString("grade_level"),
                                rs.getLong("school_id"),
                                rs.getString("school_name"),
                                acctIdVal,
                                rs.getLong("balance_cents"),
                                rs.getString("barcode_token"),
                                rs.getBoolean("alacarte_blocked"),
                                rs.getBoolean("second_meal_blocked"),
                                dailyLimitVal,
                                rs.getString("parent_cashier_note"));
                    })
                    .optional();
            if (opt.isEmpty()) {
                continue;
            }
            BaseStudent st = opt.get();
            if (!desk.allowsSchool(st.schoolId())) {
                continue;
            }
            String internalElig = loadInternalEligibility(jdbc, st.id(), yearId, today);
            String tierKey = CafeteriaPhase2Models.opaqueTierKey(internalElig, schoolProg.mealProgramMode());

            boolean servedBreakfast = hasClaimedReimbursableMeal(jdbc, st.id(), today, "breakfast");
            boolean servedLunch = hasClaimedReimbursableMeal(jdbc, st.id(), today, "lunch");

            MealPriceCalculation bfastCalc = nutritionPack.calculateMealPricing(
                    schoolProg.mealProgramMode(), policy.stateUniversalFreeMeals(),
                    internalElig, !servedBreakfast, breakfastPaid, breakfastReduced);
            MealPriceCalculation lunchCalc = nutritionPack.calculateMealPricing(
                    schoolProg.mealProgramMode(), policy.stateUniversalFreeMeals(),
                    internalElig, !servedLunch, lunchPaid, lunchReduced);

            List<PosAllergyFlag> flags = loadAllergyFlags(jdbc, st.id());
            boolean hardStop = flags.stream().anyMatch(PosAllergyFlag::hardStop);
            Set<String> allTags = new LinkedHashSet<>();
            for (PosAllergyFlag f : flags) {
                allTags.addAll(f.allergenTags());
            }

            String homeroom = loadHomeroomLabel(jdbc, st.id(), yearId);
            String displayName = st.firstName() + " " + st.lastName();
            String initials = initialsOf(st.firstName(), st.lastName());

            out.add(new PosStudentCard(
                    st.id(),
                    st.accountId() == null ? 0L : st.accountId(),
                    st.sisId(),
                    displayName,
                    initials,
                    st.grade(),
                    st.schoolId(),
                    st.schoolName(),
                    homeroom,
                    st.barcode(),
                    tierKey,
                    st.balanceCents(),
                    centsToDollars(st.balanceCents()),
                    centsToDollars(bfastCalc.studentPayableCents()),
                    centsToDollars(lunchCalc.studentPayableCents()),
                    servedBreakfast,
                    servedLunch,
                    st.alacarteBlocked(),
                    st.secondMealBlocked(),
                    st.dailyLimit(),
                    st.cashierNote(),
                    hardStop,
                    flags,
                    List.copyOf(allTags)));
        }
        return out;
    }

    private Optional<PosSaleReceipt> findExistingSaleReceipt(JdbcClient jdbc, String clientTxnUuid) {
        return jdbc.sql("""
                        SELECT s.id, s.client_txn_uuid, s.account_id, a.student_id, s.meal_period,
                               s.total_cents, a.balance_cents, s.sync_conflict,
                               s.allergy_alert_acknowledged, s.created_at,
                               (SELECT TOP (1) c.id FROM dbo.cafeteria_sync_conflicts AS c WHERE c.sale_id = s.id) AS conflict_id
                        FROM dbo.cafeteria_pos_sales AS s
                        JOIN dbo.cafeteria_accounts AS a ON a.id = s.account_id
                        WHERE s.client_txn_uuid = ?
                        """)
                .param(clientTxnUuid)
                .query((rs, n) -> {
                    long cid = rs.getLong("conflict_id");
                    Long conflictId = rs.wasNull() ? null : cid;
                    long bal = rs.getLong("balance_cents");
                    int total = rs.getInt("total_cents");
                    LocalDateTime created = rs.getObject("created_at", LocalDateTime.class);
                    return new PosSaleReceipt(
                            rs.getLong("id"),
                            rs.getString("client_txn_uuid"),
                            rs.getLong("account_id"),
                            rs.getLong("student_id"),
                            rs.getString("meal_period"),
                            total,
                            centsToDollars(total),
                            bal,
                            centsToDollars(bal),
                            true,
                            rs.getBoolean("sync_conflict"),
                            conflictId,
                            rs.getBoolean("allergy_alert_acknowledged"),
                            created == null ? clock.instant() : created.toInstant(ZoneOffset.UTC));
                })
                .optional();
    }

    private List<PosAllergyFlag> loadAllergyFlags(JdbcClient jdbc, long studentId) {
        List<PosAllergyFlag> flags = new ArrayList<>();
        boolean healthEnabled = jdbc.sql("SELECT enabled FROM dbo.district_modules WHERE module_key = N'health'")
                .query(Boolean.class)
                .optional()
                .orElse(false);
        if (healthEnabled) {
            flags.addAll(jdbc.sql("""
                            SELECT compact_chip_label, chip_label, COALESCE(allergen_tags_json, N'[]') AS allergen_tags_json
                            FROM dbo.health_alerts
                            WHERE student_id = ?
                              AND active = 1
                              AND applies_to_cafeteria = 1
                            ORDER BY id ASC
                            """)
                    .param(studentId)
                    .query((rs, n) -> {
                        String compact = rs.getString("compact_chip_label");
                        String label = (compact != null && !compact.isBlank()) ? compact : rs.getString("chip_label");
                        return new PosAllergyFlag(
                                "health_alert",
                                label,
                                true,
                                parseStringList(rs.getString("allergen_tags_json")));
                    })
                    .list());
        }
        flags.addAll(jdbc.sql("""
                        SELECT cashier_banner_text, hard_stop, COALESCE(allergen_tags_json, N'[]') AS allergen_tags_json
                        FROM dbo.cafeteria_dietary_notes
                        WHERE student_id = ?
                          AND active = 1
                        ORDER BY hard_stop DESC, id ASC
                        """)
                .param(studentId)
                .query((rs, n) -> new PosAllergyFlag(
                        "dietary_note",
                        rs.getString("cashier_banner_text"),
                        rs.getBoolean("hard_stop"),
                        parseStringList(rs.getString("allergen_tags_json"))))
                .list());
        return flags;
    }

    static long ensureStudentAccount(DataSource ds, long actorUserId, long studentId, long schoolId) {
        JdbcClient jdbc = JdbcClient.create(ds);
        Optional<Long> existing = jdbc.sql(
                        "SELECT id FROM dbo.cafeteria_accounts WHERE student_id = ? AND account_type = N'student'")
                .param(studentId)
                .query(Long.class)
                .optional();
        if (existing.isPresent()) {
            return existing.get();
        }
        String sisId = jdbc.sql("SELECT sis_id FROM dbo.students WHERE id = ?")
                .param(studentId)
                .query(String.class)
                .optional()
                .orElse(null);
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.cafeteria_accounts (
                            account_type, student_id, school_id, balance_cents, balance_dollars, barcode_token, status
                        ) VALUES (N'student', ?, ?, 0, 0.00, ?, N'active')
                        """, Statement.RETURN_GENERATED_KEYS)) {
                    ps.setLong(1, studentId);
                    ps.setLong(2, schoolId);
                    if (sisId != null && !sisId.isBlank()) {
                        ps.setString(3, sisId);
                    } else {
                        ps.setNull(3, Types.NVARCHAR);
                    }
                    ps.executeUpdate();
                    try (ResultSet keys = ps.getGeneratedKeys()) {
                        keys.next();
                        return keys.getLong(1);
                    }
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to initialize student meal account.", e);
        }
    }

    private DeskAccess requirePosAccess(DataSource ds, long actorUserId, long schoolId) {
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled()) {
            throw new SecurityException("Cafeteria module is disabled.");
        }
        if (!desk.posEnabled()) {
            throw new IllegalStateException("Serving-line POS is disabled in eligibility-only mode.");
        }
        if (!desk.canOperatePos()) {
            throw new SecurityException("Not authorized to operate the serving-line POS.");
        }
        if (schoolId > 0 && !desk.allowsSchool(schoolId)) {
            throw new SecurityException("School is outside your cafeteria POS reach.");
        }
        return desk;
    }

    private record DistrictPolicy(
            boolean stateUniversalFreeMeals,
            boolean allowReimbursableNegative,
            int blockAlacarteBelowCents) {}

    private static DistrictPolicy loadDistrictPolicy(JdbcClient jdbc) {
        return jdbc.sql("""
                        SELECT state_universal_free_meals, allow_reimbursable_negative, block_alacarte_below_cents
                        FROM dbo.cafeteria_district_settings WHERE id = 1
                        """)
                .query((rs, n) -> new DistrictPolicy(
                        rs.getBoolean("state_universal_free_meals"),
                        rs.getBoolean("allow_reimbursable_negative"),
                        rs.getInt("block_alacarte_below_cents")))
                .optional()
                .orElse(new DistrictPolicy(true, true, 0));
    }

    private record SchoolProgram(String mealProgramMode) {}

    private static SchoolProgram loadSchoolProgram(JdbcClient jdbc, long schoolId) {
        return jdbc.sql("SELECT meal_program_mode FROM dbo.cafeteria_school_settings WHERE school_id = ?")
                .param(schoolId)
                .query((rs, n) -> new SchoolProgram(rs.getString("meal_program_mode")))
                .optional()
                .orElse(new SchoolProgram(ChildNutritionCompliancePack.MODE_STANDARD_NSLP));
    }

    private static String loadInternalEligibility(
            JdbcClient jdbc, long studentId, long schoolYearId, LocalDate asOfDate) {
        if (schoolYearId <= 0) {
            return ChildNutritionCompliancePack.STATUS_PAID;
        }
        LocalDate refDate = asOfDate != null ? asOfDate : LocalDate.now();
        return jdbc.sql("""
                        SELECT eligibility_status, is_carryover, carryover_expires_on
                        FROM dbo.cafeteria_student_eligibility
                        WHERE student_id = ? AND school_year_id = ? AND active = 1
                        """)
                .params(studentId, schoolYearId)
                .query((rs, n) -> {
                    String status = rs.getString("eligibility_status");
                    boolean isCarryover = rs.getBoolean("is_carryover");
                    Date expiresSql = rs.getDate("carryover_expires_on");
                    if (isCarryover && expiresSql != null && expiresSql.toLocalDate().isBefore(refDate)) {
                        return ChildNutritionCompliancePack.STATUS_PAID;
                    }
                    return status != null ? status : ChildNutritionCompliancePack.STATUS_PAID;
                })
                .optional()
                .orElse(ChildNutritionCompliancePack.STATUS_PAID);
    }

    private static boolean hasClaimedReimbursableMeal(
            JdbcClient jdbc, long studentId, LocalDate serviceDate, String mealPeriod) {
        Integer count = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.cafeteria_pos_sales AS s
                        JOIN dbo.cafeteria_accounts AS a ON a.id = s.account_id
                        WHERE a.student_id = ?
                          AND s.service_date = ?
                          AND s.meal_period = ?
                          AND s.contains_reimbursable_meal = 1
                          AND s.status = N'completed'
                        """)
                .params(studentId, Date.valueOf(serviceDate), mealPeriod)
                .query(Integer.class)
                .optional()
                .orElse(0);
        return count != null && count > 0;
    }

    private static int findBaseMealPrice(
            JdbcClient jdbc, long schoolId, String period, boolean paid, int fallbackCents) {
        String col = paid ? "paid_price_cents" : "reduced_price_cents";
        return jdbc.sql("SELECT TOP (1) " + col + " " + """
                         FROM dbo.cafeteria_menu_items
                         WHERE active = 1
                           AND is_reimbursable = 1
                           AND meal_period = ?
                           AND (school_id = ? OR school_id IS NULL)
                         ORDER BY CASE WHEN school_id = ? THEN 0 ELSE 1 END, sort_order ASC, id ASC
                         """)
                .params(period, schoolId, schoolId)
                .query(Integer.class)
                .optional()
                .orElse(fallbackCents);
    }

    private static String loadHomeroomLabel(JdbcClient jdbc, long studentId, long yearId) {
        if (yearId <= 0) {
            return "";
        }
        return jdbc.sql("""
                        SELECT TOP (1) COALESCE(
                            NULLIF(LTRIM(RTRIM(sec.room COLLATE DATABASE_DEFAULT)), N''),
                            sec.section_number COLLATE DATABASE_DEFAULT)
                        FROM dbo.student_schedules AS ss
                        JOIN dbo.sections AS sec ON sec.id = ss.section_id
                        LEFT JOIN dbo.bell_periods AS bp ON bp.id = sec.bell_period_id
                        WHERE ss.student_id = ?
                          AND ss.status = N'active'
                          AND sec.school_year_id = ?
                          AND sec.active = 1
                        ORDER BY CASE WHEN COALESCE(bp.is_homeroom, 0) = 1 THEN 0 ELSE 1 END,
                                 COALESCE(bp.sort_order, 0), sec.id
                        """)
                .params(studentId, yearId)
                .query(String.class)
                .optional()
                .orElse("");
    }

    private static long currentSchoolYearId(JdbcClient jdbc) {
        return jdbc.sql("SELECT TOP (1) id FROM dbo.school_years ORDER BY is_current DESC, starts_on DESC")
                .query(Long.class)
                .optional()
                .orElse(0L);
    }

    private static String mapClaimingTier(String mealProgramMode, String internalEligibility) {
        if (ChildNutritionCompliancePack.MODE_CEP.equalsIgnoreCase(mealProgramMode)) {
            return "cep_free";
        }
        return switch (internalEligibility == null ? "paid" : internalEligibility.toLowerCase(Locale.ROOT)) {
            case "free" -> "free";
            case "reduced" -> "reduced";
            default -> "paid";
        };
    }

    private static String mapBucketToSnapshot(String bucket, String mealProgramMode, String internalEligibility) {
        if (bucket == null) {
            return mapClaimingTier(mealProgramMode, internalEligibility);
        }
        return switch (bucket.toLowerCase(Locale.ROOT)) {
            case "cep_reimbursable" -> "cep_free";
            case "federal_free" -> "free";
            case "federal_reduced" -> "reduced";
            case "federal_paid", "second_meal" -> "paid";
            default -> mapClaimingTier(mealProgramMode, internalEligibility);
        };
    }

    private static String normalizeMealPeriod(String mealPeriod) {
        if (mealPeriod == null || mealPeriod.isBlank()) {
            return "lunch";
        }
        String clean = mealPeriod.trim().toLowerCase(Locale.ROOT);
        return switch (clean) {
            case "breakfast", "lunch", "snack", "supper" -> clean;
            default -> throw new IllegalArgumentException("Unsupported meal period: " + mealPeriod);
        };
    }

    private static String normalizeTenderType(String tenderType) {
        if (tenderType == null || tenderType.isBlank()) {
            return "account";
        }
        String clean = tenderType.trim().toLowerCase(Locale.ROOT);
        return switch (clean) {
            case "account", "cash", "check", "mixed", "zero_dollar" -> clean;
            default -> throw new IllegalArgumentException("Unsupported tender type: " + tenderType);
        };
    }

    private static boolean isNumericPin(String value) {
        if (value.length() < 3 || value.length() > 10) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            if (!Character.isDigit(value.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static String initialsOf(String first, String last) {
        StringBuilder sb = new StringBuilder(2);
        if (first != null && !first.isBlank()) {
            sb.append(Character.toUpperCase(first.trim().charAt(0)));
        }
        if (last != null && !last.isBlank()) {
            sb.append(Character.toUpperCase(last.trim().charAt(0)));
        }
        return sb.isEmpty() ? "?" : sb.toString();
    }

    private static List<String> parseStringList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<String> parsed = JSON.readValue(json, STRING_LIST);
            return parsed == null ? List.of() : parsed.stream().filter(Objects::nonNull).toList();
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    static void appendPlaceholders(StringBuilder sql, int count) {
        for (int i = 0; i < count; i++) {
            if (i > 0) {
                sql.append(", ");
            }
            sql.append("?");
        }
    }
}
