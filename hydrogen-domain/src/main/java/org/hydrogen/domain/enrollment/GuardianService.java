package org.hydrogen.domain.enrollment;

import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.roles.StudentScopeService.ScopeFilter;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Guardians, their links to students, and emergency contacts: add, edit, end. A link is ended with a
 * reason, never deleted; a guardian is never deleted. An emergency contact (someone who is not a guardian
 * on file) can be removed, and what it held stays in the History.
 *
 * <p>Each call is one transaction, and every write runs in {@link org.hydrogen.db.audit.ActorContextConnection}
 * so the History names the person. {@code dbo.student_guardians} is audited by its set-based database trigger
 * ({@code V061}); {@code emergency_contacts} has no audit trigger yet, so its changes are written to
 * {@code record_changes} by {@link ManualAudit} in the same transaction.
 */
public final class GuardianService {

    private static final Set<String> PHONE_KINDS = Set.of("mobile", "home", "work");
    private static final Set<String> MANAGED_CUSTODY_FLAGS = Set.of(
            "no_contact",
            "do_not_release",
            "custody_restricted",
            "custody_order",
            "pickup_allowed");
    private static final Set<String> RESTRICTIVE_CUSTODY_FLAGS = Set.of(
            "no_contact",
            "do_not_release",
            "custody_restricted",
            "custody_order");
    private static final int SQL_INVALID_COLUMN_NAME = 207;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<Object>> LIST_TYPE = new TypeReference<>() {};

    // ---- reading --------------------------------------------------------------------------------------

    /** The student's guardians: current links first (emergency priority, then oldest), then ended ones. */
    public List<GuardianLink> links(DataSource ds, long studentId) {
        JdbcClient jdbc = JdbcClient.create(ds);
        try {
            return jdbc.sql("""
                    SELECT l.id, l.student_id, l.guardian_id, g.first_name, g.last_name, g.email, g.phone_mobile, g.phone_home,
                           g.phone_work, g.preferred_phone_kind, l.relationship, l.educational_rights, l.lives_with,
                           l.emergency_priority, l.ended_at, l.ended_reason,
                           l.flags_json, l.court_order_reference, l.court_order_expires_on
                    FROM dbo.student_guardians l
                    JOIN dbo.guardians g ON g.id = l.guardian_id
                    WHERE l.student_id = ?
                    ORDER BY CASE WHEN l.ended_at IS NULL THEN 0 ELSE 1 END,
                             CASE WHEN l.emergency_priority IS NULL THEN 1 ELSE 0 END, l.emergency_priority, l.id
                    """).param(studentId).query(GuardianService::link).list();
        } catch (DataAccessException ex) {
            if (isMissingColumn(ex)) {
                return jdbc.sql("""
                        SELECT l.id, l.student_id, l.guardian_id, g.first_name, g.last_name, g.email, g.phone_mobile, g.phone_home,
                               g.phone_work, g.preferred_phone_kind, l.relationship, l.educational_rights, l.lives_with,
                               l.emergency_priority, l.ended_at, l.ended_reason, l.flags_json
                        FROM dbo.student_guardians l
                        JOIN dbo.guardians g ON g.id = l.guardian_id
                        WHERE l.student_id = ?
                        ORDER BY CASE WHEN l.ended_at IS NULL THEN 0 ELSE 1 END,
                                 CASE WHEN l.emergency_priority IS NULL THEN 1 ELSE 0 END, l.emergency_priority, l.id
                        """).param(studentId).query(GuardianService::linkLegacy).list();
            }
            throw ex;
        }
    }

    public Optional<GuardianLink> findLink(DataSource ds, long linkId) {
        JdbcClient jdbc = JdbcClient.create(ds);
        try {
            return jdbc.sql("""
                    SELECT l.id, l.student_id, l.guardian_id, g.first_name, g.last_name, g.email, g.phone_mobile, g.phone_home,
                           g.phone_work, g.preferred_phone_kind, l.relationship, l.educational_rights, l.lives_with,
                           l.emergency_priority, l.ended_at, l.ended_reason,
                           l.flags_json, l.court_order_reference, l.court_order_expires_on
                    FROM dbo.student_guardians l JOIN dbo.guardians g ON g.id = l.guardian_id WHERE l.id = ?
                    """).param(linkId).query(GuardianService::link).optional();
        } catch (DataAccessException ex) {
            if (isMissingColumn(ex)) {
                return jdbc.sql("""
                        SELECT l.id, l.student_id, l.guardian_id, g.first_name, g.last_name, g.email, g.phone_mobile, g.phone_home,
                               g.phone_work, g.preferred_phone_kind, l.relationship, l.educational_rights, l.lives_with,
                               l.emergency_priority, l.ended_at, l.ended_reason, l.flags_json
                        FROM dbo.student_guardians l JOIN dbo.guardians g ON g.id = l.guardian_id WHERE l.id = ?
                        """).param(linkId).query(GuardianService::linkLegacy).optional();
            }
            throw ex;
        }
    }

    public Optional<Guardian> find(DataSource ds, long guardianId) {
        return JdbcClient.create(ds).sql("""
                SELECT id, first_name, last_name, email, phone_mobile, phone_home, phone_work, preferred_phone_kind,
                       preferred_language, interpreter_needed
                FROM dbo.guardians WHERE id = ?
                """).param(guardianId).query((row, n) -> new Guardian(row.getLong("id"), row.getString("first_name"),
                        row.getString("last_name"), row.getString("email"), row.getString("phone_mobile"),
                        row.getString("phone_home"), row.getString("phone_work"), row.getString("preferred_phone_kind"),
                        row.getString("preferred_language"), row.getBoolean("interpreter_needed"))).optional();
    }

    /** The students a guardian is currently linked to, for "Also linked to ..." on the guardian form. */
    public List<LinkedStudent> linkedStudents(DataSource ds, long guardianId) {
        return linkedStudents(ds, guardianId, ScopeFilter.UNRESTRICTED);
    }

    /** The in-scope students a guardian is currently linked to. */
    public List<LinkedStudent> linkedStudents(DataSource ds, long guardianId, ScopeFilter scope) {
        Objects.requireNonNull(scope, "scope");
        if (scope.isNone()) {
            return List.of();
        }
        List<Object> params = new ArrayList<>();
        params.add(guardianId);
        StringBuilder sql = new StringBuilder("""
                SELECT s.id, s.first_name, s.last_name FROM dbo.student_guardians l
                JOIN dbo.students s ON s.id = l.student_id
                WHERE l.guardian_id = ? AND l.ended_at IS NULL""");
        if (!scope.isUnrestricted()) {
            sql.append(" AND ").append(scope.sql());
            params.addAll(scope.params());
        }
        sql.append(" ORDER BY s.last_name, s.first_name, s.id");
        return JdbcClient.create(ds).sql(sql.toString()).params(params)
                .query((row, n) -> new LinkedStudent(row.getLong("id"), row.getString("first_name"), row.getString("last_name")))
                .list();
    }

    private static final int MAX_SEARCH_CHARS = 200;
    private static final int MAX_SEARCH_WORDS = 10;

    /**
     * Guardians already on file whose name, email or phone starts with every word typed (a phone matches
     * anywhere), for linking one to another student. At most 20, and none for a blank search.
     */
    public List<GuardianSummary> search(DataSource ds, String text) {
        return search(ds, text, ScopeFilter.UNRESTRICTED);
    }

    /**
     * Guardians visible under {@code scope} whose name, email or phone matches every word typed.
     */
    public List<GuardianSummary> search(DataSource ds, String text, ScopeFilter scope) {
        Objects.requireNonNull(scope, "scope");
        if (scope.isNone()) {
            return List.of();
        }
        String typed = Db.clean(text);
        if (typed == null) {
            return List.of();
        }
        if (typed.length() > MAX_SEARCH_CHARS) {
            typed = typed.substring(0, MAX_SEARCH_CHARS);
        }
        String[] words = typed.split("\\s+");
        int limit = Math.min(words.length, MAX_SEARCH_WORDS);
        List<String> clauses = new ArrayList<>();
        List<Object> params = new ArrayList<>();
        for (int i = 0; i < limit; i++) {
            String word = words[i];
            String prefix = Db.likeLiteral(word) + "%";
            clauses.add("(g.first_name LIKE ? ESCAPE '\\' OR g.last_name LIKE ? ESCAPE '\\' OR g.email LIKE ? ESCAPE '\\' "
                    + "OR g.phone_mobile LIKE ? ESCAPE '\\' OR g.phone_home LIKE ? ESCAPE '\\' OR g.phone_work LIKE ? ESCAPE '\\')");
            String anywhere = "%" + Db.likeLiteral(word) + "%";
            params.addAll(List.of(prefix, prefix, prefix, anywhere, anywhere, anywhere));
        }
        if (!scope.isUnrestricted()) {
            clauses.add("EXISTS (SELECT 1 FROM dbo.student_guardians sg JOIN dbo.students s ON s.id = sg.student_id "
                    + "WHERE sg.guardian_id = g.id AND " + scope.sql() + ")");
            params.addAll(scope.params());
        }
        return JdbcClient.create(ds)
                .sql("SELECT TOP (20) g.id, g.first_name, g.last_name, g.email, g.phone_mobile FROM dbo.guardians g WHERE "
                        + String.join(" AND ", clauses) + " ORDER BY g.last_name, g.first_name, g.id")
                .params(params)
                .query((row, n) -> new GuardianSummary(row.getLong("id"), row.getString("first_name"),
                        row.getString("last_name"), row.getString("email"), row.getString("phone_mobile")))
                .list();
    }

    // ---- guardians and links --------------------------------------------------------------------------

    /** Adds a new guardian and links them to the student. Returns the link's id. */
    public ServiceResult<Long> add(DataSource ds, long actor, long studentId, GuardianInput guardian, LinkInput link) {
        Objects.requireNonNull(guardian, "guardian");
        Objects.requireNonNull(link, "link");
        List<Problem> problems = new ArrayList<>(guardianProblems(guardian));
        problems.addAll(linkProblems(link));
        return write(ds, problems, jdbc -> {
            if (!exists(jdbc, "students", studentId)) {
                return ServiceResult.<Long>failed("studentId", "That student was not found.");
            }
            return Db.audited(ds, actor, () -> {
                long guardianId = Db.insertId(jdbc, """
                        INSERT INTO dbo.guardians (first_name, last_name, email, phone_mobile, phone_home, phone_work,
                            preferred_phone_kind, preferred_language, interpreter_needed, updated_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, SYSUTCDATETIME())
                        """, Db.text(Db.clean(guardian.firstName())), Db.clean(guardian.lastName()),
                        Db.text(Db.clean(guardian.email())), Db.text(Db.clean(guardian.phoneMobile())),
                        Db.text(Db.clean(guardian.phoneHome())), Db.text(Db.clean(guardian.phoneWork())),
                        phoneKind(guardian), Db.text(Db.clean(guardian.preferredLanguage())), guardian.interpreterNeeded());
                return ServiceResult.ok(insertLink(jdbc, actor, studentId, guardianId, link));
            });
        });
    }

    /** Links a guardian already on file to another student. Returns the link's id. */
    public ServiceResult<Long> linkExisting(DataSource ds, long actor, long studentId, long guardianId, LinkInput link) {
        Objects.requireNonNull(link, "link");
        return write(ds, new ArrayList<>(linkProblems(link)), jdbc -> {
            if (!exists(jdbc, "students", studentId)) {
                return ServiceResult.<Long>failed("studentId", "That student was not found.");
            }
            if (!exists(jdbc, "guardians", guardianId)) {
                return ServiceResult.<Long>failed("guardianId", "That guardian was not found.");
            }
            long active = jdbc.sql("SELECT COUNT(*) FROM dbo.student_guardians WHERE student_id = ? AND guardian_id = ? AND ended_at IS NULL")
                    .params(studentId, guardianId).query(Long.class).single();
            if (active > 0) {
                return ServiceResult.<Long>failed("guardianId", "That guardian is already linked to this student.");
            }
            return Db.audited(ds, actor, () -> ServiceResult.ok(insertLink(jdbc, actor, studentId, guardianId, link)));
        });
    }

    /** Saves the guardian's own details. The change shows in the History of every student they are linked to. */
    public ServiceResult<Void> update(DataSource ds, long actor, long guardianId, GuardianInput guardian) {
        Objects.requireNonNull(guardian, "guardian");
        return write(ds, new ArrayList<>(guardianProblems(guardian)), jdbc -> {
            if (!exists(jdbc, "guardians", guardianId)) {
                return ServiceResult.<Void>failed("guardianId", "That guardian was not found.");
            }
            Db.audited(ds, actor, () -> jdbc.sql("""
                    UPDATE dbo.guardians SET first_name = ?, last_name = ?, email = ?, phone_mobile = ?, phone_home = ?,
                        phone_work = ?, preferred_phone_kind = ?, preferred_language = ?, interpreter_needed = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """).params(Db.text(Db.clean(guardian.firstName())), Db.clean(guardian.lastName()),
                            Db.text(Db.clean(guardian.email())), Db.text(Db.clean(guardian.phoneMobile())),
                            Db.text(Db.clean(guardian.phoneHome())), Db.text(Db.clean(guardian.phoneWork())),
                            phoneKind(guardian), Db.text(Db.clean(guardian.preferredLanguage())),
                            guardian.interpreterNeeded(), guardianId).update());
            return ServiceResult.ok(null);
        });
    }

    /** Saves the guardian's details and the link's together: both are checked first, and both are saved or neither. */
    public ServiceResult<Void> updateGuardianAndLink(
            DataSource ds, long actor, long linkId, GuardianInput guardian, LinkInput link) {
        Objects.requireNonNull(guardian, "guardian");
        Objects.requireNonNull(link, "link");
        List<Problem> problems = new ArrayList<>(guardianProblems(guardian));
        problems.addAll(linkProblems(link));
        return write(ds, problems, jdbc -> {
            record LinkHead(long guardianId, boolean ended) {}
            Optional<LinkHead> headOpt = jdbc.sql(
                            "SELECT guardian_id, ended_at FROM dbo.student_guardians WHERE id = ?")
                    .param(linkId)
                    .query((rs, n) -> new LinkHead(rs.getLong("guardian_id"), rs.getTimestamp("ended_at") != null))
                    .optional();
            if (headOpt.isEmpty()) {
                return ServiceResult.<Void>failed("linkId", "That link was not found.");
            }
            if (headOpt.get().ended()) {
                return ServiceResult.<Void>failed("linkId", "This link has ended and can't be changed.");
            }
            long guardianId = headOpt.get().guardianId();
            Db.audited(ds, actor, () -> {
                jdbc.sql("""
                        UPDATE dbo.guardians SET first_name = ?, last_name = ?, email = ?, phone_mobile = ?, phone_home = ?,
                            phone_work = ?, preferred_phone_kind = ?, preferred_language = ?, interpreter_needed = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """).params(Db.text(Db.clean(guardian.firstName())), Db.clean(guardian.lastName()),
                                Db.text(Db.clean(guardian.email())), Db.text(Db.clean(guardian.phoneMobile())),
                                Db.text(Db.clean(guardian.phoneHome())), Db.text(Db.clean(guardian.phoneWork())),
                                phoneKind(guardian), Db.text(Db.clean(guardian.preferredLanguage())),
                                guardian.interpreterNeeded(), guardianId).update();
                jdbc.sql("UPDATE dbo.student_guardians SET relationship = ?, educational_rights = ?, lives_with = ?, "
                                + "emergency_priority = ?, updated_at = SYSUTCDATETIME() WHERE id = ?")
                        .params(Db.clean(link.relationship()), Db.bool(link.educationalRights()), link.livesWith(),
                                Db.integer(link.emergencyPriority()), linkId)
                        .update();
                return null;
            });
            return ServiceResult.ok(null);
        });
    }

    /** Changes a link's relationship, rights, lives-with and emergency priority. */
    public ServiceResult<Void> updateLink(DataSource ds, long actor, long linkId, LinkInput link) {
        Objects.requireNonNull(link, "link");
        return write(ds, new ArrayList<>(linkProblems(link)), jdbc -> {
            Optional<Boolean> endedOpt = jdbc.sql("SELECT ended_at FROM dbo.student_guardians WHERE id = ?")
                    .param(linkId)
                    .query((rs, n) -> rs.getTimestamp("ended_at") != null)
                    .optional();
            if (endedOpt.isEmpty()) {
                return ServiceResult.<Void>failed("linkId", "That link was not found.");
            }
            if (endedOpt.get()) {
                return ServiceResult.<Void>failed("linkId", "This link has ended and can't be changed.");
            }
            Db.audited(ds, actor, () -> {
                jdbc.sql("UPDATE dbo.student_guardians SET relationship = ?, educational_rights = ?, lives_with = ?, "
                                + "emergency_priority = ?, updated_at = SYSUTCDATETIME() WHERE id = ?")
                        .params(Db.clean(link.relationship()), Db.bool(link.educationalRights()), link.livesWith(),
                                Db.integer(link.emergencyPriority()), linkId)
                        .update();
                return null;
            });
            return ServiceResult.ok(null);
        });
    }

    /**
     * Updates a guardian's custody, no-contact, do-not-release, and pickup flags plus court-order metadata on
     * their active {@code dbo.student_guardians} link inside {@link org.hydrogen.db.audit.ActorContextConnection}.
     * Unrelated portal/notification flags already present in {@code flags_json} are preserved.
     */
    public ServiceResult<Void> updateCustodyFlags(
            DataSource ds,
            long actor,
            long studentId,
            long guardianId,
            Set<String> custodyFlags,
            String courtOrderReference,
            LocalDate courtOrderExpiresOn) {
        List<Problem> problems = new ArrayList<>();
        String cleanRef = Db.clean(courtOrderReference);
        tooLong(problems, "courtOrderReference", cleanRef, 160);

        Set<String> normalized = new LinkedHashSet<>();
        if (custodyFlags != null) {
            for (String raw : custodyFlags) {
                if (raw == null || raw.isBlank()) {
                    continue;
                }
                String key = raw.trim().toLowerCase(Locale.ROOT);
                if (!MANAGED_CUSTODY_FLAGS.contains(key)) {
                    problems.add(Problem.of("flags", "Unsupported custody flag: " + raw));
                } else {
                    normalized.add(key);
                }
            }
        }
        // Fail-safe: a guardian with any custody/no-contact/do-not-release block cannot simultaneously hold pickup_allowed.
        boolean hasRestriction = normalized.stream().anyMatch(RESTRICTIVE_CUSTODY_FLAGS::contains);
        if (hasRestriction) {
            normalized.remove("pickup_allowed");
        }

        return write(ds, problems, jdbc -> {
            record ExistingLink(long id, String flagsJson) {}
            Optional<ExistingLink> linkOpt = jdbc.sql("""
                            SELECT id, flags_json
                            FROM dbo.student_guardians
                            WHERE student_id = ?
                              AND guardian_id = ?
                              AND ended_at IS NULL
                            """)
                    .params(studentId, guardianId)
                    .query((rs, n) -> new ExistingLink(rs.getLong("id"), rs.getString("flags_json")))
                    .optional();
            if (linkOpt.isEmpty()) {
                return ServiceResult.<Void>failed("guardianId", "No active guardian link was found for this student.");
            }
            String mergedFlagsJson = mergeCustodyFlagsJson(linkOpt.get().flagsJson(), normalized);
            Db.audited(ds, actor, () -> {
                jdbc.sql("""
                        UPDATE dbo.student_guardians
                        SET flags_json = ?,
                            court_order_reference = ?,
                            court_order_expires_on = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)
                        .params(mergedFlagsJson, Db.text(cleanRef), Db.date(courtOrderExpiresOn), linkOpt.get().id())
                        .update();
                return null;
            });
            return ServiceResult.ok(null);
        });
    }

    /** Ends a link with a reason. The row stays, listed under past contacts. */
    public ServiceResult<Void> endLink(DataSource ds, long actor, long linkId, String reason) {
        String why = Db.clean(reason);
        List<Problem> problems = new ArrayList<>();
        if (why == null) {
            problems.add(Problem.of("reason", "Say why the link is ending."));
        } else if (why.length() > 200) {
            problems.add(Problem.of("reason", "The reason can be at most 200 characters."));
        }
        return write(ds, problems, jdbc -> {
            Optional<Boolean> endedOpt = jdbc.sql("SELECT ended_at FROM dbo.student_guardians WHERE id = ?")
                    .param(linkId)
                    .query((rs, n) -> rs.getTimestamp("ended_at") != null)
                    .optional();
            if (endedOpt.isEmpty()) {
                return ServiceResult.<Void>failed("linkId", "That link was not found.");
            }
            if (endedOpt.get()) {
                return ServiceResult.<Void>failed("linkId", "This link has already ended.");
            }
            Db.audited(ds, actor, () -> {
                jdbc.sql("UPDATE dbo.student_guardians SET ended_at = SYSUTCDATETIME(), ended_reason = ?, "
                                + "updated_at = SYSUTCDATETIME() WHERE id = ?")
                        .params(why, linkId)
                        .update();
                return null;
            });
            return ServiceResult.ok(null);
        });
    }

    // ---- emergency contacts ---------------------------------------------------------------------------

    public List<EmergencyContact> emergencyContacts(DataSource ds, long studentId) {
        return JdbcClient.create(ds).sql("""
                SELECT id, student_id, first_name, last_name, relationship, phone_primary, phone_alternate, priority,
                       can_pick_up, notes
                FROM dbo.emergency_contacts WHERE student_id = ? ORDER BY priority, id
                """).param(studentId).query(GuardianService::contact).list();
    }

    public Optional<EmergencyContact> findEmergencyContact(DataSource ds, long id) {
        return JdbcClient.create(ds).sql("""
                SELECT id, student_id, first_name, last_name, relationship, phone_primary, phone_alternate, priority,
                       can_pick_up, notes
                FROM dbo.emergency_contacts WHERE id = ?
                """).param(id).query(GuardianService::contact).optional();
    }

    public ServiceResult<Long> addEmergencyContact(DataSource ds, long actor, long studentId, EmergencyContactInput in) {
        Objects.requireNonNull(in, "in");
        return write(ds, new ArrayList<>(contactProblems(in)), jdbc -> {
            if (!exists(jdbc, "students", studentId)) {
                return ServiceResult.<Long>failed("studentId", "That student was not found.");
            }
            return Db.audited(ds, actor, () -> {
                long id = Db.insertId(jdbc, """
                        INSERT INTO dbo.emergency_contacts (student_id, first_name, last_name, relationship, phone_primary,
                            phone_alternate, priority, can_pick_up, notes, updated_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, SYSUTCDATETIME())
                        """, studentId, Db.clean(in.firstName()), Db.clean(in.lastName()), Db.text(Db.clean(in.relationship())),
                        Db.clean(in.phonePrimary()), Db.text(Db.clean(in.phoneAlternate())), priority(in), in.canPickUp(),
                        Db.text(Db.clean(in.notes())));
                ManualAudit.inserted(jdbc, "emergency_contacts", id, actor);
                return ServiceResult.ok(id);
            });
        });
    }

    public ServiceResult<Void> updateEmergencyContact(DataSource ds, long actor, long id, EmergencyContactInput in) {
        Objects.requireNonNull(in, "in");
        return write(ds, new ArrayList<>(contactProblems(in)), jdbc -> {
            Map<String, Object> before = ManualAudit.snapshot(jdbc, "emergency_contacts", id);
            if (before.isEmpty()) {
                return ServiceResult.<Void>failed("contactId", "That emergency contact was not found.");
            }
            Db.audited(ds, actor, () -> {
                jdbc.sql("""
                        UPDATE dbo.emergency_contacts SET first_name = ?, last_name = ?, relationship = ?, phone_primary = ?,
                            phone_alternate = ?, priority = ?, can_pick_up = ?, notes = ?, updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """).params(Db.clean(in.firstName()), Db.clean(in.lastName()), Db.text(Db.clean(in.relationship())),
                                Db.clean(in.phonePrimary()), Db.text(Db.clean(in.phoneAlternate())), priority(in),
                                in.canPickUp(), Db.text(Db.clean(in.notes())), id).update();
                ManualAudit.changed(jdbc, "emergency_contacts", id, before, actor);
                return null;
            });
            return ServiceResult.ok(null);
        });
    }

    public ServiceResult<Void> removeEmergencyContact(DataSource ds, long actor, long id) {
        return write(ds, new ArrayList<>(), jdbc -> {
            Map<String, Object> before = ManualAudit.snapshot(jdbc, "emergency_contacts", id);
            if (before.isEmpty()) {
                return ServiceResult.<Void>failed("contactId", "That emergency contact was not found.");
            }
            Db.audited(ds, actor, () -> {
                jdbc.sql("DELETE FROM dbo.emergency_contacts WHERE id = ?").param(id).update();
                ManualAudit.deleted(jdbc, "emergency_contacts", id, before, actor);
                return null;
            });
            return ServiceResult.ok(null);
        });
    }

    // ---- internals ------------------------------------------------------------------------------------

    /** Runs {@code work} in one transaction unless there are problems already; failures a person caused become problems. */
    private static <T> ServiceResult<T> write(
            DataSource ds, List<Problem> problems, java.util.function.Function<JdbcClient, ServiceResult<T>> work) {
        if (!problems.isEmpty()) {
            return ServiceResult.failed(problems);
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        try {
            return new TransactionTemplate(new DataSourceTransactionManager(ds)).execute(status -> work.apply(jdbc));
        } catch (RuntimeException e) {
            Problem problem = Db.asProblem(e);
            if (problem == null) {
                throw e;
            }
            return ServiceResult.failed(List.of(problem));
        }
    }

    private static long insertLink(JdbcClient jdbc, long actor, long studentId, long guardianId, LinkInput link) {
        return Db.insertId(jdbc, """
                INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, lives_with,
                    emergency_priority, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, SYSUTCDATETIME())
                """, studentId, guardianId, Db.clean(link.relationship()), Db.bool(link.educationalRights()),
                link.livesWith(), Db.integer(link.emergencyPriority()));
    }

    private static String mergeCustodyFlagsJson(String existingFlagsJson, Set<String> newCustodyFlags) {
        Set<String> kept = new LinkedHashSet<>();
        if (existingFlagsJson != null && existingFlagsJson.trim().startsWith("[")) {
            try {
                for (Object item : JSON.readValue(existingFlagsJson.trim(), LIST_TYPE)) {
                    if (item != null) {
                        String token = item.toString().trim();
                        String lower = token.toLowerCase(Locale.ROOT);
                        if (!MANAGED_CUSTODY_FLAGS.contains(lower)) {
                            kept.add(token);
                        }
                    }
                }
            } catch (RuntimeException ignored) {
                // Replace malformed flags with a canonical array below.
            }
        }
        kept.addAll(newCustodyFlags);
        return JSON.writeValueAsString(new ArrayList<>(kept));
    }

    private static boolean isMissingColumn(Throwable t) {
        Throwable cur = t;
        while (cur != null) {
            if (cur instanceof SQLException sqlEx && sqlEx.getErrorCode() == SQL_INVALID_COLUMN_NAME) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    private static List<Problem> guardianProblems(GuardianInput g) {
        List<Problem> problems = new ArrayList<>();
        if (Db.clean(g.lastName()) == null) {
            problems.add(Problem.of("lastName", "Enter the guardian's last name."));
        }
        tooLong(problems, "firstName", g.firstName(), 100);
        tooLong(problems, "lastName", g.lastName(), 100);
        tooLong(problems, "email", g.email(), 320);
        tooLong(problems, "phoneMobile", g.phoneMobile(), 30);
        tooLong(problems, "phoneHome", g.phoneHome(), 30);
        tooLong(problems, "phoneWork", g.phoneWork(), 30);
        tooLong(problems, "preferredLanguage", g.preferredLanguage(), 50);
        if (g.preferredPhoneKind() != null && !g.preferredPhoneKind().isBlank() && !PHONE_KINDS.contains(g.preferredPhoneKind())) {
            problems.add(Problem.of("preferredPhoneKind", "Choose mobile, home or work."));
        }
        return problems;
    }

    private static List<Problem> linkProblems(LinkInput link) {
        List<Problem> problems = new ArrayList<>();
        if (Db.clean(link.relationship()) == null) {
            problems.add(Problem.of("relationship", "Enter how the guardian is related to the student."));
        }
        tooLong(problems, "relationship", link.relationship(), 50);
        if (link.emergencyPriority() != null && (link.emergencyPriority() < 1 || link.emergencyPriority() > 20)) {
            problems.add(Problem.of("emergencyPriority", "The emergency priority is 1 to 20, or blank."));
        }
        return problems;
    }

    private static List<Problem> contactProblems(EmergencyContactInput in) {
        List<Problem> problems = new ArrayList<>();
        if (Db.clean(in.firstName()) == null) {
            problems.add(Problem.of("firstName", "Enter the contact's first name."));
        }
        if (Db.clean(in.lastName()) == null) {
            problems.add(Problem.of("lastName", "Enter the contact's last name."));
        }
        if (Db.clean(in.phonePrimary()) == null) {
            problems.add(Problem.of("phonePrimary", "Enter a phone number."));
        }
        if (in.priority() != null && (in.priority() < 1 || in.priority() > 20)) {
            problems.add(Problem.of("priority", "The priority is 1 to 20."));
        }
        tooLong(problems, "firstName", in.firstName(), 100);
        tooLong(problems, "lastName", in.lastName(), 100);
        tooLong(problems, "relationship", in.relationship(), 50);
        tooLong(problems, "phonePrimary", in.phonePrimary(), 30);
        tooLong(problems, "phoneAlternate", in.phoneAlternate(), 30);
        tooLong(problems, "notes", in.notes(), 1000);
        return problems;
    }

    private static void tooLong(List<Problem> problems, String field, String value, int max) {
        if (value != null && value.trim().length() > max) {
            problems.add(Problem.of(field, "That is longer than " + max + " characters."));
        }
    }

    private static int priority(EmergencyContactInput in) {
        return in.priority() == null ? 1 : in.priority();
    }

    private static String phoneKind(GuardianInput g) {
        return g.preferredPhoneKind() == null || g.preferredPhoneKind().isBlank() ? "mobile" : g.preferredPhoneKind();
    }

    private static boolean exists(JdbcClient jdbc, String table, long id) {
        return jdbc.sql("SELECT COUNT(*) FROM dbo." + table + " WHERE id = ?").param(id).query(Long.class).single() > 0;
    }

    private static GuardianLink link(java.sql.ResultSet row, int n) throws java.sql.SQLException {
        boolean rightsKnown = row.getObject("educational_rights") != null;
        boolean rights = row.getBoolean("educational_rights");
        Integer priority = row.getObject("emergency_priority", Integer.class);
        java.sql.Timestamp ended = row.getTimestamp("ended_at");
        java.sql.Date expires = row.getDate("court_order_expires_on");
        return new GuardianLink(
                row.getLong("id"),
                row.getLong("student_id"),
                row.getLong("guardian_id"),
                row.getString("first_name"),
                row.getString("last_name"),
                row.getString("email"),
                row.getString("phone_mobile"),
                row.getString("phone_home"),
                row.getString("phone_work"),
                row.getString("preferred_phone_kind"),
                row.getString("relationship"),
                rightsKnown ? rights : null,
                row.getBoolean("lives_with"),
                priority,
                ended == null ? null : ended.toLocalDateTime(),
                row.getString("ended_reason"),
                row.getString("flags_json"),
                row.getString("court_order_reference"),
                expires == null ? null : expires.toLocalDate());
    }

    private static GuardianLink linkLegacy(java.sql.ResultSet row, int n) throws java.sql.SQLException {
        boolean rightsKnown = row.getObject("educational_rights") != null;
        boolean rights = row.getBoolean("educational_rights");
        Integer priority = row.getObject("emergency_priority", Integer.class);
        java.sql.Timestamp ended = row.getTimestamp("ended_at");
        return new GuardianLink(
                row.getLong("id"),
                row.getLong("student_id"),
                row.getLong("guardian_id"),
                row.getString("first_name"),
                row.getString("last_name"),
                row.getString("email"),
                row.getString("phone_mobile"),
                row.getString("phone_home"),
                row.getString("phone_work"),
                row.getString("preferred_phone_kind"),
                row.getString("relationship"),
                rightsKnown ? rights : null,
                row.getBoolean("lives_with"),
                priority,
                ended == null ? null : ended.toLocalDateTime(),
                row.getString("ended_reason"),
                row.getString("flags_json"),
                null,
                null);
    }

    private static EmergencyContact contact(java.sql.ResultSet row, int n) throws java.sql.SQLException {
        return new EmergencyContact(
                row.getLong("id"),
                row.getLong("student_id"),
                row.getString("first_name"),
                row.getString("last_name"),
                row.getString("relationship"),
                row.getString("phone_primary"),
                row.getString("phone_alternate"),
                row.getInt("priority"),
                row.getBoolean("can_pick_up"),
                row.getString("notes"));
    }
}
