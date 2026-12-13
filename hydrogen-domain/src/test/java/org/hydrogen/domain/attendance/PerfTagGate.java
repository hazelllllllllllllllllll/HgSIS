package org.hydrogen.domain.attendance;

import java.util.Locale;
import org.junit.jupiter.api.extension.ConditionEvaluationResult;
import org.junit.jupiter.api.extension.ExecutionCondition;
import org.junit.jupiter.api.extension.ExtensionContext;

/**
 * Leaves tests tagged {@code perf} out of the default run. Registered for every test in this module through
 * {@code src/test/resources/META-INF/services/org.junit.jupiter.api.extension.Extension}, switched on by
 * {@code junit.jupiter.extensions.autodetection.enabled=true} in {@code junit-platform.properties}, so no build file
 * changes. Run them with {@code HYDROGEN_PERF=true} in the environment (Gradle passes its environment to the test
 * JVM), for example {@code HYDROGEN_PERF=true ./gradlew :hydrogen-domain:test --tests '*AttendanceSubmitPerfTest'}.
 */
public final class PerfTagGate implements ExecutionCondition {

    static final String TAG = "perf";
    static final String SWITCH = "HYDROGEN_PERF";

    @Override
    public ConditionEvaluationResult evaluateExecutionCondition(ExtensionContext context) {
        if (!context.getTags().contains(TAG)) {
            return ConditionEvaluationResult.enabled("not a perf test");
        }
        if (enabled()) {
            return ConditionEvaluationResult.enabled(SWITCH + " is set");
        }
        return ConditionEvaluationResult.disabled("perf test: set " + SWITCH + "=true to run it");
    }

    static boolean enabled() {
        String env = System.getenv(SWITCH);
        String prop = System.getProperty("hydrogen.perf");
        return isTrue(env) || isTrue(prop);
    }

    private static boolean isTrue(String raw) {
        return raw != null && (raw.trim().equalsIgnoreCase("true") || raw.trim().equals("1")
                || raw.trim().toLowerCase(Locale.ROOT).equals("yes"));
    }
}
