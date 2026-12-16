package org.hydrogen.domain.enrollment;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.domain.roles.StudentScopeService.ScopeFilter;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Quick Jump: from what someone types to the screen or the student they mean.
 *
 * <p>A screen is found by its own title, or by one of the older names people still type for it (the
 * {@link #ALIASES} table). The older names live only in this table, on the server, so nothing a person sees
 * ever carries them: the result names the screen by its own title.
 *
 * <p>A student is found by student number or state student ID (exact), or by the same search the student
 * list uses ({@link SearchQuery}). When exactly one thing matches, {@link QuickJumpResult#target()} says
 * where to go; otherwise the user chooses from the list.
 *
 * <p>Students come only from the district database the caller's {@link DataSource} points at.
 */
public final class QuickJumpService {

    /** How many students Quick Jump lists when it cannot decide. */
    public static final int MAX_STUDENTS = 6;

    /** A screen: its own title and path, and whether this build has it. */
    private record Screen(String key, String title, String path, boolean available) {}

    // Only the screens this build has can be jumped to. The rest are known so that an older name for one of
    // them is not mistaken for a student's name; when a caller supplies the signed-in user's permitted screens,
    // any core screen whose path or title is permitted becomes available automatically.
    private static final Map<String, Screen> SCREENS = new LinkedHashMap<>();

    static {
        for (Screen screen : List.of(
                new Screen("students", "Students", "/students", true),
                new Screen("new_student", "New student", "/students/new", true),
                new Screen("attendance", "Attendance", "/attendance/clerk", false),
                new Screen("gradebook", "Gradebook", "/gradebook", false),
                new Screen("scheduling", "Scheduling", "/scheduling", false),
                new Screen("special_ed", "Special Ed", "/sped", false),
                new Screen("outreach", "Outreach", "/outreach", false),
                new Screen("data", "Data", "/data", false))) {
            SCREENS.put(screen.key(), screen);
        }
    }

    /** Older screen names, lower case, to the key of the screen they now mean. */
    private static final Map<String, String> ALIASES = Map.ofEntries(
            Map.entry("quick lookup", "students"),
            Map.entry("stu", "students"),
            Map.entry("student search", "students"),
            Map.entry("quick admit", "new_student"),
            Map.entry("new student", "new_student"),
            Map.entry("enroll student", "new_student"),
            Map.entry("stored grades", "gradebook"),
            Map.entry("gradesheet", "gradebook"),
            Map.entry("classroom monitor", "attendance"),
            Map.entry("atn", "attendance"),
            Map.entry("his", "attendance"),
            Map.entry("special functions", "data"),
            Map.entry("data mining", "data"),
            Map.entry("mass email", "outreach"),
            Map.entry("seefs", "special_ed"),
            Map.entry("sped", "special_ed"),
            Map.entry("pad tree", "scheduling"));

    /** Short operational aliases matched strictly against the caller's permitted screen paths. */
    private static final Map<String, String> PERMITTED_PATH_ALIASES = Map.ofEntries(
            Map.entry("pos", "/cafeteria/pos"),
            Map.entry("cafeteria pos", "/cafeteria/pos"),
            Map.entry("point of sale", "/cafeteria/pos"),
            Map.entry("lunch", "/cafeteria"),
            Map.entry("iep", "/sped"),
            Map.entry("504", "/sped"),
            Map.entry("subs", "/substitutes"),
            Map.entry("sub coverage", "/substitutes"),
            Map.entry("dismissal", "/dismissal"),
            Map.entry("visitors", "/visitors"),
            Map.entry("kiosk", "/assets/scan"),
            Map.entry("ai", "/ai"),
            Map.entry("ask ai", "/ai"),
            Map.entry("settings", "/district/settings"),
            Map.entry("roles", "/district/roles"),
            Map.entry("permissions", "/district/roles"));

    private final StudentSearchService search;

    public QuickJumpService(StudentSearchService search) {
        this.search = Objects.requireNonNull(search, "search");
    }

    /** The titles of every screen Quick Jump can offer. */
    public static List<String> screenTitles() {
        return SCREENS.values().stream().filter(Screen::available).map(Screen::title).toList();
    }

    /** How many older names the table holds. */
    public static int aliasCount() {
        return ALIASES.size();
    }

    public QuickJumpResult jump(DataSource ds, String typed) {
        return jump(ds, typed, ScopeFilter.UNRESTRICTED, null);
    }

    public QuickJumpResult jump(DataSource ds, String typed, ScopeFilter scope) {
        return jump(ds, typed, scope, null);
    }

    /**
     * Resolves {@code typed} against the signed-in user's permission-filtered {@code permittedScreens}
     * (when non-null) before falling back to student ID and student-name lookup.
     */
    public QuickJumpResult jump(
            DataSource ds, String typed, ScopeFilter scope, List<ScreenMatch> permittedScreens) {
        Objects.requireNonNull(scope, "scope");
        String text = typed == null ? "" : typed.trim().replaceAll("\\s+", " ");
        if (text.isEmpty()) {
            return new QuickJumpResult(null, List.of(), List.of(), "/students");
        }
        String listPath = "/students?q=" + URLEncoder.encode(text, StandardCharsets.UTF_8);
        String lower = text.toLowerCase(Locale.ROOT);

        // 1. A screen named exactly, by its title or an older name (filtered by permittedScreens when provided).
        ScreenMatch exact = exactScreenMatch(lower, permittedScreens);
        if (exact != null) {
            return new QuickJumpResult(exact.path(), List.of(exact), List.of(), listPath);
        }

        List<ScreenMatch> partials = partialScreens(lower, permittedScreens);

        // 2. A student number or state student ID typed whole.
        if (!exactlyOneWord(text) || scope.isNone()) {
            return named(ds, text, listPath, partials, scope, permittedScreens != null);
        }
        StringBuilder sql = new StringBuilder(
                "SELECT TOP (2) s.id, s.sis_id, s.state_student_id, s.first_name, s.last_name, s.preferred_first_name, "
                        + "s.grade_level, s.status, sc.name AS school_name FROM dbo.students s "
                        + "JOIN dbo.schools sc ON sc.id = s.school_id "
                        + "WHERE (s.sis_id = ? OR s.state_student_id = ? OR s.uic = ?)");
        List<Object> params = new ArrayList<>();
        params.add(text);
        params.add(text);
        params.add(text);
        if (!scope.isUnrestricted()) {
            sql.append(" AND ").append(scope.sql());
            params.addAll(scope.params());
        }
        List<StudentSummary> byNumber = JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query(StudentSearchService::summary)
                .list();
        if (byNumber.size() == 1) {
            return new QuickJumpResult(recordPath(byNumber.get(0).id()), List.of(), byNumber, listPath);
        }
        return named(ds, text, listPath, partials, scope, permittedScreens != null);
    }

    private QuickJumpResult named(
            DataSource ds,
            String text,
            String listPath,
            List<ScreenMatch> screens,
            ScopeFilter scope,
            boolean hasPermittedCatalog) {
        SearchPage page = search.search(ds, SearchQuery.parse(text), MAX_STUDENTS, 0, scope);
        String target = page.total() == 1 ? recordPath(page.rows().get(0).id()) : null;
        if (target == null
                && hasPermittedCatalog
                && page.total() == 0
                && screens.size() == 1
                && text.length() >= 3
                && text.indexOf('=') < 0
                && text.indexOf(':') < 0) {
            target = screens.get(0).path();
        }
        return new QuickJumpResult(target, screens, page.rows(), listPath);
    }

    /** The screen {@code lower} names exactly, by title or by an older name, honoring {@code permittedScreens}. */
    private static ScreenMatch exactScreenMatch(String lower, List<ScreenMatch> permittedScreens) {
        if (permittedScreens == null) {
            Screen exact = screenNamed(lower);
            return exact != null && exact.available() ? new ScreenMatch(exact.title(), exact.path()) : null;
        }
        // 1a. Exact match on any permitted screen title.
        for (ScreenMatch candidate : permittedScreens) {
            if (isSafeCandidate(candidate) && candidate.title().trim().toLowerCase(Locale.ROOT).equals(lower)) {
                return candidate;
            }
        }
        // 1b. Core screen alias or title resolved strictly against permittedScreens.
        Screen core = screenNamed(lower);
        if (core != null) {
            ScreenMatch permitted = findPermittedByPathOrTitle(permittedScreens, core.path(), core.title());
            if (permitted != null) {
                return permitted;
            }
        }
        // 1c. Operational alias resolved strictly against permittedScreens.
        String aliasPath = PERMITTED_PATH_ALIASES.get(lower);
        if (aliasPath != null) {
            return findPermittedByPathOrTitle(permittedScreens, aliasPath, null);
        }
        return null;
    }

    /** The core screen {@code lower} names exactly, by title or by an older name. */
    private static Screen screenNamed(String lower) {
        for (Screen screen : SCREENS.values()) {
            if (screen.title().toLowerCase(Locale.ROOT).equals(lower)) {
                return screen;
            }
        }
        String key = ALIASES.get(lower);
        return key == null ? null : SCREENS.get(key);
    }

    private static ScreenMatch findPermittedByPathOrTitle(
            List<ScreenMatch> permittedScreens, String path, String title) {
        if (path != null) {
            for (ScreenMatch candidate : permittedScreens) {
                if (isSafeCandidate(candidate) && candidate.path().equalsIgnoreCase(path)) {
                    return candidate;
                }
            }
        }
        if (title != null) {
            String lowerTitle = title.toLowerCase(Locale.ROOT);
            for (ScreenMatch candidate : permittedScreens) {
                if (isSafeCandidate(candidate) && candidate.title().trim().toLowerCase(Locale.ROOT).equals(lowerTitle)) {
                    return candidate;
                }
            }
        }
        return null;
    }

    /** Screens whose title starts with what was typed, for the list when nothing matched whole. */
    private static List<ScreenMatch> partialScreens(String lower, List<ScreenMatch> permittedScreens) {
        List<ScreenMatch> matches = new ArrayList<>();
        if (lower.length() < 2) {
            return matches;
        }
        if (permittedScreens == null) {
            for (Screen screen : SCREENS.values()) {
                if (screen.available() && screen.title().toLowerCase(Locale.ROOT).startsWith(lower)) {
                    matches.add(new ScreenMatch(screen.title(), screen.path()));
                }
            }
            return matches;
        }
        Map<String, ScreenMatch> byPath = new LinkedHashMap<>();
        for (ScreenMatch candidate : permittedScreens) {
            if (!isSafeCandidate(candidate)) {
                continue;
            }
            String titleLower = candidate.title().trim().toLowerCase(Locale.ROOT);
            if (titleLower.startsWith(lower)) {
                byPath.putIfAbsent(candidate.path(), candidate);
            }
        }
        matches.addAll(byPath.values());
        return matches;
    }

    private static boolean isSafeCandidate(ScreenMatch candidate) {
        if (candidate == null || candidate.title() == null || candidate.title().isBlank()) {
            return false;
        }
        String path = candidate.path();
        if (path == null || !path.startsWith("/") || path.startsWith("//")) {
            return false;
        }
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c == '\\' || c < 0x20 || c == 0x7f) {
                return false;
            }
        }
        return true;
    }

    private static boolean exactlyOneWord(String text) {
        return text.indexOf(' ') < 0 && text.indexOf('=') < 0 && text.indexOf(':') < 0 && text.indexOf(';') < 0;
    }

    private static String recordPath(long studentId) {
        return "/students/" + studentId + "/record";
    }
}
