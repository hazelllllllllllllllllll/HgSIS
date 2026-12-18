package org.hydrogen.domain.actioncenter;

import static org.hydrogen.domain.actioncenter.StudentActionCenterModels.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Deterministic plain-English planner for the Hydrogen SIS Student Action Center ({@code V079}).
 *
 * <p>Splits compound staff instructions cleanly without sending any student PII to external services,
 * translating recognized clauses into typed {@link PlannedStep} entries and surfacing any unrecognized
 * fragments or lookup warnings before execution.
 */
@Component
public class PlainEnglishSisActionPlanner {

    private static final int MAX_GROUP_NAME_LEN = 120;
    private static final int MAX_NOTE_LEN = 900;
    private static final int MAX_NOTICE_BODY_LEN = 2000;
    private static final int MAX_SUBJECT_LEN = 180;

    private static final String ACTION_STARTERS =
            "(?:add|put|create|remove|drop|assign|set|change|flag|log|record|send|email|e-mail|notify|message|print|generate|issue|counselor\\s+check[\\s-]*in)\\b";

    private static final Pattern FREE_TEXT_CLAUSE_PATTERN = Pattern.compile(
            "(?i)\\b(?:send\\s+(?:a\\s+)?(?:family|parent|guardian)\\s+(?:notice|email|message)"
                    + "|(?:email|e-mail|message)\\s+(?:the\\s+)?(?:guardians?|parents?|famil(?:y|ies))"
                    + "|notify\\s+(?:the\\s+)?(?:guardians?|parents?|famil(?:y|ies))"
                    + "|(?:log|add|record)\\s+(?:a\\s+)?(?:support|counselor|counseling|check[\\s-]*in)\\s+(?:note|log|conference)"
                    + "|flag(?:\\s+(?:them|students|these\\s+students|selected\\s+students))?\\s+for\\s+(?:a\\s+)?counselor\\s+check[\\s-]*in)");

    private static final Pattern SPLIT_BEFORE_ACTION = Pattern.compile(
            "(?i)(?:,\\s*(?:and\\s+then\\s+|and\\s+|then\\s+)?|\\s+(?:and\\s+then|and|then)\\s+)(?=" + ACTION_STARTERS + ")");

    private static final Pattern SPLIT_GENERAL = Pattern.compile(
            "(?i)(?:,\\s*(?:and\\s+then\\s+|and\\s+|then\\s+)?|\\s+and\\s+then\\s+|\\s+then\\s+|\\s+and\\s+(?=" + ACTION_STARTERS + "))");

    // 1. Add to group / create group
    private static final Pattern ADD_TO_GROUP_PATTERN = Pattern.compile(
            "(?i)^(?:please\\s+)?(?:(?:add|put)(?:\\s+(?:them|students|these\\s+students|selected\\s+students))?\\s+(?:to|in|into)\\s+(?:the\\s+)?(?:saved\\s+|student\\s+)?group\\s+(.+)"
                    + "|(?:add|put)(?:\\s+(?:them|students|these\\s+students|selected\\s+students))?\\s+(?:to|in|into)\\s+(?:the\\s+)?(.+?)\\s+group"
                    + "|create\\s+(?:a\\s+|new\\s+)?(?:saved\\s+|student\\s+)?group\\s+(.+?))$");

    // 2. Remove from group
    private static final Pattern REMOVE_FROM_GROUP_PATTERN = Pattern.compile(
            "(?i)^(?:please\\s+)?(?:(?:remove|drop)(?:\\s+(?:them|students|these\\s+students|selected\\s+students))?\\s+from\\s+(?:the\\s+)?(?:saved\\s+|student\\s+)?group\\s+(.+)"
                    + "|(?:remove|drop)(?:\\s+(?:them|students|these\\s+students|selected\\s+students))?\\s+from\\s+(?:the\\s+)?(.+?)\\s+group)$");

    // 3. Assign counselor / advisor
    private static final Pattern ASSIGN_COUNSELOR_PATTERN = Pattern.compile(
            "(?i)^(?:please\\s+)?(?:(?:assign|set|change)(?:\\s+(?:their|primary|student))?\\s+(?:counselor|advisor)(?:\\s+(?:to|as))?\\s+(.+)"
                    + "|assign\\s+(.+?)\\s+as\\s+(?:their\\s+|primary\\s+)?(?:counselor|advisor))$");

    // 4. Log counselor check-in / support note
    private static final Pattern FLAG_CHECKIN_PATTERN = Pattern.compile(
            "(?i)^(?:please\\s+)?(?:flag(?:\\s+(?:them|students|these\\s+students|selected\\s+students))?\\s+for\\s+(?:a\\s+)?counselor\\s+check[\\s-]*in"
                    + "|counselor\\s+check[\\s-]*in)(?:\\s*(?::|-|\\u2014|about|regarding|for|saying|note)\\s*(.*))?$");

    private static final Pattern LOG_NOTE_PATTERN = Pattern.compile(
            "(?i)^(?:please\\s+)?(?:log|add|record)\\s+(?:a\\s+)?(?:support|counselor|counseling|check[\\s-]*in)\\s+(?:note|log|conference)(?:\\s*(?::|-|\\u2014|about|regarding|saying)\\s*(.*))?$");

    // 5. Queue family notice
    private static final Pattern FAMILY_NOTICE_PATTERN = Pattern.compile(
            "(?i)^(?:please\\s+)?(?:send\\s+(?:a\\s+)?(?:family|parent|guardian)\\s+(?:notice|email|message)"
                    + "|(?:email|e-mail|message)\\s+(?:the\\s+)?(?:guardians?|parents?|famil(?:y|ies))"
                    + "|notify\\s+(?:the\\s+)?(?:guardians?|parents?|famil(?:y|ies)))(?:\\s*(?::|-|\\u2014|about|that|saying|regarding)\\s*(.*))?$");

    private static final Pattern SUBJECT_PREFIX_PATTERN = Pattern.compile(
            "(?i)^(?:with\\s+)?subject\\s+[\"']([^\"']+)[\"']\\s*(?::|-|saying|body)?\\s*(.*)$");

    // 6. Generate printable portal slips
    private static final Pattern PORTAL_SLIPS_PATTERN = Pattern.compile(
            "(?i)^(?:please\\s+)?(?:(?:print|generate|issue|create)\\s+(?:the\\s+|their\\s+)?"
                    + "(?:student\\s+)?(?:portal\\s+(?:login|activation)\\s+slips?|portal\\s+slips?|login\\s+slips?|activation\\s+slips?|student\\s+logins?)"
                    + "|(?:student\\s+)?portal\\s+(?:login|activation)\\s+slips?)$");

    /** Parses a plain-English instruction without counselor directory hints. */
    public ActionPlan plan(String prompt, int targetCount) {
        return plan(prompt, targetCount, List.of());
    }

    /**
     * Parses a compound plain-English instruction into a structured {@link ActionPlan}.
     *
     * @param prompt raw staff instruction
     * @param targetCount number of selected target students
     * @param counselorNames active counselor display names in scope for helpful preview matching
     */
    public ActionPlan plan(String prompt, int targetCount, List<String> counselorNames) {
        String cleanPrompt = prompt == null ? "" : prompt.trim();
        int safeTargets = Math.max(0, targetCount);
        List<String> safeCounselors = counselorNames == null ? List.of() : counselorNames;

        List<PlannedStep> steps = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        List<String> unrecognized = new ArrayList<>();
        boolean printableSlips = false;

        if (cleanPrompt.isEmpty()) {
            warnings.add("Enter a plain-English instruction describing the actions to run.");
            return new ActionPlan(
                    "", PLANNER_MODE_DETERMINISTIC, List.of(), warnings, List.of(), safeTargets, false);
        }

        if (safeTargets == 0) {
            warnings.add("Select at least one student (or a smart/saved group) before executing this plan.");
        }

        List<String> clauses = splitClauses(cleanPrompt);
        for (String rawClause : clauses) {
            String clause = trimClause(rawClause);
            if (clause.isEmpty()) {
                continue;
            }
            PlannedStep step = parseClause(clause, safeCounselors, warnings);
            if (step != null) {
                steps.add(step);
                if (ACTION_GENERATE_PORTAL_SLIPS.equals(step.actionKind())) {
                    printableSlips = true;
                }
            } else {
                unrecognized.add(clause);
            }
        }

        if (!unrecognized.isEmpty()) {
            warnings.add(unrecognized.size() == 1
                    ? "Could not recognize one instruction fragment: \"" + unrecognized.getFirst() + "\"."
                    : "Could not recognize " + unrecognized.size() + " instruction fragments; they will be ignored.");
        }

        if (steps.isEmpty()) {
            warnings.add("No supported SIS actions were matched. Try: \"Add to group Credit Recovery, assign counselor <name>, flag for counselor check-in, email guardians: <message>, or print portal slips.\"");
        }

        return new ActionPlan(
                cleanPrompt,
                PLANNER_MODE_DETERMINISTIC,
                steps,
                warnings,
                unrecognized,
                safeTargets,
                printableSlips);
    }

    private PlannedStep parseClause(String clause, List<String> counselorNames, List<String> warnings) {
        // Order: portal slips, remove from group, add to group, assign counselor, counselor note, family notice.
        if (PORTAL_SLIPS_PATTERN.matcher(clause).matches()) {
            return new PlannedStep(
                    ACTION_GENERATE_PORTAL_SLIPS,
                    "Generate printable portal slips",
                    "Generate one-time printable student portal handout slips with SIS ID and sign-in instructions.",
                    Map.of("slipType", "student_portal"),
                    true,
                    RISK_LOW);
        }

        Matcher removeGroup = REMOVE_FROM_GROUP_PATTERN.matcher(clause);
        if (removeGroup.matches()) {
            String rawName = firstNonBlank(removeGroup.group(1), removeGroup.group(2));
            String groupName = cleanEntityName(rawName, MAX_GROUP_NAME_LEN);
            if (groupName.isEmpty()) {
                warnings.add("Specify a group name for \"" + clause + "\".");
                return null;
            }
            return new PlannedStep(
                    ACTION_REMOVE_FROM_GROUP,
                    "Remove from student group",
                    "Remove selected students from saved group \"" + groupName + "\".",
                    Map.of("groupName", groupName),
                    true,
                    RISK_LOW);
        }

        Matcher addGroup = ADD_TO_GROUP_PATTERN.matcher(clause);
        if (addGroup.matches()) {
            String rawName = firstNonBlank(addGroup.group(1), addGroup.group(2), addGroup.group(3));
            String groupName = cleanEntityName(rawName, MAX_GROUP_NAME_LEN);
            if (groupName.isEmpty()) {
                warnings.add("Specify a group name for \"" + clause + "\".");
                return null;
            }
            return new PlannedStep(
                    ACTION_ADD_TO_GROUP,
                    "Add to student group",
                    "Add selected students to saved group \"" + groupName + "\" (creates the group if needed).",
                    Map.of("groupName", groupName),
                    true,
                    RISK_LOW);
        }

        Matcher assignCounselor = ASSIGN_COUNSELOR_PATTERN.matcher(clause);
        if (assignCounselor.matches()) {
            String rawName = firstNonBlank(assignCounselor.group(1), assignCounselor.group(2));
            String counselorName = cleanEntityName(rawName, 160);
            if (counselorName.isEmpty()) {
                warnings.add("Specify a counselor name for \"" + clause + "\".");
                return null;
            }
            String resolved = matchKnownCounselor(counselorName, counselorNames);
            if (resolved == null && !counselorNames.isEmpty()) {
                warnings.add("Counselor \"" + counselorName + "\" was not found in active counselor assignments; execution will still check active staff users.");
                resolved = counselorName;
            } else if (resolved == null) {
                resolved = counselorName;
            }
            return new PlannedStep(
                    ACTION_ASSIGN_COUNSELOR,
                    "Assign counselor",
                    "Assign primary counselor " + resolved + " for the current school year.",
                    Map.of("counselorName", resolved),
                    true,
                    RISK_MEDIUM);
        }

        Matcher flagCheckin = FLAG_CHECKIN_PATTERN.matcher(clause);
        if (flagCheckin.matches()) {
            String rawBody = unwrapQuotes(safeTrim(flagCheckin.group(1)));
            String note = rawBody.isEmpty()
                    ? "Flagged for counselor check-in via Student Action Center."
                    : truncate(rawBody, MAX_NOTE_LEN);
            String topic = inferConferenceTopic(note);
            Map<String, String> params = new LinkedHashMap<>();
            params.put("note", note);
            params.put("topicCategory", topic);
            return new PlannedStep(
                    ACTION_LOG_COUNSELOR_NOTE,
                    "Log counselor check-in note",
                    "Record an audited counseling conference log entry: \"" + note + "\"",
                    params,
                    false,
                    RISK_MEDIUM);
        }

        Matcher logNote = LOG_NOTE_PATTERN.matcher(clause);
        if (logNote.matches()) {
            String rawBody = unwrapQuotes(safeTrim(logNote.group(1)));
            if (rawBody.isEmpty()) {
                rawBody = "Support check-in logged via Student Action Center.";
                warnings.add("No note text was provided for \"" + clause + "\"; using a default check-in summary.");
            }
            String note = truncate(rawBody, MAX_NOTE_LEN);
            String topic = inferConferenceTopic(note);
            Map<String, String> params = new LinkedHashMap<>();
            params.put("note", note);
            params.put("topicCategory", topic);
            return new PlannedStep(
                    ACTION_LOG_COUNSELOR_NOTE,
                    "Log counselor check-in note",
                    "Record an audited counseling conference log entry: \"" + note + "\"",
                    params,
                    false,
                    RISK_MEDIUM);
        }

        Matcher familyNotice = FAMILY_NOTICE_PATTERN.matcher(clause);
        if (familyNotice.matches()) {
            String remainder = safeTrim(familyNotice.group(1));
            String subject = "Family Notice";
            String body = remainder;

            Matcher subjMatcher = SUBJECT_PREFIX_PATTERN.matcher(remainder);
            if (subjMatcher.matches()) {
                String extractedSubject = safeTrim(subjMatcher.group(1));
                if (!extractedSubject.isEmpty()) {
                    subject = truncate(extractedSubject, MAX_SUBJECT_LEN);
                }
                body = safeTrim(subjMatcher.group(2));
            }
            body = unwrapQuotes(body);
            if (body.isEmpty()) {
                body = "Please contact school staff regarding your student.";
                warnings.add("No notice body was supplied for family outreach; using a default school follow-up message.");
            } else {
                body = truncate(body, MAX_NOTICE_BODY_LEN);
            }

            Map<String, String> params = new LinkedHashMap<>();
            params.put("subject", subject);
            params.put("message", body);
            return new PlannedStep(
                    ACTION_QUEUE_FAMILY_NOTICE,
                    "Queue family email notice",
                    "Queue an audited family email notice (\"" + subject + "\") for linked guardians with an email on file: \"" + body + "\"",
                    params,
                    false,
                    RISK_HIGH);
        }

        return null;
    }

    /**
     * Splits compound plain-English instructions while respecting quoted spans and preserving natural
     * commas or conjunctions inside free-text family notices and counselor notes.
     */
    static List<String> splitClauses(String input) {
        List<String> quotes = new ArrayList<>();
        String masked = maskQuotes(input, quotes);

        List<String> out = new ArrayList<>();
        // First split on explicit statement separators (semicolons and newlines).
        for (String major : masked.split("(?:\\s*;\\s*|\\r?\\n)+")) {
            String trimmedMajor = major.trim();
            if (trimmedMajor.isEmpty()) {
                continue;
            }
            Pattern splitter = FREE_TEXT_CLAUSE_PATTERN.matcher(trimmedMajor).find()
                    ? SPLIT_BEFORE_ACTION
                    : SPLIT_GENERAL;
            for (String piece : splitter.split(trimmedMajor)) {
                String restored = restoreQuotes(piece, quotes).trim();
                if (!restored.isEmpty()) {
                    out.add(restored);
                }
            }
        }
        return out;
    }

    private static String maskQuotes(String input, List<String> quotes) {
        StringBuilder sb = new StringBuilder(input.length());
        int i = 0;
        while (i < input.length()) {
            char c = input.charAt(i);
            if (c == '"' || c == '\'') {
                // Only treat apostrophe as a quote delimiter if it starts a token (not "don't" or "student's").
                boolean isQuoteStart = c == '"'
                        || i == 0
                        || Character.isWhitespace(input.charAt(i - 1))
                        || input.charAt(i - 1) == ':'
                        || input.charAt(i - 1) == '(';
                if (isQuoteStart) {
                    int end = input.indexOf(c, i + 1);
                    if (end > i + 1) {
                        int idx = quotes.size();
                        quotes.add(input.substring(i, end + 1));
                        sb.append("__Q").append(idx).append("__");
                        i = end + 1;
                        continue;
                    }
                }
            }
            sb.append(c);
            i++;
        }
        return sb.toString();
    }

    private static String restoreQuotes(String masked, List<String> quotes) {
        if (quotes.isEmpty()) {
            return masked;
        }
        String result = masked;
        for (int i = 0; i < quotes.size(); i++) {
            result = result.replace("__Q" + i + "__", quotes.get(i));
        }
        return result;
    }

    private static String matchKnownCounselor(String requested, List<String> knownCounselors) {
        if (knownCounselors == null || knownCounselors.isEmpty()) {
            return null;
        }
        String needle = requested.trim().toLowerCase(Locale.ROOT);
        for (String name : knownCounselors) {
            if (name != null && name.trim().toLowerCase(Locale.ROOT).equals(needle)) {
                return name.trim();
            }
        }
        List<String> partialMatches = new ArrayList<>();
        for (String name : knownCounselors) {
            if (name != null && name.trim().toLowerCase(Locale.ROOT).contains(needle)) {
                partialMatches.add(name.trim());
            }
        }
        return partialMatches.size() == 1 ? partialMatches.getFirst() : null;
    }

    private static String inferConferenceTopic(String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        if (lower.contains("attend") || lower.contains("absent") || lower.contains("tardy") || lower.contains("truanc")) {
            return "attendance";
        }
        if (lower.contains("behav") || lower.contains("conduct") || lower.contains("discipline")) {
            return "behavior_support";
        }
        if (lower.contains("edp") || lower.contains("career") || lower.contains("pathway")) {
            return "edp_career";
        }
        if (lower.contains("college") || lower.contains("fafsa") || lower.contains("scholar")) {
            return "college_financial_aid";
        }
        if (lower.contains("mtss") || lower.contains("irip") || lower.contains("intervention")) {
            return "mtss_irip";
        }
        if (lower.contains("family") || lower.contains("parent") || lower.contains("guardian")) {
            return "family_coordination";
        }
        if (lower.contains("credit") || lower.contains("grade") || lower.contains("graduat")
                || lower.contains("tutor") || lower.contains("academic") || lower.contains("course")) {
            return "academic_progress";
        }
        return "other";
    }

    private static String trimClause(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.trim();
        s = s.replaceFirst("(?i)^(?:and\\s+then|then|and|also)\\s+", "").trim();
        while (!s.isEmpty() && (s.endsWith(".") || s.endsWith(";") || s.endsWith(","))) {
            s = s.substring(0, s.length() - 1).trim();
        }
        return s;
    }

    private static String cleanEntityName(String raw, int maxLen) {
        String s = unwrapQuotes(safeTrim(raw));
        while (!s.isEmpty() && (s.endsWith(".") || s.endsWith(";") || s.endsWith(","))) {
            s = s.substring(0, s.length() - 1).trim();
        }
        return truncate(s, maxLen);
    }

    private static String unwrapQuotes(String s) {
        if (s.length() >= 2) {
            char first = s.charAt(0);
            char last = s.charAt(s.length() - 1);
            if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                return s.substring(1, s.length() - 1).trim();
            }
        }
        return s;
    }

    private static String firstNonBlank(String... candidates) {
        for (String c : candidates) {
            if (c != null && !c.isBlank()) {
                return c;
            }
        }
        return "";
    }

    private static String safeTrim(String value) {
        return value == null ? "" : value.trim();
    }

    private static String truncate(String value, int maxLen) {
        if (value == null) {
            return "";
        }
        return value.length() <= maxLen ? value : value.substring(0, maxLen).trim();
    }
}
