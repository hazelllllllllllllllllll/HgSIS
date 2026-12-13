package org.hydrogen.domain.enrollment;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A student search as typed: plain words, plus filters written {@code key=value} or {@code key:value} and
 * separated by spaces or semicolons, such as {@code grade=10;school=canton role=home garcia}.
 *
 * <p>Filters:
 * <ul>
 *   <li>{@code grade=10}, {@code grade:9-12}, {@code gr:9,10}: the grade of the enrollment (K, 1 to 12, ...);
 *   <li>{@code school=canton}: part of a school's name, or its id or state code;
 *   <li>{@code id=1001}, {@code uic=994}: the start of the student number, or of the state student ID;
 *   <li>{@code status=active|withdrawn|all}: active students by default;
 *   <li>{@code role=home|operating_shared_time|nonpublic_shared_time|center_program}: the kind of enrollment.
 * </ul>
 * A {@code key=value} the search does not know, or a value it cannot use, is listed in {@link #ignored()}
 * for the screen to say so, never silently dropped. Everything else is a word: every word must start a name,
 * or a student number, or a state student ID.
 */
public record SearchQuery(
        String text,
        List<String> words,
        List<String> grades,
        List<String> schools,
        List<String> ids,
        List<String> stateIds,
        List<String> roles,
        Status status,
        List<String> ignored) {

    /** Which students a search lists. */
    public enum Status { ACTIVE, WITHDRAWN, ALL }

    private static final Pattern FILTER = Pattern.compile("^([A-Za-z0-9_]+)[=:](.+)$");
    private static final Pattern RANGE = Pattern.compile("^(\\d{1,2})-(\\d{1,2})$");
    private static final Set<String> GRADE_KEYS = Set.of("grade", "gr");
    private static final Set<String> SCHOOL_KEYS = Set.of("school", "sch");
    private static final Set<String> ID_KEYS = Set.of("id", "sis", "sis_id");
    private static final Set<String> STATE_ID_KEYS = Set.of("uic", "state_id", "stateid");
    private static final Set<String> ROLE_KEYS = Set.of("role", "program");

    public SearchQuery {
        words = List.copyOf(words);
        grades = List.copyOf(grades);
        schools = List.copyOf(schools);
        ids = List.copyOf(ids);
        stateIds = List.copyOf(stateIds);
        roles = List.copyOf(roles);
        ignored = List.copyOf(ignored);
    }

    /** A longer search is cut: nobody types more, and every word and filter becomes a SQL parameter. */
    public static final int MAX_TEXT = 300;
    private static final int MAX_WORDS = 10;
    private static final int MAX_GRADES = 30;

    public static SearchQuery parse(String input) {
        String trimmed = input == null ? "" : input.trim();
        String text = trimmed.length() > MAX_TEXT ? trimmed.substring(0, MAX_TEXT) : trimmed;
        List<String> words = new ArrayList<>();
        List<String> grades = new ArrayList<>();
        List<String> schools = new ArrayList<>();
        List<String> ids = new ArrayList<>();
        List<String> stateIds = new ArrayList<>();
        List<String> roles = new ArrayList<>();
        List<String> ignored = new ArrayList<>();
        Status status = Status.ACTIVE;

        for (String token : text.split("[;\\s]+")) {
            if (token.isEmpty()) {
                continue;
            }
            Matcher filter = FILTER.matcher(token);
            if (!filter.matches()) {
                String word = token.replaceAll("^,+|,+$", "");
                if (!word.isEmpty() && words.size() < MAX_WORDS) {
                    words.add(word);
                }
                continue;
            }
            String key = filter.group(1).toLowerCase(Locale.ROOT);
            String value = filter.group(2);
            if (GRADE_KEYS.contains(key)) {
                grades.addAll(gradesOf(value));
            } else if (SCHOOL_KEYS.contains(key)) {
                schools.add(value);
            } else if (ID_KEYS.contains(key)) {
                ids.add(value);
            } else if (STATE_ID_KEYS.contains(key)) {
                stateIds.add(value);
            } else if (ROLE_KEYS.contains(key)) {
                String role = value.toLowerCase(Locale.ROOT);
                if (EnrollmentService.ROLES.contains(role)) {
                    roles.add(role);
                } else {
                    ignored.add(token);
                }
            } else if (key.equals("status")) {
                switch (value.toLowerCase(Locale.ROOT)) {
                    case "active" -> status = Status.ACTIVE;
                    case "withdrawn", "exited" -> status = Status.WITHDRAWN;
                    case "all" -> status = Status.ALL;
                    default -> ignored.add(token);
                }
            } else {
                ignored.add(token);
            }
        }
        List<String> limitedGrades = grades.size() > MAX_GRADES ? grades.subList(0, MAX_GRADES) : grades;
        return new SearchQuery(text, words, limitedGrades, schools, ids, stateIds, roles, status, ignored);
    }

    /** {@code 10}, {@code 9,10} or {@code 9-12}, as the list of grades it names. */
    private static List<String> gradesOf(String value) {
        List<String> grades = new ArrayList<>();
        for (String part : value.split(",")) {
            String grade = part.trim();
            if (grade.isEmpty()) {
                continue;
            }
            Matcher range = RANGE.matcher(grade);
            if (range.matches()) {
                int from = Integer.parseInt(range.group(1));
                int to = Integer.parseInt(range.group(2));
                for (int g = from; g <= to; g++) {
                    grades.add(Integer.toString(g));
                }
            } else {
                grades.add(grade.toUpperCase(Locale.ROOT));
            }
        }
        return grades;
    }

    /** True when there is nothing to search for and no filter: every active student. */
    public boolean isEmpty() {
        return words.isEmpty() && grades.isEmpty() && schools.isEmpty() && ids.isEmpty() && stateIds.isEmpty()
                && roles.isEmpty() && status == Status.ACTIVE;
    }

    /** The same search with every status, for stepping through students who are no longer active. */
    public SearchQuery withAllStatuses() {
        return parse(text + " status=all");
    }
}
