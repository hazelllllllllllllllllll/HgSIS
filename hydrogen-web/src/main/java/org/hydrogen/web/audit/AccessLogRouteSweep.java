package org.hydrogen.web.audit;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.hydrogen.domain.audit.AccessLogEntry;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * The build-time half of the FERPA gate: finds every route under a student-data prefix that is neither
 * {@link AuditsStudentAccess} nor {@link NonStudentEndpoint}.
 *
 * <p>Call {@link #assertNoViolations(RequestMappingHandlerMapping)} from a test that starts the full web
 * context, so a controller added without an audit decision fails the build.
 *
 * <p>A route is under a prefix when its pattern starts with the prefix's segments. A pattern whose
 * segments could stand for them, such as {@code /{tenant}/records} or {@code /**}, is under it too: it
 * may serve a student path, so it needs a decision as well.
 */
public final class AccessLogRouteSweep {

    /** Path prefixes whose routes serve student data. */
    public static final List<String> PROTECTED_PREFIXES = List.of(
            "/students",
            "/attendance",
            "/gradebook",
            "/special-ed",
            "/sped",
            "/api/v1",
            "/standards",
            "/report-cards",
            "/transportation",
            "/dismissal",
            "/substitutes",
            "/sub",
            "/cafeteria",
            "/fees",
            "/counseling",
            "/assets",
            "/integrations",
            "/classes",
            "/search",
            "/state-reporting",
            "/registrar",
            "/academics",
            "/assessments",
            "/portal",
            "/health",
            "/discipline",
            "/data",
            "/ai",
            "/reports",
            "/outreach",
            "/visitors",
            "/pre-enrollment",
            "/printing",
            "/scheduling",
            "/transcripts",
            "/hall-pass",
            "/conferences",
            "/lockers",
            "/parking",
            "/messages",
            "/forms",
            "/pbis",
            "/crdc",
            "/athletics",
            "/admissions/lottery",
            "/kiosk");

    private AccessLogRouteSweep() {}

    /** One route that has no valid audit decision. */
    public record Violation(String route, String handler, String problem) {

        @Override
        public String toString() {
            return route + " (" + handler + "): " + problem;
        }
    }

    public static List<Violation> violations(RequestMappingHandlerMapping mapping) {
        return violations(mapping.getHandlerMethods());
    }

    public static List<Violation> violations(Map<RequestMappingInfo, HandlerMethod> handlers) {
        List<Violation> violations = new ArrayList<>();
        handlers.forEach((info, handler) -> {
            List<String> routes = protectedRoutes(info);
            if (routes.isEmpty()) {
                return;
            }
            String problem = problemWith(AuditMarkers.of(handler));
            if (problem != null) {
                String name = handler.getBeanType().getSimpleName() + "#" + handler.getMethod().getName();
                routes.forEach(route -> violations.add(new Violation(route, name, problem)));
            }
        });
        return List.copyOf(violations);
    }

    /** How many handlers the sweep treats as student routes; a test can check it is not looking at nothing. */
    public static int protectedHandlerCount(RequestMappingHandlerMapping mapping) {
        return (int) mapping.getHandlerMethods().keySet().stream()
                .filter(info -> !protectedRoutes(info).isEmpty())
                .count();
    }

    /** @throws AssertionError listing every route without a valid decision */
    public static void assertNoViolations(RequestMappingHandlerMapping mapping) {
        List<Violation> violations = violations(mapping);
        if (!violations.isEmpty()) {
            StringBuilder message = new StringBuilder()
                    .append(violations.size())
                    .append(" route(s) under a student-data prefix ")
                    .append(PROTECTED_PREFIXES)
                    .append(" are not audited. Add @AuditsStudentAccess, or @NonStudentEndpoint with a reason:");
            violations.forEach(v -> message.append("\n  ").append(v));
            throw new AssertionError(message.toString());
        }
    }

    private static String problemWith(AuditMarkers markers) {
        AuditsStudentAccess audits = markers.audits();
        NonStudentEndpoint nonStudent = markers.nonStudent();
        if (audits == null && nonStudent == null) {
            return "has neither @AuditsStudentAccess nor @NonStudentEndpoint";
        }
        if (audits != null && nonStudent != null) {
            return "has both @AuditsStudentAccess and @NonStudentEndpoint; pick one";
        }
        if (audits != null && (audits.action().isBlank() || audits.action().length() > AccessLogEntry.MAX_ACTION_LENGTH)) {
            return "@AuditsStudentAccess needs an action of 1-" + AccessLogEntry.MAX_ACTION_LENGTH + " characters";
        }
        if (nonStudent != null && nonStudent.reason().isBlank()) {
            return "@NonStudentEndpoint needs a reason";
        }
        return null;
    }

    private static List<String> protectedRoutes(RequestMappingInfo info) {
        return patternsOf(info).stream().filter(AccessLogRouteSweep::isProtected).toList();
    }

    /** Both condition kinds: {@code PathPatterns} is Spring's default, {@code Patterns} is the older AntPathMatcher one. */
    @SuppressWarnings("removal")
    private static Collection<String> patternsOf(RequestMappingInfo info) {
        Set<String> patterns = new LinkedHashSet<>();
        if (info.getPathPatternsCondition() != null) {
            patterns.addAll(info.getPathPatternsCondition().getPatternValues());
        }
        if (info.getPatternsCondition() != null) {
            patterns.addAll(info.getPatternsCondition().getPatterns());
        }
        return patterns;
    }

    static boolean isProtected(String pattern) {
        List<String> segments = segmentsOf(pattern);
        return PROTECTED_PREFIXES.stream().anyMatch(prefix -> couldCover(segments, segmentsOf(prefix)));
    }

    private static boolean couldCover(List<String> pattern, List<String> prefix) {
        for (int i = 0; i < prefix.size(); i++) {
            if (i >= pattern.size()) {
                return false;
            }
            String segment = pattern.get(i);
            if (segment.equals("**") || segment.startsWith("{*")) {
                return true; // stands for every remaining segment
            }
            if (!segment.equals(prefix.get(i)) && !hasWildcard(segment)) {
                return false;
            }
        }
        return true;
    }

    private static boolean hasWildcard(String segment) {
        return segment.indexOf('{') >= 0 || segment.indexOf('*') >= 0 || segment.indexOf('?') >= 0;
    }

    private static List<String> segmentsOf(String path) {
        return Arrays.stream(path.split("/")).filter(s -> !s.isEmpty()).toList();
    }
}
