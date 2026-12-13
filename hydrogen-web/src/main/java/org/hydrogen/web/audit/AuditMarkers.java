package org.hydrogen.web.audit;

import java.lang.reflect.Method;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.web.method.HandlerMethod;

/**
 * Which of {@link AuditsStudentAccess} and {@link NonStudentEndpoint} apply to a handler. An annotation
 * on the method settles it; the controller class is looked at only when the method has neither. The
 * interceptor and the route sweep both read it here, so they cannot disagree.
 */
record AuditMarkers(AuditsStudentAccess audits, NonStudentEndpoint nonStudent) {

    static AuditMarkers of(HandlerMethod handler) {
        Method method = handler.getMethod();
        AuditsStudentAccess audits = AnnotatedElementUtils.findMergedAnnotation(method, AuditsStudentAccess.class);
        NonStudentEndpoint nonStudent = AnnotatedElementUtils.findMergedAnnotation(method, NonStudentEndpoint.class);
        if (audits == null && nonStudent == null) {
            Class<?> controller = handler.getBeanType();
            audits = AnnotatedElementUtils.findMergedAnnotation(controller, AuditsStudentAccess.class);
            nonStudent = AnnotatedElementUtils.findMergedAnnotation(controller, NonStudentEndpoint.class);
        }
        return new AuditMarkers(audits, nonStudent);
    }
}
