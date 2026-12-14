package org.hydrogen;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.hydrogen.web.audit.AccessLogRouteSweep;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.stereotype.Controller;
import org.springframework.web.context.support.GenericWebApplicationContext;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.yaml.snakeyaml.Yaml;

/**
 * Assembled-application CI gates for {@code hydrogen-app}:
 * <ul>
 *   <li>Sweeps every production {@code @Controller}/{@code @RestController} (with the {@code conformance}
 *       profile active, so the profile-gated smoke routes are covered too) across all modules on
 *       {@code hydrogen-app}'s classpath (excluding test classes by code source, never by class name).
 *   <li>Pins {@code server.forward-headers-strategy: none} so Tomcat/Spring never strip
 *       {@code X-Forwarded-Host} before {@code DistrictRoutingFilter}.
 *   <li>Pins {@code ConformanceConfig} strictly to {@code @Profile("conformance")}.
 * </ul>
 */
class HydrogenAppRouteSweepTest {

    /** Gradebook, transcripts, family/student portals, OAuth + REST API, Data Workspace, Ask AI, reports, custom fields, outreach, Special Ed. */
    static final List<String> M3_TO_M5_CONTROLLERS = List.of(
            "GradebookController", "StudentTranscriptsController", "PortalController", "OAuthController",
            "ApiV1Controller", "DataWorkspaceController", "AiDrawerController", "ReportsController",
            "CustomFieldsController", "OutreachController", "SpedController");

    @Test
    void everyProductionControllerInAssembledAppPassesAccessLogSweep() throws Exception {
        ClassPathScanningCandidateComponentProvider scanner = new ClassPathScanningCandidateComponentProvider(false);
        // The walking-skeleton routes exist only under the conformance profile; sweep them too.
        StandardEnvironment conformance = new StandardEnvironment();
        conformance.setActiveProfiles("conformance");
        scanner.setEnvironment(conformance);
        scanner.addIncludeFilter(new AnnotationTypeFilter(Controller.class));
        List<Class<?>> productionControllers = new ArrayList<>();
        for (var candidate : scanner.findCandidateComponents("org.hydrogen")) {
            Class<?> type = Class.forName(candidate.getBeanClassName());
            String codeSource = type.getProtectionDomain().getCodeSource() == null
                    ? ""
                    : type.getProtectionDomain().getCodeSource().getLocation().toString();
            if (!codeSource.contains("/classes/java/test") && !codeSource.contains("/test-classes")) {
                productionControllers.add(type);
            }
        }
        assertThat(productionControllers)
                .extracting(Class::getSimpleName)
                .contains("HealthController", "RootController", "SmokeStudentController", "ConformanceOtpController",
                        "ConformanceDevSignInController", "PrivacyBlurController", "SseStreamController",
                        "SignInController", "RolesController", "StudentsController", "StudentGuardiansController",
                        "StudentEnrollmentsController", "QuickJumpController", "HomeController", "SchedulingController",
                        "TeacherAttendanceController", "ClerkAttendanceController", "StudentAttendanceController")
                // Every M3 to M5 production controller is part of the assembled application, so none can slip past
                // the sweep below by living on a classpath the sweep does not scan.
                .contains(M3_TO_M5_CONTROLLERS.toArray(String[]::new));

        GenericWebApplicationContext context = new GenericWebApplicationContext();
        for (Class<?> controller : productionControllers) {
            RootBeanDefinition bd = new RootBeanDefinition(controller);
            bd.setLazyInit(true);
            context.registerBeanDefinition(controller.getName(), bd);
        }
        context.refresh();
        RequestMappingHandlerMapping mapping = new RequestMappingHandlerMapping();
        mapping.setApplicationContext(context);
        mapping.afterPropertiesSet();

        assertThat(AccessLogRouteSweep.protectedHandlerCount(mapping)).isGreaterThanOrEqualTo(1);
        AccessLogRouteSweep.assertNoViolations(mapping);
    }

    @Test
    @SuppressWarnings("unchecked")
    void applicationYamlDisablesForwardHeadersStrategyAndUrlSessionTracking() throws Exception {
        try (var in = new ClassPathResource("application.yml").getInputStream()) {
            var root = (java.util.Map<String, Object>) new Yaml().load(in);
            var server = (java.util.Map<String, Object>) root.get("server");
            assertThat(server).isNotNull();
            assertThat(server.get("forward-headers-strategy")).isEqualTo("none");
            var servlet = (java.util.Map<String, Object>) server.get("servlet");
            assertThat(servlet).isNotNull();
            var session = (java.util.Map<String, Object>) servlet.get("session");
            assertThat(session).isNotNull();
            assertThat(session.get("tracking-modes")).isEqualTo("cookie");
        }
    }

    @Test
    void conformanceConfigIsRestrictedToConformanceProfile() {
        Profile profile = ConformanceConfig.class.getAnnotation(Profile.class);
        assertThat(profile).isNotNull();
        assertThat(profile.value()).containsExactly("conformance");
        Profile otpProfile = ConformanceOtpController.class.getAnnotation(Profile.class);
        assertThat(otpProfile).isNotNull();
        assertThat(otpProfile.value()).containsExactly("conformance");
        Profile devSignInProfile = ConformanceDevSignInController.class.getAnnotation(Profile.class);
        assertThat(devSignInProfile).isNotNull();
        assertThat(devSignInProfile.value()).containsExactly("conformance");
    }
}
