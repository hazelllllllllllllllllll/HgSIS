package org.hydrogen.domain.comms;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.comms.CommsModels.ReachabilityIssueRow;
import org.hydrogen.domain.comms.CommsModels.ReachabilitySummary;
import org.hydrogen.domain.outreach.OutreachAccessDeniedException;
import org.hydrogen.domain.outreach.OutreachAccessService;
import org.hydrogen.domain.outreach.OutreachAccessService.SchoolScope;
import org.hydrogen.domain.outreach.OutreachDestinationNormalizer;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Contact Hygiene &amp; Reachability Radar ({@code /comms/reachability}): calculates exact school
 * and district family reachability across Email and SMS, excludes custody/{@code no_contact} links,
 * cross-checks TCPA {@code dbo.sms_opt_outs} and recent bounced/failed {@code dbo.comms_delivery_events},
 * and lists actionable students with zero reachable contacts so front desks fix gaps before emergencies.
 */
public class CommsReachabilityService {

    private final OutreachAccessService accessService;

    public CommsReachabilityService(OutreachAccessService accessService) {
        this.accessService = Objects.requireNonNull(accessService, "accessService");
    }

    public ReachabilitySummary loadReachabilitySummary(DataSource ds, long actorUserId, Long schoolIdFilter) {
        Objects.requireNonNull(ds, "ds");
        SchoolScope scope = resolveScope(ds, actorUserId);
        if (schoolIdFilter != null && !scope.districtWide() && !scope.allowsSchool(schoolIdFilter)) {
            throw new OutreachAccessDeniedException("Not authorized to inspect reachability for this school.");
        }

        JdbcClient jdbc = JdbcClient.create(ds);

        Set<String> optedOutPhones = Set.copyOf(jdbc.sql("""
                        SELECT phone_e164
                        FROM dbo.sms_opt_outs
                        WHERE opted_out = 1
                        """)
                .query(String.class)
                .list());

        Set<String> bouncedHashes = new LinkedHashSet<>(jdbc.sql("""
                        SELECT DISTINCT LOWER(recipient_hash_sha256)
                        FROM dbo.comms_delivery_events
                        WHERE status IN (N'bounced', N'failed')
                          AND created_at >= DATEADD(DAY, -30, SYSUTCDATETIME())
                        """)
                .query(String.class)
                .list());

        record StudentRow(long id, long schoolId, String schoolName, String firstName, String lastName, String grade) {}
        List<StudentRow> students = jdbc.sql("""
                        SELECT s.id, s.school_id, sc.name AS school_name, s.first_name, s.last_name, s.grade_level
                        FROM dbo.students s
                        JOIN dbo.schools sc ON sc.id = s.school_id
                        WHERE s.status = N'active'
                        ORDER BY sc.name ASC, s.last_name ASC, s.first_name ASC
                        """)
                .query((rs, n) -> new StudentRow(
                        rs.getLong("id"),
                        rs.getLong("school_id"),
                        rs.getString("school_name"),
                        rs.getString("first_name"),
                        rs.getString("last_name"),
                        rs.getString("grade_level")))
                .list()
                .stream()
                .filter(s -> scope.districtWide() || scope.allowsSchool(s.schoolId()))
                .filter(s -> schoolIdFilter == null || Objects.equals(s.schoolId(), schoolIdFilter))
                .toList();

        record GuardianContact(
                long studentId, String email, String phoneMobile, String phoneHome,
                String flagsJson, Boolean educationalRights) {}
        Map<Long, List<GuardianContact>> contactsByStudent = new LinkedHashMap<>();
        jdbc.sql("""
                        SELECT sg.student_id, g.email, g.phone_mobile, g.phone_home, sg.flags_json, sg.educational_rights
                        FROM dbo.student_guardians sg
                        JOIN dbo.guardians g ON g.id = sg.guardian_id
                        WHERE sg.ended_at IS NULL
                        """)
                .query((rs, n) -> {
                    contactsByStudent.computeIfAbsent(rs.getLong("student_id"), k -> new ArrayList<>())
                            .add(new GuardianContact(
                                    rs.getLong("student_id"),
                                    rs.getString("email"),
                                    rs.getString("phone_mobile"),
                                    rs.getString("phone_home"),
                                    rs.getString("flags_json"),
                                    rs.getObject("educational_rights", Boolean.class)));
                    return null;
                })
                .list();

        int reachable = 0;
        int smsReachable = 0;
        int emailReachable = 0;
        int unreachable = 0;
        List<ReachabilityIssueRow> issues = new ArrayList<>();

        for (StudentRow s : students) {
            List<GuardianContact> links = contactsByStudent.getOrDefault(s.id(), List.of());
            boolean hasEmail = false;
            boolean hasSms = false;
            boolean hasBouncedEmail = false;
            boolean hasOptedOutSms = false;
            int eligibleLinks = 0;

            for (GuardianContact c : links) {
                if (Boolean.FALSE.equals(c.educationalRights()) || isNoContactFlagged(c.flagsJson())) {
                    continue;
                }
                eligibleLinks++;
                if (c.email() != null && !c.email().isBlank()) {
                    String normEmail = c.email().trim().toLowerCase(Locale.ROOT);
                    if (bouncedHashes.contains(sha256Hex(normEmail))) {
                        hasBouncedEmail = true;
                    } else {
                        hasEmail = true;
                    }
                }
                String phone = (c.phoneMobile() != null && !c.phoneMobile().isBlank())
                        ? c.phoneMobile()
                        : c.phoneHome();
                if (phone != null && !phone.isBlank()) {
                    String e164 = OutreachDestinationNormalizer.normalizePhone(phone).orElse(null);
                    if (e164 != null) {
                        if (optedOutPhones.contains(e164)) {
                            hasOptedOutSms = true;
                        } else if (!bouncedHashes.contains(sha256Hex(e164))) {
                            hasSms = true;
                        }
                    }
                }
            }

            if (hasEmail) {
                emailReachable++;
            }
            if (hasSms) {
                smsReachable++;
            }
            if (hasEmail || hasSms) {
                reachable++;
                if (hasBouncedEmail && issues.size() < 120) {
                    issues.add(new ReachabilityIssueRow(
                            s.id(), s.firstName() + " " + s.lastName(), s.grade(), s.schoolName(),
                            "bounced_email", "Bounced email",
                            "Recent delivery bounce detected; verify guardian email address."));
                } else if (hasOptedOutSms && !hasSms && issues.size() < 120) {
                    issues.add(new ReachabilityIssueRow(
                            s.id(), s.firstName() + " " + s.lastName(), s.grade(), s.schoolName(),
                            "sms_opt_out", "SMS opted out",
                            "Guardian texted STOP; reachable by email/portal only."));
                }
            } else {
                unreachable++;
                if (issues.size() < 120) {
                    String code = eligibleLinks == 0 ? "no_guardian" : "missing_contact";
                    String label = eligibleLinks == 0 ? "No reachable guardian" : "Missing email & SMS";
                    String detail = eligibleLinks == 0
                            ? "No active non-restricted guardian link on file."
                            : "Guardian link exists but has no active email or SMS number.";
                    issues.add(new ReachabilityIssueRow(
                            s.id(), s.firstName() + " " + s.lastName(), s.grade(), s.schoolName(),
                            code, label, detail));
                }
            }
        }

        return new ReachabilitySummary(
                schoolIdFilter,
                students.size(),
                reachable,
                smsReachable,
                emailReachable,
                unreachable,
                bouncedHashes.size(),
                optedOutPhones.size(),
                List.copyOf(issues));
    }

    private SchoolScope resolveScope(DataSource ds, long actorUserId) {
        try {
            return accessService.requireUseScope(ds, actorUserId);
        } catch (OutreachAccessDeniedException ignored) {
            List<Long> schools = JdbcClient.create(ds).sql("""
                            SELECT DISTINCT ura.school_id
                            FROM dbo.user_role_assignments ura
                            JOIN dbo.role_permissions rp ON rp.role_id = ura.role_id
                            WHERE ura.user_id = ?
                              AND ura.active = 1
                              AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                              AND rp.permission_key IN (N'comms.hub_manage', N'comms.post')
                            """)
                    .param(actorUserId)
                    .query((rs, n) -> {
                        long v = rs.getLong("school_id");
                        return rs.wasNull() ? null : v;
                    })
                    .list();
            if (schools.isEmpty()) {
                throw new OutreachAccessDeniedException("Missing permission to view Reachability Radar.");
            }
            if (schools.stream().anyMatch(Objects::isNull)) {
                return new SchoolScope(true, Set.of());
            }
            return new SchoolScope(false, Set.copyOf(schools));
        }
    }

    private static boolean isNoContactFlagged(String flagsJson) {
        if (flagsJson == null || flagsJson.isBlank()) {
            return false;
        }
        String lower = flagsJson.trim().toLowerCase(Locale.ROOT);
        if (!lower.startsWith("[") || !lower.endsWith("]")) {
            return true;
        }
        return lower.contains("no_contact")
                || lower.contains("custody_restricted")
                || lower.contains("restraining_order");
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(64);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
