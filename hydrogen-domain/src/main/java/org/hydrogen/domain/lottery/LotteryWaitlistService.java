package org.hydrogen.domain.lottery;

import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.lottery.LotteryModels.LotteryApplicationRow;
import org.hydrogen.domain.lottery.LotteryModels.LotteryCycleSummary;
import org.hydrogen.domain.lottery.LotteryModels.LotteryWaitlistOfferRow;
import org.hydrogen.domain.lottery.LotteryModels.OfferResponseResult;
import org.hydrogen.domain.lottery.LotteryModels.PreEnrollmentHandoffResult;
import org.hydrogen.domain.lottery.LotteryModels.WaitlistExpirySweepResult;
import org.hydrogen.domain.preenrollment.PreEnrollmentTaxonomy;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceUtils;

/**
 * Waitlist offer automation, expiry promotion, and Pre-Enrollment packet handoff service ({@code V095}).
 *
 * <p>All mutations serialize per lottery cycle via {@link AppLockService} ({@code lottery:cycle:{id}})
 * and append hash-chained audit entries to {@code dbo.lottery_draw_audit_log}. Accepting an offer
 * atomically creates a {@code V015}/{@code V081}-compatible {@code dbo.pre_enrollment_packets} intake
 * packet with seeded compliance checklist items and primary guardian record.
 */
public class LotteryWaitlistService {

    private static final String PACKET_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    private static final SecureRandom RANDOM = new SecureRandom();

    private final LotteryService lotteryService;
    private final AppLockService locks;
    private final Clock clock;

    public LotteryWaitlistService() {
        this(new LotteryService(), new AppLockService(), Clock.systemUTC());
    }

    public LotteryWaitlistService(LotteryService lotteryService, AppLockService locks, Clock clock) {
        this.lotteryService = Objects.requireNonNull(lotteryService, "lotteryService");
        this.locks = locks != null ? locks : new AppLockService();
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    /** Alias for {@link #issueNextOffers(DataSource, long, long)}. */
    public List<LotteryWaitlistOfferRow> issueOffers(DataSource ds, long actorUserId, long cycleId) {
        return issueNextOffers(ds, actorUserId, cycleId);
    }

    /**
     * Issues offers to the next highest-ranked {@code waitlisted} applicants up to the remaining
     * seat capacity ({@code seat_capacity - count(offered, accepted, enrolled)}).
     */
    public List<LotteryWaitlistOfferRow> issueNextOffers(DataSource ds, long actorUserId, long cycleId) {
        Objects.requireNonNull(ds, "ds");
        LotteryCycleSummary cycle = lotteryService.requireCycle(ds, cycleId);
        lotteryService.requireManageAccess(ds, actorUserId, cycle.schoolId());

        Instant now = nowUtc();
        List<Long> issuedOfferIds = locks.withTransactionLock(
                ds, LotteryService.cycleLockKey(cycleId), LotteryService.LOCK_SECONDS, lockedJdbc -> {
                    try {
                        return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                            CycleLockState state = lockCycleForOffers(conn, cycleId);
                            if (!LotteryModels.CYCLE_DRAWN.equals(state.status())) {
                                throw new IllegalStateException(
                                        "Waitlist offers can only be issued on a drawn cycle (current status: "
                                                + state.status() + ").");
                            }

                            int occupied = countActiveSeatsOccupied(conn, cycleId);
                            int available = Math.max(0, state.seatCapacity() - occupied);
                            if (available == 0) {
                                return List.<Long>of();
                            }

                            List<Long> createdIds = new ArrayList<>();
                            for (int i = 0; i < available; i++) {
                                PromotedOffer promoted = promoteOneWaitlisted(
                                        conn, cycleId, state.offerExpiryHours(), null, actorUserId, now, false);
                                if (promoted == null) {
                                    break;
                                }
                                createdIds.add(promoted.offerId());
                            }
                            return createdIds;
                        });
                    } catch (SQLException e) {
                        throw new IllegalStateException("Failed to issue waitlist offers for cycle " + cycleId, e);
                    }
                });

        JdbcClient jdbc = JdbcClient.create(ds);
        List<LotteryWaitlistOfferRow> result = new ArrayList<>(issuedOfferIds.size());
        for (Long offerId : issuedOfferIds) {
            LotteryService.loadOfferById(jdbc, offerId).ifPresent(result::add);
        }
        return List.copyOf(result);
    }

    /**
     * Records a guardian/registrar response to a pending offer:
     * <ul>
     *   <li>{@code accept == true}: marks offer and application {@code accepted}, appends
     *       {@code OFFER_ACCEPTED}, and atomically creates + links a {@code dbo.pre_enrollment_packets}
     *       row with seeded checklist items and primary guardian.</li>
     *   <li>{@code accept == false}: marks offer and application {@code declined}, appends
     *       {@code OFFER_DECLINED}, and atomically promotes the next highest-ranked waitlisted applicant
     *       (linked via {@code promoted_from_offer_id}).</li>
     * </ul>
     */
    public OfferResponseResult respondToOffer(
            DataSource ds, long actorUserId, long offerId, boolean accept) {
        Objects.requireNonNull(ds, "ds");
        if (offerId <= 0) {
            throw new IllegalArgumentException("offerId must be positive.");
        }
        LotteryWaitlistOfferRow existingOffer = LotteryService.loadOfferById(JdbcClient.create(ds), offerId)
                .orElseThrow(() -> new IllegalArgumentException("Lottery waitlist offer not found: " + offerId));
        LotteryCycleSummary cycle = lotteryService.requireCycle(ds, existingOffer.cycleId());
        lotteryService.requireManageAccess(ds, actorUserId, cycle.schoolId());

        Instant now = nowUtc();
        return locks.withTransactionLock(
                ds, LotteryService.cycleLockKey(cycle.id()), LotteryService.LOCK_SECONDS, lockedJdbc -> {
                    try {
                        return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                            CycleLockState state = lockCycleForOffers(conn, cycle.id());

                            long applicationId;
                            String responseStatus;
                            try (PreparedStatement sel = conn.prepareStatement("""
                                    SELECT application_id, response_status
                                    FROM dbo.lottery_waitlist_offers WITH (UPDLOCK, HOLDLOCK)
                                    WHERE id = ?
                                    """)) {
                                sel.setLong(1, offerId);
                                try (ResultSet rs = sel.executeQuery()) {
                                    if (!rs.next()) {
                                        throw new IllegalArgumentException("Lottery waitlist offer not found: " + offerId);
                                    }
                                    applicationId = rs.getLong("application_id");
                                    responseStatus = rs.getString("response_status");
                                }
                            }

                            if (!LotteryModels.OFFER_PENDING.equals(responseStatus)) {
                                throw new IllegalStateException(
                                        "Offer " + offerId + " is no longer pending (status: " + responseStatus + ").");
                            }

                            AppHandoffData appData = loadAppForHandoff(conn, applicationId);

                            if (accept) {
                                try (PreparedStatement updOffer = conn.prepareStatement("""
                                        UPDATE dbo.lottery_waitlist_offers
                                           SET response_status = N'accepted',
                                               responded_at = ?,
                                               actor_user_id = ?
                                         WHERE id = ?
                                        """)) {
                                    updOffer.setTimestamp(1, LotteryService.toTimestamp(now));
                                    updOffer.setLong(2, actorUserId);
                                    updOffer.setLong(3, offerId);
                                    updOffer.executeUpdate();
                                }

                                try (PreparedStatement updApp = conn.prepareStatement("""
                                        UPDATE dbo.lottery_applications
                                           SET status = N'accepted',
                                               updated_at = ?
                                         WHERE id = ?
                                        """)) {
                                    updApp.setTimestamp(1, LotteryService.toTimestamp(now));
                                    updApp.setLong(2, applicationId);
                                    updApp.executeUpdate();
                                }

                                Map<String, Object> acceptPayload = new LinkedHashMap<>();
                                acceptPayload.put("offerId", offerId);
                                acceptPayload.put("applicationId", applicationId);
                                acceptPayload.put("publicLookupCode", appData.publicLookupCode());
                                LotteryService.appendAuditEntry(
                                        conn, cycle.id(), LotteryModels.EVENT_OFFER_ACCEPTED,
                                        acceptPayload, actorUserId, now);

                                PreEnrollmentHandoffResult handoff = ensurePreEnrollmentPacket(
                                        conn, state, appData, actorUserId, now);

                                return new OfferResponseResult(
                                        offerId,
                                        applicationId,
                                        LotteryModels.OFFER_ACCEPTED,
                                        handoff.preEnrollmentPacketId(),
                                        null,
                                        null);
                            } else {
                                try (PreparedStatement updOffer = conn.prepareStatement("""
                                        UPDATE dbo.lottery_waitlist_offers
                                           SET response_status = N'declined',
                                               responded_at = ?,
                                               actor_user_id = ?
                                         WHERE id = ?
                                        """)) {
                                    updOffer.setTimestamp(1, LotteryService.toTimestamp(now));
                                    updOffer.setLong(2, actorUserId);
                                    updOffer.setLong(3, offerId);
                                    updOffer.executeUpdate();
                                }

                                try (PreparedStatement updApp = conn.prepareStatement("""
                                        UPDATE dbo.lottery_applications
                                           SET status = N'declined',
                                               updated_at = ?
                                         WHERE id = ?
                                        """)) {
                                    updApp.setTimestamp(1, LotteryService.toTimestamp(now));
                                    updApp.setLong(2, applicationId);
                                    updApp.executeUpdate();
                                }

                                Map<String, Object> declinePayload = new LinkedHashMap<>();
                                declinePayload.put("offerId", offerId);
                                declinePayload.put("applicationId", applicationId);
                                declinePayload.put("publicLookupCode", appData.publicLookupCode());
                                LotteryService.appendAuditEntry(
                                        conn, cycle.id(), LotteryModels.EVENT_OFFER_DECLINED,
                                        declinePayload, actorUserId, now);

                                PromotedOffer promoted = null;
                                if (LotteryModels.CYCLE_DRAWN.equals(state.status())
                                        && countActiveSeatsOccupied(conn, cycle.id()) < state.seatCapacity()) {
                                    promoted = promoteOneWaitlisted(
                                            conn, cycle.id(), state.offerExpiryHours(), offerId, actorUserId, now, true);
                                }

                                return new OfferResponseResult(
                                        offerId,
                                        applicationId,
                                        LotteryModels.OFFER_DECLINED,
                                        null,
                                        promoted != null ? promoted.offerId() : null,
                                        promoted != null ? promoted.applicationId() : null);
                            }
                        });
                    } catch (SQLException e) {
                        throw new IllegalStateException("Failed to record response for offer " + offerId, e);
                    }
                });
    }

    /** Sweeps all overdue pending offers across all cycles in {@code ds} using the configured clock. */
    public WaitlistExpirySweepResult expireAndPromoteWaitlist(DataSource ds) {
        return expireAndPromoteWaitlist(ds, Instant.now(clock));
    }

    /**
     * Expires all pending offers with {@code expires_at <= now}, updates the corresponding applications
     * to {@code expired}, atomically promotes the next highest-ranked waitlisted applicants up to
     * {@code seat_capacity}, and appends verifiable audit-chain entries.
     */
    public WaitlistExpirySweepResult expireAndPromoteWaitlist(DataSource ds, Instant now) {
        Objects.requireNonNull(ds, "ds");
        Instant effectiveNow = (now != null ? now : Instant.now(clock)).truncatedTo(ChronoUnit.MILLIS);

        List<Long> affectedCycleIds = JdbcClient.create(ds)
                .sql("""
                        SELECT DISTINCT cycle_id
                        FROM dbo.lottery_waitlist_offers
                        WHERE response_status COLLATE DATABASE_DEFAULT = N'pending'
                          AND expires_at <= ?
                        ORDER BY cycle_id ASC
                        """)
                .param(LotteryService.toTimestamp(effectiveNow))
                .query(Long.class)
                .list();

        List<Long> allExpiredIds = new ArrayList<>();
        List<Long> allPromotedIds = new ArrayList<>();

        for (Long cycleId : affectedCycleIds) {
            CycleSweepOutcome outcome = locks.withTransactionLock(
                    ds, LotteryService.cycleLockKey(cycleId), LotteryService.LOCK_SECONDS, lockedJdbc -> {
                        Connection conn = DataSourceUtils.getConnection(ds);
                        try {
                            return expireAndPromoteCycle(conn, cycleId, effectiveNow);
                        } catch (SQLException e) {
                            throw new IllegalStateException(
                                    "Failed to expire overdue lottery offers for cycle " + cycleId, e);
                        } finally {
                            DataSourceUtils.releaseConnection(conn, ds);
                        }
                    });
            allExpiredIds.addAll(outcome.expiredOfferIds());
            allPromotedIds.addAll(outcome.promotedOfferIds());
        }

        return new WaitlistExpirySweepResult(
                allExpiredIds.size(),
                allPromotedIds.size(),
                allExpiredIds,
                allPromotedIds);
    }

    /**
     * Idempotently hands off an {@code accepted} (or {@code enrolled}) lottery application into
     * {@code dbo.pre_enrollment_packets} with seeded compliance checklist items and primary guardian.
     */
    public PreEnrollmentHandoffResult handoffToPreEnrollment(
            DataSource ds, long actorUserId, long applicationId) {
        Objects.requireNonNull(ds, "ds");
        LotteryApplicationRow app = LotteryService.loadApplicationById(JdbcClient.create(ds), applicationId)
                .orElseThrow(() -> new IllegalArgumentException("Lottery application not found: " + applicationId));
        LotteryCycleSummary cycle = lotteryService.requireCycle(ds, app.cycleId());
        lotteryService.requireManageAccess(ds, actorUserId, cycle.schoolId());

        Instant now = nowUtc();
        return locks.withTransactionLock(
                ds, LotteryService.cycleLockKey(cycle.id()), LotteryService.LOCK_SECONDS, lockedJdbc -> {
                    try {
                        return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                            CycleLockState state = lockCycleForOffers(conn, cycle.id());
                            AppHandoffData appData = loadAppForHandoff(conn, applicationId);
                            if (!LotteryModels.APP_ACCEPTED.equals(appData.status())
                                    && !LotteryModels.APP_ENROLLED.equals(appData.status())) {
                                throw new IllegalStateException(
                                        "Only accepted lottery applications can be handed off to Pre-Enrollment (current status: "
                                                + appData.status() + ").");
                            }
                            return ensurePreEnrollmentPacket(conn, state, appData, actorUserId, now);
                        });
                    } catch (SQLException e) {
                        throw new IllegalStateException(
                                "Failed to hand off lottery application " + applicationId + " to Pre-Enrollment", e);
                    }
                });
    }

    // ---- Internal Transactional Mechanics --------------------------------------------------------------

    private record CycleLockState(
            long cycleId,
            long schoolId,
            long schoolYearId,
            String gradeLevel,
            int seatCapacity,
            int offerExpiryHours,
            String status) {}

    private record PromotedOffer(long offerId, long applicationId, String publicLookupCode, int offeredRank) {}

    private record CycleSweepOutcome(List<Long> expiredOfferIds, List<Long> promotedOfferIds) {}

    private record AppHandoffData(
            long id,
            String publicLookupCode,
            String firstName,
            String lastName,
            LocalDate birthDate,
            String guardianName,
            String guardianEmail,
            String guardianPhone,
            String status,
            Long existingPacketId) {}

    private CycleSweepOutcome expireAndPromoteCycle(
            Connection conn, long cycleId, Instant effectiveNow) throws SQLException {
        CycleLockState state = lockCycleForOffers(conn, cycleId);

        record OverdueOffer(long offerId, long applicationId, String publicLookupCode) {}
        List<OverdueOffer> overdue = new ArrayList<>();
        try (PreparedStatement sel = conn.prepareStatement("""
                SELECT o.id, o.application_id, a.public_lookup_code
                FROM dbo.lottery_waitlist_offers AS o WITH (UPDLOCK, HOLDLOCK)
                JOIN dbo.lottery_applications AS a ON a.id = o.application_id
                WHERE o.cycle_id = ?
                  AND o.response_status COLLATE DATABASE_DEFAULT = N'pending'
                  AND o.expires_at <= ?
                ORDER BY o.offer_sequence ASC, o.id ASC
                """)) {
            sel.setLong(1, cycleId);
            sel.setTimestamp(2, LotteryService.toTimestamp(effectiveNow));
            try (ResultSet rs = sel.executeQuery()) {
                while (rs.next()) {
                    overdue.add(new OverdueOffer(
                            rs.getLong("id"),
                            rs.getLong("application_id"),
                            rs.getString("public_lookup_code")));
                }
            }
        }

        List<Long> expiredOfferIds = new ArrayList<>();
        List<Long> promotedOfferIds = new ArrayList<>();

        for (OverdueOffer item : overdue) {
            try (PreparedStatement updOffer = conn.prepareStatement("""
                    UPDATE dbo.lottery_waitlist_offers
                       SET response_status = N'expired',
                           responded_at = ?
                     WHERE id = ?
                       AND response_status COLLATE DATABASE_DEFAULT = N'pending'
                    """)) {
                updOffer.setTimestamp(1, LotteryService.toTimestamp(effectiveNow));
                updOffer.setLong(2, item.offerId());
                if (updOffer.executeUpdate() != 1) {
                    continue;
                }
            }

            try (PreparedStatement updApp = conn.prepareStatement("""
                    UPDATE dbo.lottery_applications
                       SET status = N'expired',
                           updated_at = ?
                     WHERE id = ?
                       AND status COLLATE DATABASE_DEFAULT = N'offered'
                    """)) {
                updApp.setTimestamp(1, LotteryService.toTimestamp(effectiveNow));
                updApp.setLong(2, item.applicationId());
                updApp.executeUpdate();
            }

            expiredOfferIds.add(item.offerId());

            Map<String, Object> expPayload = new LinkedHashMap<>();
            expPayload.put("offerId", item.offerId());
            expPayload.put("applicationId", item.applicationId());
            expPayload.put("publicLookupCode", item.publicLookupCode());
            expPayload.put("expiredAt", effectiveNow.toString());
            LotteryService.appendAuditEntry(
                    conn, cycleId, LotteryModels.EVENT_OFFER_EXPIRED, expPayload, null, effectiveNow);

            if (LotteryModels.CYCLE_DRAWN.equals(state.status())
                    && countActiveSeatsOccupied(conn, cycleId) < state.seatCapacity()) {
                PromotedOffer promoted = promoteOneWaitlisted(
                        conn, cycleId, state.offerExpiryHours(), item.offerId(), null, effectiveNow, true);
                if (promoted != null) {
                    promotedOfferIds.add(promoted.offerId());
                }
            }
        }

        return new CycleSweepOutcome(expiredOfferIds, promotedOfferIds);
    }

    private PromotedOffer promoteOneWaitlisted(
            Connection conn,
            long cycleId,
            int offerExpiryHours,
            Long promotedFromOfferId,
            Long actorUserId,
            Instant now,
            boolean recordPromotionEvent) throws SQLException {
        long nextAppId;
        String nextCode;
        int nextRank;

        try (PreparedStatement selNext = conn.prepareStatement("""
                SELECT TOP (1) id, public_lookup_code, lottery_rank
                FROM dbo.lottery_applications WITH (UPDLOCK, HOLDLOCK)
                WHERE cycle_id = ?
                  AND status COLLATE DATABASE_DEFAULT = N'waitlisted'
                  AND lottery_rank IS NOT NULL
                ORDER BY lottery_rank ASC, id ASC
                """)) {
            selNext.setLong(1, cycleId);
            try (ResultSet rs = selNext.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                nextAppId = rs.getLong("id");
                nextCode = rs.getString("public_lookup_code");
                nextRank = rs.getInt("lottery_rank");
            }
        }

        int offerSeq = LotteryService.nextOfferSequence(conn, cycleId);
        Instant expiresAt = now.plus(offerExpiryHours, ChronoUnit.HOURS);

        try (PreparedStatement updApp = conn.prepareStatement("""
                UPDATE dbo.lottery_applications
                   SET status = N'offered',
                       updated_at = ?
                 WHERE id = ?
                """)) {
            updApp.setTimestamp(1, LotteryService.toTimestamp(now));
            updApp.setLong(2, nextAppId);
            updApp.executeUpdate();
        }

        long newOfferId = LotteryService.insertWaitlistOffer(
                conn, cycleId, nextAppId, offerSeq, nextRank, now, expiresAt, promotedFromOfferId, actorUserId);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("offerId", newOfferId);
        payload.put("applicationId", nextAppId);
        payload.put("publicLookupCode", nextCode);
        payload.put("offerSequence", offerSeq);
        payload.put("offeredRank", nextRank);
        if (promotedFromOfferId != null) {
            payload.put("promotedFromOfferId", promotedFromOfferId);
        }
        payload.put("expiresAt", expiresAt.toString());

        String eventType = recordPromotionEvent
                ? LotteryModels.EVENT_WAITLIST_PROMOTED
                : LotteryModels.EVENT_OFFER_ISSUED;
        LotteryService.appendAuditEntry(conn, cycleId, eventType, payload, actorUserId, now);

        return new PromotedOffer(newOfferId, nextAppId, nextCode, nextRank);
    }

    private PreEnrollmentHandoffResult ensurePreEnrollmentPacket(
            Connection conn,
            CycleLockState cycle,
            AppHandoffData app,
            long actorUserId,
            Instant now) throws SQLException {
        if (app.existingPacketId() != null) {
            String existingPacketNumber = loadPacketNumber(conn, app.existingPacketId());
            return new PreEnrollmentHandoffResult(
                    app.id(), app.existingPacketId(), existingPacketNumber, app.status());
        }

        LocalDate requestedEntryDate = resolveSchoolYearStart(conn, cycle.schoolYearId(), now);
        String packetNumber = allocateUniquePacketNumber(conn, requestedEntryDate.getYear());

        long packetId;
        try (PreparedStatement insPacket = conn.prepareStatement("""
                INSERT INTO dbo.pre_enrollment_packets (
                    packet_number, school_id, school_year_id, status,
                    student_first_name, student_last_name, birth_date, grade_level,
                    requested_entry_date, submitted_at, created_by_user_id,
                    submission_channel, applicant_email, preferred_language,
                    immediate_enrollment_pathway, unaccompanied_youth_self_enroll,
                    created_at, updated_at
                )
                VALUES (?, ?, ?, N'submitted', ?, ?, ?, ?, ?, ?, ?, N'staff', ?, N'en', 0, 0, ?, ?);
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                """)) {
            insPacket.setString(1, packetNumber);
            insPacket.setLong(2, cycle.schoolId());
            insPacket.setLong(3, cycle.schoolYearId());
            insPacket.setString(4, app.firstName());
            insPacket.setString(5, app.lastName());
            if (app.birthDate() != null) {
                insPacket.setDate(6, Date.valueOf(app.birthDate()));
            } else {
                insPacket.setNull(6, Types.DATE);
            }
            insPacket.setString(7, cycle.gradeLevel());
            insPacket.setDate(8, Date.valueOf(requestedEntryDate));
            insPacket.setTimestamp(9, LotteryService.toTimestamp(now));
            if (actorUserId > 0) {
                insPacket.setLong(10, actorUserId);
            } else {
                insPacket.setNull(10, Types.BIGINT);
            }
            LotteryService.setNullableString(insPacket, 11, app.guardianEmail());
            insPacket.setTimestamp(12, LotteryService.toTimestamp(now));
            insPacket.setTimestamp(13, LotteryService.toTimestamp(now));
            packetId = LotteryService.readInsertedId(insPacket);
        }

        // Seed all 6 compliance checklist items matching PreEnrollmentService.
        try (PreparedStatement insChk = conn.prepareStatement("""
                INSERT INTO dbo.pre_enrollment_checklist_items (packet_id, item_key, status)
                VALUES (?, ?, N'missing')
                """)) {
            for (var def : PreEnrollmentTaxonomy.CHECKLIST_DEFINITIONS) {
                insChk.setLong(1, packetId);
                insChk.setString(2, def.key());
                insChk.executeUpdate();
            }
        }

        // Seed primary guardian from lottery application guardian details.
        String[] nameParts = splitGuardianName(app.guardianName());
        try (PreparedStatement insGuardian = conn.prepareStatement("""
                INSERT INTO dbo.pre_enrollment_guardians (
                    packet_id, first_name, last_name, relationship,
                    email, phone_mobile, interpreter_needed,
                    educational_rights, lives_with, emergency_priority
                )
                VALUES (?, ?, ?, N'Parent/Guardian', ?, ?, 0, 1, 1, 1)
                """)) {
            insGuardian.setLong(1, packetId);
            insGuardian.setString(2, nameParts[0]);
            insGuardian.setString(3, nameParts[1]);
            LotteryService.setNullableString(insGuardian, 4, app.guardianEmail());
            LotteryService.setNullableString(insGuardian, 5, app.guardianPhone());
            insGuardian.executeUpdate();
        }

        try (PreparedStatement updApp = conn.prepareStatement("""
                UPDATE dbo.lottery_applications
                   SET pre_enrollment_packet_id = ?,
                       updated_at = ?
                 WHERE id = ?
                """)) {
            updApp.setLong(1, packetId);
            updApp.setTimestamp(2, LotteryService.toTimestamp(now));
            updApp.setLong(3, app.id());
            updApp.executeUpdate();
        }

        Map<String, Object> handoffPayload = new LinkedHashMap<>();
        handoffPayload.put("applicationId", app.id());
        handoffPayload.put("publicLookupCode", app.publicLookupCode());
        handoffPayload.put("preEnrollmentPacketId", packetId);
        handoffPayload.put("packetNumber", packetNumber);
        LotteryService.appendAuditEntry(
                conn, cycle.cycleId(), LotteryModels.EVENT_PRE_ENROLLMENT_HANDOFF, handoffPayload, actorUserId, now);

        return new PreEnrollmentHandoffResult(app.id(), packetId, packetNumber, LotteryModels.APP_ACCEPTED);
    }

    private static CycleLockState lockCycleForOffers(Connection conn, long cycleId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT school_id, school_year_id, grade_level, seat_capacity, offer_expiry_hours, status
                FROM dbo.lottery_cycles WITH (UPDLOCK, HOLDLOCK)
                WHERE id = ?
                """)) {
            ps.setLong(1, cycleId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalArgumentException("Lottery cycle not found: " + cycleId);
                }
                return new CycleLockState(
                        cycleId,
                        rs.getLong("school_id"),
                        rs.getLong("school_year_id"),
                        rs.getString("grade_level"),
                        rs.getInt("seat_capacity"),
                        rs.getInt("offer_expiry_hours"),
                        rs.getString("status"));
            }
        }
    }

    private static int countActiveSeatsOccupied(Connection conn, long cycleId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT COUNT(*)
                FROM dbo.lottery_applications WITH (UPDLOCK, HOLDLOCK)
                WHERE cycle_id = ?
                  AND status COLLATE DATABASE_DEFAULT IN (N'offered', N'accepted', N'enrolled')
                """)) {
            ps.setLong(1, cycleId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    private static AppHandoffData loadAppForHandoff(Connection conn, long applicationId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT
                    id, public_lookup_code, applicant_first_name, applicant_last_name,
                    applicant_birth_date, guardian_name, guardian_email, guardian_phone,
                    status, pre_enrollment_packet_id
                FROM dbo.lottery_applications WITH (UPDLOCK, HOLDLOCK)
                WHERE id = ?
                """)) {
            ps.setLong(1, applicationId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalArgumentException("Lottery application not found: " + applicationId);
                }
                Date dob = rs.getDate("applicant_birth_date");
                long pkt = rs.getLong("pre_enrollment_packet_id");
                Long packetId = rs.wasNull() ? null : pkt;
                return new AppHandoffData(
                        rs.getLong("id"),
                        rs.getString("public_lookup_code"),
                        rs.getString("applicant_first_name"),
                        rs.getString("applicant_last_name"),
                        dob != null ? dob.toLocalDate() : null,
                        rs.getString("guardian_name"),
                        rs.getString("guardian_email"),
                        rs.getString("guardian_phone"),
                        rs.getString("status"),
                        packetId);
            }
        }
    }

    private static LocalDate resolveSchoolYearStart(Connection conn, long schoolYearId, Instant now)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT starts_on FROM dbo.school_years WHERE id = ?")) {
            ps.setLong(1, schoolYearId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    Date d = rs.getDate(1);
                    if (d != null) {
                        return d.toLocalDate();
                    }
                }
            }
        }
        return now.atZone(ZoneOffset.UTC).toLocalDate();
    }

    private static String loadPacketNumber(Connection conn, long packetId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT packet_number FROM dbo.pre_enrollment_packets WHERE id = ?")) {
            ps.setLong(1, packetId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getString(1);
                }
            }
        }
        return "";
    }

    private static String allocateUniquePacketNumber(Connection conn, int year) throws SQLException {
        for (int attempt = 0; attempt < 16; attempt++) {
            StringBuilder sb = new StringBuilder(16);
            sb.append("LOT-").append(year).append('-');
            for (int i = 0; i < 6; i++) {
                sb.append(PACKET_ALPHABET.charAt(RANDOM.nextInt(PACKET_ALPHABET.length())));
            }
            String candidate = sb.toString();
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT COUNT(*)
                    FROM dbo.pre_enrollment_packets
                    WHERE packet_number COLLATE DATABASE_DEFAULT = ?
                    """)) {
                ps.setString(1, candidate);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next() && rs.getInt(1) == 0) {
                        return candidate;
                    }
                }
            }
        }
        throw new IllegalStateException("Unable to allocate unique Pre-Enrollment packet number.");
    }

    private static String[] splitGuardianName(String fullName) {
        String trimmed = fullName == null ? "" : fullName.trim();
        if (trimmed.isEmpty()) {
            return new String[] {"Parent", "Guardian"};
        }
        int lastSpace = trimmed.lastIndexOf(' ');
        if (lastSpace <= 0) {
            String first = trimmed.length() > 100 ? trimmed.substring(0, 100) : trimmed;
            return new String[] {first, "Guardian"};
        }
        String first = trimmed.substring(0, lastSpace).trim();
        String last = trimmed.substring(lastSpace + 1).trim();
        if (first.isEmpty()) {
            first = "Parent";
        }
        if (last.isEmpty()) {
            last = "Guardian";
        }
        if (first.length() > 100) {
            first = first.substring(0, 100);
        }
        if (last.length() > 100) {
            last = last.substring(0, 100);
        }
        return new String[] {first, last};
    }

    private Instant nowUtc() {
        return Instant.now(clock).truncatedTo(ChronoUnit.MILLIS);
    }
}
