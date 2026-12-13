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
    // them is not mistaken for a student's name, but they are never offered.
    private static final Map<String, Screen> SCREENS = new LinkedHashMap<>();

    static {
        for (Screen screen : List.of(
                new Screen("students", "Students", "/students", true),
                new Screen("new_student", "New student", "/students/new", true),
                new Screen("attendance", "Attendance", "/attendance", false),
                new Screen("gradebook", "Gradebook", "/gradebook", false),
                new Screen("scheduling", "Scheduling", "/scheduling", false),
                new Screen("special_ed", "Special Ed", "/special-ed", false),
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
            Map.entry("pad tree", "scheduling"));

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
        return jump(ds, typed, ScopeFilter.UNRESTRICTED);
    }

    public QuickJumpResult jump(DataSource ds, String typed, ScopeFilter scope) {
        Objects.requireNonNull(scope, "scope");
        String text = typed == null ? "" : typed.trim().replaceAll("\\s+", " ");
        if (text.isEmpty()) {
            return new QuickJumpResult(null, List.of(), List.of(), "/students");
        }
        String listPath = "/students?q=" + URLEncoder.encode(text, StandardCharsets.UTF_8);
        String lower = text.toLowerCase(Locale.ROOT);

        // 1. A screen named exactly, by its title or an older name.
        Screen exact = screenNamed(lower);
        if (exact != null && exact.available()) {
            return new QuickJumpResult(exact.path(), List.of(new ScreenMatch(exact.title(), exact.path())), List.of(), listPath);
        }

        // 2. A student number or state student ID typed whole.
        if (!exactlyOneWord(text) || scope.isNone()) {
            return named(ds, text, listPath, partialScreens(lower), scope);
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
        return named(ds, text, listPath, partialScreens(lower), scope);
    }

    private QuickJumpResult named(
            DataSource ds, String text, String listPath, List<ScreenMatch> screens, ScopeFilter scope) {
        SearchPage page = search.search(ds, SearchQuery.parse(text), MAX_STUDENTS, 0, scope);
        String target = page.total() == 1 ? recordPath(page.rows().get(0).id()) : null;
        return new QuickJumpResult(target, screens, page.rows(), listPath);
    }

    /** The screen {@code lower} names exactly, by title or by an older name. */
    private static Screen screenNamed(String lower) {
        for (Screen screen : SCREENS.values()) {
            if (screen.title().toLowerCase(Locale.ROOT).equals(lower)) {
                return screen;
            }
        }
        String key = ALIASES.get(lower);
        return key == null ? null : SCREENS.get(key);
    }

    /** Screens whose title starts with what was typed, for the list when nothing matched whole. */
    private static List<ScreenMatch> partialScreens(String lower) {
        List<ScreenMatch> matches = new ArrayList<>();
        if (lower.length() >= 2) {
            for (Screen screen : SCREENS.values()) {
                if (screen.available() && screen.title().toLowerCase(Locale.ROOT).startsWith(lower)) {
                    matches.add(new ScreenMatch(screen.title(), screen.path()));
                }
            }
        }
        return matches;
    }

    private static boolean exactlyOneWord(String text) {
        return text.indexOf(' ') < 0 && text.indexOf('=') < 0 && text.indexOf(':') < 0 && text.indexOf(';') < 0;
    }

    private static String recordPath(long studentId) {
        return "/students/" + studentId + "/record";
    }
}
