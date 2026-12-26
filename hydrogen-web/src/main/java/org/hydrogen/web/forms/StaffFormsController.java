package org.hydrogen.web.forms;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.forms.DigitalFormAccessService;
import org.hydrogen.domain.forms.DigitalFormAssignmentService;
import org.hydrogen.domain.forms.DigitalFormModels;
import org.hydrogen.domain.forms.DigitalFormModels.AssignmentTrackerView;
import org.hydrogen.domain.forms.DigitalFormModels.CreateAssignmentRequest;
import org.hydrogen.domain.forms.DigitalFormModels.CreateTemplateRequest;
import org.hydrogen.domain.forms.DigitalFormModels.FeeCatalogOption;
import org.hydrogen.domain.forms.DigitalFormModels.FormAssignment;
import org.hydrogen.domain.forms.DigitalFormModels.FormFieldDefinition;
import org.hydrogen.domain.forms.DigitalFormModels.FormTemplate;
import org.hydrogen.domain.forms.DigitalFormModels.FormsWorkspaceAccess;
import org.hydrogen.domain.forms.DigitalFormModels.LocalizedFormCopy;
import org.hydrogen.domain.forms.DigitalFormModels.ReminderQueueRequest;
import org.hydrogen.domain.forms.DigitalFormModels.ReminderQueueResult;
import org.hydrogen.domain.forms.DigitalFormModels.SchoolOption;
import org.hydrogen.domain.forms.DigitalFormModels.SectionOption;
import org.hydrogen.domain.forms.DigitalFormModels.StudentGroupOption;
import org.hydrogen.domain.forms.DigitalFormModels.UpdateTemplateRequest;
import org.hydrogen.domain.forms.DigitalFormReminderService;
import org.hydrogen.domain.forms.DigitalFormTemplateService;
import org.hydrogen.domain.scheduling.SchedulingClock;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * Staff web controller for Digital Forms, Field-Trip Slips &amp; E-Signatures ({@code /forms/**}, {@code V090}).
 *
 * <p>Security &amp; FERPA invariants:
 * <ul>
 *   <li>Every handler carries {@link AuditsStudentAccess}, sets {@code Cache-Control: private, no-store} and
 *       {@code Vary: Cookie}, requires an authenticated user ({@code 401}), and enforces school/section-scoped
 *       {@code forms.manage}, {@code forms.track}, and {@code forms.remind} permissions ({@code 403}).</li>
 *   <li>All POST mutations require Spring Security CSRF tokens.</li>
 *   <li>Page titles never contain student names; student names, SIS IDs, and signer names carry
 *       {@code data-pii-blur="true"}; fee pills show strictly neutral {@code Fee Paid} / {@code Fee Open} states
 *       with zero waiver or benefit leakage.</li>
 * </ul>
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "digital_forms")
public class StaffFormsController {

    private static final DateTimeFormatter TIMESTAMP_FMT = DateTimeFormatter.ofPattern("MMM d, yyyy HH:mm");
    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("MMM d, yyyy");

    private static final String STARTER_FIELDS_SCHEMA_JSON = """
            [
              {
                "key": "guardian_consent",
                "type": "attestation",
                "required": true
              }
            ]""";

    private static final String STARTER_LABELS_JSON = """
            {
              "en": {
                "title": "",
                "body": "",
                "fields": {
                  "guardian_consent": "I have read and agree to the terms of this form."
                }
              }
            }""";

    /** One-click district starter preset for {@code /forms/templates/new?preset=...}. */
    public record TemplatePreset(
            String key,
            String label,
            String templateKey,
            String category,
            String signerAudience,
            String fieldsSchemaJson,
            String labelsJson,
            LocalizedFormCopy copyEn,
            LocalizedFormCopy copyEs) {}

    private static final Map<String, TemplatePreset> STARTER_PRESETS = buildStarterPresets();

    private static Map<String, TemplatePreset> buildStarterPresets() {
        Map<String, TemplatePreset> map = new LinkedHashMap<>();
        map.put("device_1to1", new TemplatePreset(
                "device_1to1",
                "1:1 Device Take-Home Program",
                "device_1to1_take_home",
                "aup",
                "guardian",
                """
                [
                  { "key": "participate_take_home", "type": "yes_no", "required": true },
                  { "key": "protection_plan", "type": "select", "required": true, "options": ["Standard Protection Plan ($25/year)", "Decline Protection Plan (Family Responsible for Repairs)", "Request District Fee Assistance / Waiver"] },
                  { "key": "home_internet_access", "type": "yes_no", "required": false },
                  { "key": "care_agreement", "type": "attestation", "required": true }
                ]""",
                """
                {
                  "en": {
                    "title": "1:1 Device Take-Home Program Agreement",
                    "body": "Enroll your student in the district 1:1 Chromebook/laptop take-home program for daily classroom and home learning. Devices remain district property and must be returned at the end of the school year or upon withdrawal.",
                    "fields": {
                      "participate_take_home": "Allow my student to take their assigned 1:1 device home daily",
                      "protection_plan": "Optional device protection plan selection",
                      "home_internet_access": "Does your household have reliable home internet access for schoolwork?",
                      "care_agreement": "I agree to the district 1:1 Device Care, Acceptable Use, and Return Policy."
                    }
                  },
                  "es": {
                    "title": "Acuerdo del Programa de Dispositivos 1:1 para el Hogar",
                    "body": "Inscriba a su estudiante en el programa 1:1 para llevar su Chromebook o computadora portátil a casa para el aprendizaje diario.",
                    "fields": {
                      "participate_take_home": "Permitir que mi estudiante lleve su dispositivo 1:1 asignado a casa",
                      "protection_plan": "Selección del plan de protección del dispositivo",
                      "home_internet_access": "¿Tiene su hogar acceso confiable a internet para las tareas escolares?",
                      "care_agreement": "Acepto la política del distrito sobre cuidado, uso aceptable y devolución del dispositivo 1:1."
                    }
                  }
                }""",
                new LocalizedFormCopy(
                        "1:1 Device Take-Home Program Agreement",
                        "Enroll your student in the district 1:1 Chromebook/laptop take-home program for daily classroom and home learning. Devices remain district property and must be returned at the end of the school year or upon withdrawal.",
                        Map.of()),
                new LocalizedFormCopy(
                        "Acuerdo del Programa de Dispositivos 1:1 para el Hogar",
                        "Inscriba a su estudiante en el programa 1:1 para llevar su Chromebook o computadora portátil a casa para el aprendizaje diario.",
                        Map.of())));

        map.put("aup", new TemplatePreset(
                "aup",
                "Acceptable Use Policy (AUP)",
                "acceptable_use_policy",
                "aup",
                "guardian",
                """
                [
                  { "key": "network_rules", "type": "attestation", "required": true },
                  { "key": "digital_citizenship", "type": "checkbox", "required": true }
                ]""",
                """
                {
                  "en": {
                    "title": "Student Technology & Acceptable Use Policy",
                    "body": "District networks, accounts, and instructional tools are provided for educational purposes and filtered in compliance with CIPA.",
                    "fields": {
                      "network_rules": "I have reviewed and accept the District Acceptable Use Policy with my student.",
                      "digital_citizenship": "I understand student accounts are monitored for educational safety."
                    }
                  },
                  "es": {
                    "title": "Política de Uso Aceptable de Tecnología Estudiantil",
                    "body": "Las redes, cuentas y herramientas educativas del distrito se proporcionan con fines educativos.",
                    "fields": {
                      "network_rules": "He revisado y acepto la Política de Uso Aceptable del distrito con mi estudiante.",
                      "digital_citizenship": "Entiendo que las cuentas estudiantiles son supervisadas para la seguridad educativa."
                    }
                  }
                }""",
                new LocalizedFormCopy(
                        "Student Technology & Acceptable Use Policy",
                        "District networks, accounts, and instructional tools are provided for educational purposes and filtered in compliance with CIPA.",
                        Map.of()),
                new LocalizedFormCopy(
                        "Política de Uso Aceptable de Tecnología Estudiantil",
                        "Las redes, cuentas y herramientas educativas del distrito se proporcionan con fines educativos.",
                        Map.of())));

        map.put("photo_release", new TemplatePreset(
                "photo_release",
                "Photo & Media Release",
                "photo_media_release",
                "photo_release",
                "guardian",
                """
                [
                  { "key": "yearbook_and_school_news", "type": "yes_no", "required": true },
                  { "key": "district_website_social", "type": "yes_no", "required": true }
                ]""",
                """
                {
                  "en": {
                    "title": "Annual Photo, Video & Media Release",
                    "body": "Choose how your student's photograph or first name may appear in school publications and celebrations during the school year.",
                    "fields": {
                      "yearbook_and_school_news": "Permit student photo in school yearbook and building newsletters",
                      "district_website_social": "Permit student photo on the district website and official district announcements"
                    }
                  },
                  "es": {
                    "title": "Autorización Anual de Fotos, Video y Medios",
                    "body": "Elija cómo puede aparecer la fotografía de su estudiante en publicaciones y celebraciones escolares.",
                    "fields": {
                      "yearbook_and_school_news": "Permitir la foto en el anuario escolar y boletines de la escuela",
                      "district_website_social": "Permitir la foto en el sitio web y anuncios oficiales del distrito"
                    }
                  }
                }""",
                new LocalizedFormCopy(
                        "Annual Photo, Video & Media Release",
                        "Choose how your student's photograph or first name may appear in school publications and celebrations during the school year.",
                        Map.of()),
                new LocalizedFormCopy(
                        "Autorización Anual de Fotos, Video y Medios",
                        "Elija cómo puede aparecer la fotografía de su estudiante en publicaciones y celebraciones escolares.",
                        Map.of())));

        map.put("transportation_opt_in", new TemplatePreset(
                "transportation_opt_in",
                "Transportation & Bus Opt-In",
                "transportation_bus_opt_in",
                "general",
                "guardian",
                """
                [
                  { "key": "needs_am_bus", "type": "yes_no", "required": true },
                  { "key": "needs_pm_bus", "type": "yes_no", "required": true },
                  { "key": "alternate_dropoff_notes", "type": "text", "required": false }
                ]""",
                """
                {
                  "en": {
                    "title": "District Bus Transportation Request",
                    "body": "Let our transportation team know if your student needs morning or afternoon bus routing for the upcoming school year.",
                    "fields": {
                      "needs_am_bus": "Student requires morning (AM) bus pickup",
                      "needs_pm_bus": "Student requires afternoon (PM) bus drop-off",
                      "alternate_dropoff_notes": "Daycare or alternate stop notes (optional)"
                    }
                  },
                  "es": {
                    "title": "Solicitud de Transporte en Autobús del Distrito",
                    "body": "Infórmenos si su estudiante necesita ruta de autobús por la mañana o por la tarde.",
                    "fields": {
                      "needs_am_bus": "El estudiante necesita autobús por la mañana (AM)",
                      "needs_pm_bus": "El estudiante necesita autobús por la tarde (PM)",
                      "alternate_dropoff_notes": "Notas sobre guardería o parada alternativa (opcional)"
                    }
                  }
                }""",
                new LocalizedFormCopy(
                        "District Bus Transportation Request",
                        "Let our transportation team know if your student needs morning or afternoon bus routing for the upcoming school year.",
                        Map.of()),
                new LocalizedFormCopy(
                        "Solicitud de Transporte en Autobús del Distrito",
                        "Infórmenos si su estudiante necesita ruta de autobús por la mañana o por la tarde.",
                        Map.of())));

        map.put("bullying_investigation", new TemplatePreset(
                "bullying_investigation",
                "Bullying / Harassment Investigation",
                "bullying_harassment_investigation",
                "general",
                "guardian",
                """
                [
                  { "key": "bullying_type", "type": "select", "required": true, "options": ["Verbal / Taunting", "Physical", "Social / Exclusion", "Cyberbullying / Electronic", "Written / Property"] },
                  { "key": "pattern_repeated", "type": "yes_no", "required": true },
                  { "key": "witness_statements_collected", "type": "yes_no", "required": true },
                  { "key": "safety_plan_established", "type": "checkbox", "required": true },
                  { "key": "investigation_summary", "type": "text", "required": true },
                  { "key": "family_notification_date", "type": "date", "required": false }
                ]""",
                """
                {
                  "en": {
                    "title": "Bullying & Harassment Investigation Worksheet",
                    "body": "Document investigation findings, witness verification, and student safety steps following a bullying or harassment report under Michigan Matt's Safe School Law (MCL 380.1310b).",
                    "fields": {
                      "bullying_type": "Primary type of bullying or harassment reported",
                      "pattern_repeated": "Does evidence indicate a repeated pattern or severe single incident?",
                      "witness_statements_collected": "Were witness and participant statements collected?",
                      "safety_plan_established": "Student safety and supervision plan has been put in place.",
                      "investigation_summary": "Factual investigation findings and next steps",
                      "family_notification_date": "Date families were notified of findings"
                    }
                  },
                  "es": {
                    "title": "Hoja de Investigación de Acoso e Intimidación",
                    "body": "Documente los hallazgos de la investigación, las declaraciones de testigos y las medidas de seguridad estudiantil.",
                    "fields": {
                      "bullying_type": "Tipo principal de acoso o intimidación reportado",
                      "pattern_repeated": "¿Indica la evidencia un patrón repetido o un incidente grave?",
                      "witness_statements_collected": "¿Se recopilaron declaraciones de testigos y participantes?",
                      "safety_plan_established": "Se ha establecido un plan de seguridad y supervisión estudiantil.",
                      "investigation_summary": "Hallazgos objetivos de la investigación y próximos pasos",
                      "family_notification_date": "Fecha de notificación a las familias"
                    }
                  }
                }""",
                new LocalizedFormCopy(
                        "Bullying & Harassment Investigation Worksheet",
                        "Document investigation findings, witness verification, and student safety steps following a bullying or harassment report under Michigan Matt's Safe School Law (MCL 380.1310b).",
                        Map.of()),
                new LocalizedFormCopy(
                        "Hoja de Investigación de Acoso e Intimidación",
                        "Documente los hallazgos de la investigación, las declaraciones de testigos y las medidas de seguridad estudiantil.",
                        Map.of())));

        map.put("bus_conduct_slip", new TemplatePreset(
                "bus_conduct_slip",
                "Bus Conduct Slip",
                "bus_conduct_slip",
                "general",
                "guardian",
                """
                [
                  { "key": "bus_route_number", "type": "text", "required": true },
                  { "key": "incident_period", "type": "select", "required": true, "options": ["Morning (AM) Route", "Afternoon (PM) Route", "Activity / Field Trip Bus"] },
                  { "key": "safety_infraction", "type": "select", "required": true, "options": ["Out of seat while bus moving", "Refusal to follow driver instructions", "Disruptive language or gestures", "Peer altercation on bus", "Bus property damage"] },
                  { "key": "prior_driver_warnings", "type": "yes_no", "required": true },
                  { "key": "driver_observations", "type": "text", "required": true },
                  { "key": "guardian_acknowledgment", "type": "attestation", "required": true }
                ]""",
                """
                {
                  "en": {
                    "title": "School Bus Conduct Report",
                    "body": "Safe school transportation depends on every rider following driver safety directions. Review this conduct notice with your student and sign below to confirm receipt.",
                    "fields": {
                      "bus_route_number": "Bus or route number",
                      "incident_period": "Route period",
                      "safety_infraction": "Primary bus safety concern",
                      "prior_driver_warnings": "Had the driver issued prior verbal warnings or seat reassignment?",
                      "driver_observations": "Driver factual description and interventions attempted",
                      "guardian_acknowledgment": "I have reviewed this bus conduct notice and transportation safety expectations with my student."
                    }
                  },
                  "es": {
                    "title": "Informe de Conducta en el Autobús Escolar",
                    "body": "El transporte escolar seguro depende de que cada pasajero siga las instrucciones de seguridad del conductor. Revise este aviso con su estudiante y firme abajo.",
                    "fields": {
                      "bus_route_number": "Número de autobús o ruta",
                      "incident_period": "Horario de la ruta",
                      "safety_infraction": "Preocupación principal de seguridad en el autobús",
                      "prior_driver_warnings": "¿Había dado el conductor advertencias previas o cambio de asiento?",
                      "driver_observations": "Descripción objetiva del conductor e intervenciones intentadas",
                      "guardian_acknowledgment": "He revisado este aviso de conducta y las expectativas de seguridad del autobús con mi estudiante."
                    }
                  }
                }""",
                new LocalizedFormCopy(
                        "School Bus Conduct Report",
                        "Safe school transportation depends on every rider following driver safety directions. Review this conduct notice with your student and sign below to confirm receipt.",
                        Map.of()),
                new LocalizedFormCopy(
                        "Informe de Conducta en el Autobús Escolar",
                        "El transporte escolar seguro depende de que cada pasajero siga las instrucciones de seguridad del conductor. Revise este aviso con su estudiante y firme abajo.",
                        Map.of())));

        map.put("restorative_reflection", new TemplatePreset(
                "restorative_reflection",
                "Restorative Reflection Sheet",
                "restorative_reflection_sheet",
                "general",
                "student",
                """
                [
                  { "key": "what_happened", "type": "text", "required": true },
                  { "key": "who_was_affected", "type": "text", "required": true },
                  { "key": "repair_commitment", "type": "text", "required": true },
                  { "key": "support_needed", "type": "select", "required": false, "options": ["Check-in with trusted adult", "Restorative peer conversation", "Counselor support", "Classroom cool-down strategy", "No additional support needed"] },
                  { "key": "student_commitment", "type": "attestation", "required": true }
                ]""",
                """
                {
                  "en": {
                    "title": "Student Restorative Reflection Sheet",
                    "body": "Take a calm moment to reflect on what happened, how others were affected, and what steps will help repair trust and move forward positively.",
                    "fields": {
                      "what_happened": "From your perspective, what happened?",
                      "who_was_affected": "Who was affected by this situation and how?",
                      "repair_commitment": "What can you do to make things right and prevent this next time?",
                      "support_needed": "What adult or school support would help you succeed?",
                      "student_commitment": "I completed this reflection honestly and agree to follow my next-steps plan."
                    }
                  },
                  "es": {
                    "title": "Hoja de Reflexión Restaurativa del Estudiante",
                    "body": "Toma un momento tranquilo para reflexionar sobre lo ocurrido, quién resultó afectado y qué pasos ayudarán a reparar la confianza.",
                    "fields": {
                      "what_happened": "Desde tu perspectiva, ¿qué ocurrió?",
                      "who_was_affected": "¿Quién resultó afectado por esta situación y cómo?",
                      "repair_commitment": "¿Qué puedes hacer para reparar el daño y evitarlo la próxima vez?",
                      "support_needed": "¿Qué apoyo escolar o de un adulto te ayudaría a tener éxito?",
                      "student_commitment": "Completé esta reflexión con honestidad y acepto seguir mi plan de próximos pasos."
                    }
                  }
                }""",
                new LocalizedFormCopy(
                        "Student Restorative Reflection Sheet",
                        "Take a calm moment to reflect on what happened, how others were affected, and what steps will help repair trust and move forward positively.",
                        Map.of()),
                new LocalizedFormCopy(
                        "Hoja de Reflexión Restaurativa del Estudiante",
                        "Toma un momento tranquilo para reflexionar sobre lo ocurrido, quién resultó afectado y qué pasos ayudarán a reparar la confianza.",
                        Map.of())));

        map.put("behavior_support_contract", new TemplatePreset(
                "behavior_support_contract",
                "Behavior Support Contract",
                "behavior_support_contract",
                "general",
                "both",
                """
                [
                  { "key": "target_behavior_goal", "type": "text", "required": true },
                  { "key": "daily_checkin_adult", "type": "text", "required": true },
                  { "key": "positive_reinforcement", "type": "text", "required": false },
                  { "key": "review_date", "type": "date", "required": true },
                  { "key": "family_school_partnership", "type": "attestation", "required": true }
                ]""",
                """
                {
                  "en": {
                    "title": "Student Behavior Support Contract",
                    "body": "This collaborative agreement outlines clear daily behavior goals, adult check-in supports, and a scheduled progress check-in between student, family, and school staff.",
                    "fields": {
                      "target_behavior_goal": "Primary behavior goal and expected replacement skill",
                      "daily_checkin_adult": "Assigned check-in / check-out adult mentor",
                      "positive_reinforcement": "Positive recognition or milestone incentive (optional)",
                      "review_date": "Scheduled progress review date",
                      "family_school_partnership": "We agree to work together to support this student behavior plan and review progress on the scheduled date."
                    }
                  },
                  "es": {
                    "title": "Contrato de Apoyo Conductual del Estudiante",
                    "body": "Este acuerdo colaborativo describe metas conductuales diarias claras, apoyos de seguimiento con un adulto y una fecha de revisión de progreso.",
                    "fields": {
                      "target_behavior_goal": "Meta conductual principal y habilidad positiva esperada",
                      "daily_checkin_adult": "Adulto mentor asignado para seguimiento diario",
                      "positive_reinforcement": "Reconocimiento positivo o incentivo por logro (opcional)",
                      "review_date": "Fecha programada de revisión de progreso",
                      "family_school_partnership": "Acordamos trabajar juntos para apoyar este plan conductual y revisar el progreso en la fecha programada."
                    }
                  }
                }""",
                new LocalizedFormCopy(
                        "Student Behavior Support Contract",
                        "This collaborative agreement outlines clear daily behavior goals, adult check-in supports, and a scheduled progress check-in between student, family, and school staff.",
                        Map.of()),
                new LocalizedFormCopy(
                        "Contrato de Apoyo Conductual del Estudiante",
                        "Este acuerdo colaborativo describe metas conductuales diarias claras, apoyos de seguimiento con un adulto y una fecha de revisión de progreso.",
                        Map.of())));

        map.put("iep_parent_input", new TemplatePreset(
                "iep_parent_input",
                "IEP Parent Input & Priorities",
                "iep_parent_input_priorities",
                "general",
                "guardian",
                """
                [
                  { "key": "student_strengths", "type": "text", "required": true },
                  { "key": "parent_concerns", "type": "text", "required": true },
                  { "key": "goals_for_year", "type": "text", "required": true },
                  { "key": "home_supports", "type": "text", "required": false },
                  { "key": "interpreter_needed", "type": "yes_no", "required": true },
                  { "key": "parent_attestation", "type": "attestation", "required": true }
                ]""",
                """
                {
                  "en": {
                    "title": "IEP Parent Input & Priorities",
                    "body": "Share your perspective on your student's strengths, learning priorities, and goals before our upcoming IEP team meeting so your input is reflected in the plan.",
                    "fields": {
                      "student_strengths": "Student strengths, interests, and what helps them thrive",
                      "parent_concerns": "Parent / guardian concerns for enhancing your student's education",
                      "goals_for_year": "Top academic, functional, or social-emotional priorities for this year",
                      "home_supports": "Strategies or routines that work well at home (optional)",
                      "interpreter_needed": "Do you need an interpreter or translated materials for the IEP meeting?",
                      "parent_attestation": "I submit this parent input to be considered by the IEP team and included in the educational record."
                    }
                  },
                  "es": {
                    "title": "Aportes y Prioridades de los Padres para el IEP",
                    "body": "Comparta su perspectiva sobre las fortalezas, prioridades de aprendizaje y metas de su estudiante antes de la próxima reunión del equipo del IEP.",
                    "fields": {
                      "student_strengths": "Fortalezas e intereses del estudiante y lo que le ayuda a prosperar",
                      "parent_concerns": "Inquietudes de los padres o tutores para fortalecer la educación del estudiante",
                      "goals_for_year": "Principales prioridades académicas, funcionales o socioemocionales para este año",
                      "home_supports": "Estrategias o rutinas que funcionan bien en casa (opcional)",
                      "interpreter_needed": "¿Necesita un intérprete o materiales traducidos para la reunión del IEP?",
                      "parent_attestation": "Envío estos aportes para que sean considerados por el equipo del IEP e incluidos en el expediente educativo."
                    }
                  }
                }""",
                new LocalizedFormCopy(
                        "IEP Parent Input & Priorities",
                        "Share your perspective on your student's strengths, learning priorities, and goals before our upcoming IEP team meeting so your input is reflected in the plan.",
                        Map.of()),
                new LocalizedFormCopy(
                        "Aportes y Prioridades de los Padres para el IEP",
                        "Comparta su perspectiva sobre las fortalezas, prioridades de aprendizaje y metas de su estudiante antes de la próxima reunión del equipo del IEP.",
                        Map.of())));

        map.put("eval_consent_packet", new TemplatePreset(
                "eval_consent_packet",
                "Special Ed Evaluation Consent",
                "sped_evaluation_consent",
                "general",
                "guardian",
                """
                [
                  { "key": "evaluation_type", "type": "select", "required": true, "options": ["Initial Full & Individual Evaluation (FIE)", "Three-Year Re-Evaluation", "Targeted Speech / OT / PT Evaluation"] },
                  { "key": "proposed_assessments", "type": "text", "required": true },
                  { "key": "safeguards_received", "type": "yes_no", "required": true },
                  { "key": "consent_decision", "type": "select", "required": true, "options": ["I give consent to evaluate", "I decline consent to evaluate"] },
                  { "key": "guardian_attestation", "type": "attestation", "required": true }
                ]""",
                """
                {
                  "en": {
                    "title": "Special Education Evaluation Consent",
                    "body": "The district requests your written consent to conduct the proposed special education evaluation described below. Consent is voluntary and may be revoked in writing at any time prior to completion.",
                    "fields": {
                      "evaluation_type": "Type of special education evaluation proposed",
                      "proposed_assessments": "Proposed assessment areas, observations, and review procedures",
                      "safeguards_received": "Have you received a copy of the Procedural Safeguards Notice in your preferred language?",
                      "consent_decision": "Parental consent decision",
                      "guardian_attestation": "I understand my rights under IDEA procedural safeguards and confirm my evaluation consent decision above."
                    }
                  },
                  "es": {
                    "title": "Consentimiento para Evaluación de Educación Especial",
                    "body": "El distrito solicita su consentimiento por escrito para realizar la evaluación de educación especial propuesta a continuación. El consentimiento es voluntario y puede revocarse por escrito.",
                    "fields": {
                      "evaluation_type": "Tipo de evaluación de educación especial propuesta",
                      "proposed_assessments": "Áreas de evaluación, observaciones y procedimientos propuestos",
                      "safeguards_received": "¿Ha recibido una copia del Aviso de Garantías Procesales en su idioma preferido?",
                      "consent_decision": "Decisión de consentimiento de los padres o tutores",
                      "guardian_attestation": "Entiendo mis derechos bajo las garantías procesales de IDEA y confirmo mi decisión sobre la evaluación."
                    }
                  }
                }""",
                new LocalizedFormCopy(
                        "Special Education Evaluation Consent",
                        "The district requests your written consent to conduct the proposed special education evaluation described below. Consent is voluntary and may be revoked in writing at any time prior to completion.",
                        Map.of()),
                new LocalizedFormCopy(
                        "Consentimiento para Evaluación de Educación Especial",
                        "El distrito solicita su consentimiento por escrito para realizar la evaluación de educación especial propuesta a continuación. El consentimiento es voluntario y puede revocarse por escrito.",
                        Map.of())));

        map.put("section_504_accommodations", new TemplatePreset(
                "section_504_accommodations",
                "Section 504 Plan Agreement",
                "section_504_plan_agreement",
                "general",
                "both",
                """
                [
                  { "key": "primary_accommodations", "type": "text", "required": true },
                  { "key": "testing_supports", "type": "text", "required": false },
                  { "key": "review_cycle", "type": "select", "required": true, "options": ["Annual review", "Mid-year check-in", "Grading-period check-in"] },
                  { "key": "family_agreement", "type": "attestation", "required": true }
                ]""",
                """
                {
                  "en": {
                    "title": "Section 504 Plan Agreement",
                    "body": "This agreement confirms the classroom accommodations, testing supports, and review schedule developed by the Section 504 team to ensure equal educational access.",
                    "fields": {
                      "primary_accommodations": "Primary classroom and instructional accommodations",
                      "testing_supports": "Classroom and standardized testing accommodations (optional)",
                      "review_cycle": "Scheduled Section 504 team review cycle",
                      "family_agreement": "I have reviewed this Section 504 plan and received notice of Section 504 parent and student rights."
                    }
                  },
                  "es": {
                    "title": "Acuerdo del Plan de la Sección 504",
                    "body": "Este acuerdo confirma las adaptaciones en el aula, los apoyos para exámenes y el calendario de revisión establecidos por el equipo de la Sección 504.",
                    "fields": {
                      "primary_accommodations": "Adaptaciones principales de instrucción y aula",
                      "testing_supports": "Apoyos y adaptaciones para exámenes escolares y estatales (opcional)",
                      "review_cycle": "Ciclo programado de revisión del plan de la Sección 504",
                      "family_agreement": "He revisado este plan de la Sección 504 y he recibido el aviso de derechos de padres y estudiantes."
                    }
                  }
                }""",
                new LocalizedFormCopy(
                        "Section 504 Plan Agreement",
                        "This agreement confirms the classroom accommodations, testing supports, and review schedule developed by the Section 504 team to ensure equal educational access.",
                        Map.of()),
                new LocalizedFormCopy(
                        "Acuerdo del Plan de la Sección 504",
                        "Este acuerdo confirma las adaptaciones en el aula, los apoyos para exámenes y el calendario de revisión establecidos por el equipo de la Sección 504.",
                        Map.of())));

        map.put("iep_meeting_excusal", new TemplatePreset(
                "iep_meeting_excusal",
                "IEP Team Member Excusal",
                "iep_team_member_excusal",
                "general",
                "guardian",
                """
                [
                  { "key": "excused_member_role", "type": "select", "required": true, "options": ["General Education Teacher", "School Psychologist", "Speech-Language Pathologist", "Occupational / Physical Therapist", "District Representative"] },
                  { "key": "curriculum_area_discussed", "type": "yes_no", "required": true },
                  { "key": "written_input_provided", "type": "yes_no", "required": true },
                  { "key": "excusal_consent", "type": "attestation", "required": true }
                ]""",
                """
                {
                  "en": {
                    "title": "IEP Team Member Excusal Agreement",
                    "body": "Under IDEA (34 CFR 300.321), a required IEP team member may be excused from attending all or part of an IEP meeting only with written agreement between the parent/guardian and the school district.",
                    "fields": {
                      "excused_member_role": "Required IEP team member role requested for excusal",
                      "curriculum_area_discussed": "Will this team member's curriculum or related service area be modified or discussed?",
                      "written_input_provided": "Has the team member submitted written input to the family and IEP team prior to the meeting?",
                      "excusal_consent": "I agree in writing to excuse the IEP team member listed above from attending this meeting."
                    }
                  },
                  "es": {
                    "title": "Acuerdo de Excusa de Miembro del Equipo del IEP",
                    "body": "Conforme a IDEA (34 CFR 300.321), un miembro requerido del equipo del IEP solo puede ser excusado de asistir con el acuerdo por escrito entre los padres o tutores y el distrito escolar.",
                    "fields": {
                      "excused_member_role": "Rol del miembro requerido del equipo del IEP para el cual se solicita excusa",
                      "curriculum_area_discussed": "¿Se modificará o discutirá el área curricular o de servicios relacionados de este miembro?",
                      "written_input_provided": "¿El miembro del equipo entregó aportes por escrito a la familia y al equipo del IEP antes de la reunión?",
                      "excusal_consent": "Acepto por escrito excusar al miembro del equipo del IEP indicado arriba de asistir a esta reunión."
                    }
                  }
                }""",
                new LocalizedFormCopy(
                        "IEP Team Member Excusal Agreement",
                        "Under IDEA (34 CFR 300.321), a required IEP team member may be excused from attending all or part of an IEP meeting only with written agreement between the parent/guardian and the school district.",
                        Map.of()),
                new LocalizedFormCopy(
                        "Acuerdo de Excusa de Miembro del Equipo del IEP",
                        "Conforme a IDEA (34 CFR 300.321), un miembro requerido del equipo del IEP solo puede ser excusado de asistir con el acuerdo por escrito entre los padres o tutores y el distrito escolar.",
                        Map.of())));

        return java.util.Collections.unmodifiableMap(map);
    }

    /** Selectable active student option for single-student assignment targeting. */
    public record StudentChoice(long id, String sisId, String displayName, String gradeLevel, String schoolName) {}

    private final TenantPoolManager pools;
    private final DigitalFormAccessService accessService;
    private final DigitalFormTemplateService templateService;
    private final DigitalFormAssignmentService assignmentService;
    private final DigitalFormReminderService reminderService;

    @Autowired
    public StaffFormsController(
            TenantPoolManager pools,
            DigitalFormAccessService accessService,
            DigitalFormTemplateService templateService,
            DigitalFormAssignmentService assignmentService,
            ObjectProvider<DigitalFormReminderService> reminderServiceProvider) {
        this(
                pools,
                accessService,
                templateService,
                assignmentService,
                reminderServiceProvider != null ? reminderServiceProvider.getIfAvailable() : null);
    }

    public StaffFormsController(
            TenantPoolManager pools,
            DigitalFormAccessService accessService,
            DigitalFormTemplateService templateService,
            DigitalFormAssignmentService assignmentService,
            DigitalFormReminderService reminderService) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.templateService = Objects.requireNonNull(templateService, "templateService");
        this.assignmentService = Objects.requireNonNull(assignmentService, "assignmentService");
        this.reminderService = reminderService;
    }

    // ---- Overview: Templates & Assignments (/forms) --------------------------------------------------------

    @GetMapping("/forms")
    @AuditsStudentAccess(action = "viewed_digital_forms")
    public String index(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "status", defaultValue = "all") String status,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        FormsWorkspaceAccess workspace = requireAnyFormsAccess(ds, actor);
        Long cleanSchoolId = schoolId != null && schoolId > 0 ? schoolId : null;
        if (cleanSchoolId != null
                && !workspace.canTrackSchool(cleanSchoolId)
                && !workspace.canManageSchool(cleanSchoolId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to view forms for this school.");
        }

        String normalizedStatus = normalizeAssignmentStatusFilter(status);
        String serviceStatus = "all".equals(normalizedStatus) ? null : normalizedStatus;

        List<SchoolOption> schools;
        List<FormTemplate> templates;
        List<FormAssignment> assignments;
        List<FormAssignment> allAssignments;
        try {
            schools = assignmentService.listTargetableSchools(ds, actor);
            templates = templateService.listTemplates(ds, actor, cleanSchoolId, false);
            allAssignments = assignmentService.listAssignments(ds, actor, cleanSchoolId, null);
            assignments = serviceStatus == null
                    ? allAssignments
                    : assignmentService.listAssignments(ds, actor, cleanSchoolId, serviceStatus);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }

        long activeTemplateCount = templates.stream().filter(FormTemplate::active).count();
        long publishedCount = allAssignments.stream().filter(FormAssignment::isPublished).count();
        long draftCount = allAssignments.stream().filter(a -> "draft".equalsIgnoreCase(a.status())).count();
        long closedCount = allAssignments.stream().filter(a -> "closed".equalsIgnoreCase(a.status())).count();

        populateShellAttributes(model, tenant, schools, cleanSchoolId, workspace, request);
        model.addAttribute("templates", templates);
        model.addAttribute("assignments", assignments);
        model.addAttribute("selectedStatus", normalizedStatus);
        model.addAttribute("activeTemplateCount", activeTemplateCount);
        model.addAttribute("publishedCount", publishedCount);
        model.addAttribute("draftCount", draftCount);
        model.addAttribute("closedCount", closedCount);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "forms/index";
    }

    // ---- Template Builder (/forms/templates/new, /forms/templates/{id}/edit, POST /forms/templates) --------

    @GetMapping("/forms/templates/new")
    @AuditsStudentAccess(action = "opened_digital_form_template_editor")
    public String newTemplatePage(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "preset", required = false) String presetKey,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        FormsWorkspaceAccess workspace = requireManageWorkspace(ds, actor);
        Long cleanSchoolId = schoolId != null && schoolId > 0 ? schoolId : null;
        if (cleanSchoolId != null && !workspace.canManageSchool(cleanSchoolId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to manage forms for this school.");
        }

        List<SchoolOption> manageableSchools = manageableSchools(ds, actor, workspace);
        Long defaultSelectedSchool = cleanSchoolId != null
                ? cleanSchoolId
                : (!workspace.districtWideManage() && !manageableSchools.isEmpty()
                        ? manageableSchools.getFirst().id()
                        : null);

        List<FeeCatalogOption> feeOptions;
        try {
            feeOptions = templateService.listLinkableFeeCatalogItems(ds, actor, defaultSelectedSchool);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }

        TemplatePreset chosenPreset = presetKey == null ? null : STARTER_PRESETS.get(presetKey.trim().toLowerCase(Locale.ROOT));

        populateShellAttributes(model, tenant, manageableSchools, defaultSelectedSchool, workspace, request);
        model.addAttribute("editingTemplate", null);
        model.addAttribute("starterPresets", List.copyOf(STARTER_PRESETS.values()));
        model.addAttribute("activePresetKey", chosenPreset != null ? chosenPreset.key() : "");
        model.addAttribute("presetTemplateKey", chosenPreset != null ? chosenPreset.templateKey() : "");
        model.addAttribute("presetCategory", chosenPreset != null ? chosenPreset.category() : "field_trip");
        model.addAttribute("presetAudience", chosenPreset != null ? chosenPreset.signerAudience() : "guardian");
        model.addAttribute("feeOptions", feeOptions);
        model.addAttribute("fieldsSchemaJson", chosenPreset != null ? chosenPreset.fieldsSchemaJson() : STARTER_FIELDS_SCHEMA_JSON);
        model.addAttribute("labelsJson", chosenPreset != null ? chosenPreset.labelsJson() : STARTER_LABELS_JSON);
        model.addAttribute("copyEn", chosenPreset != null ? chosenPreset.copyEn() : new LocalizedFormCopy("", "", Map.of()));
        model.addAttribute("copyEs", chosenPreset != null ? chosenPreset.copyEs() : new LocalizedFormCopy("", "", Map.of()));
        model.addAttribute("copyAr", new LocalizedFormCopy("", "", Map.of()));
        model.addAttribute("copyBn", new LocalizedFormCopy("", "", Map.of()));
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "forms/template_editor";
    }

    @GetMapping("/forms/templates/{id}/edit")
    @AuditsStudentAccess(action = "opened_digital_form_template_editor")
    public String editTemplatePage(
            @PathVariable("id") long templateId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        FormsWorkspaceAccess workspace = requireManageWorkspace(ds, actor);
        FormTemplate template;
        List<FeeCatalogOption> feeOptions;
        try {
            template = templateService.findTemplate(ds, actor, templateId)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Form template not found."));
            accessService.requireManage(ds, actor, template.schoolId());
            feeOptions = templateService.listLinkableFeeCatalogItems(ds, actor, template.schoolId());
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }

        List<SchoolOption> manageableSchools = manageableSchools(ds, actor, workspace);
        populateShellAttributes(model, tenant, manageableSchools, template.schoolId(), workspace, request);
        model.addAttribute("editingTemplate", template);
        model.addAttribute("feeOptions", feeOptions);
        model.addAttribute("fieldsSchemaJson", template.fieldsSchemaJson());
        model.addAttribute("labelsJson", template.labelsJson());
        model.addAttribute("copyEn", copyOrEmpty(template.labelsByLanguage(), "en"));
        model.addAttribute("copyEs", copyOrEmpty(template.labelsByLanguage(), "es"));
        model.addAttribute("copyAr", copyOrEmpty(template.labelsByLanguage(), "ar"));
        model.addAttribute("copyBn", copyOrEmpty(template.labelsByLanguage(), "bn"));
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "forms/template_editor";
    }

    @PostMapping("/forms/templates")
    @AuditsStudentAccess(action = "saved_digital_form_template")
    public String saveTemplate(
            @RequestParam(name = "id", required = false) Long id,
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "templateKey", required = false) String templateKey,
            @RequestParam("category") String category,
            @RequestParam("signerAudience") String signerAudience,
            @RequestParam(name = "defaultFeeCatalogId", required = false) Long defaultFeeCatalogId,
            @RequestParam(name = "active", defaultValue = "true") boolean active,
            @RequestParam(name = "fieldsSchemaJson", required = false) String fieldsSchemaJson,
            @RequestParam(name = "labelsJson", required = false) String labelsJson,
            @RequestParam(name = "titleEn", required = false) String titleEn,
            @RequestParam(name = "bodyEn", required = false) String bodyEn,
            @RequestParam(name = "titleEs", required = false) String titleEs,
            @RequestParam(name = "bodyEs", required = false) String bodyEs,
            @RequestParam(name = "titleAr", required = false) String titleAr,
            @RequestParam(name = "bodyAr", required = false) String bodyAr,
            @RequestParam(name = "titleBn", required = false) String titleBn,
            @RequestParam(name = "bodyBn", required = false) String bodyBn,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        Long cleanSchoolId = schoolId != null && schoolId > 0 ? schoolId : null;
        Long cleanFeeId = defaultFeeCatalogId != null && defaultFeeCatalogId > 0 ? defaultFeeCatalogId : null;
        boolean isEdit = id != null && id > 0;

        try {
            if (!isEdit) {
                accessService.requireManage(ds, actor, cleanSchoolId);
            } else {
                requireManageWorkspace(ds, actor);
            }

            List<FormFieldDefinition> fields = parseFieldsOrThrow(fieldsSchemaJson);
            Map<String, LocalizedFormCopy> labels = parseAndMergeLabels(
                    labelsJson, titleEn, bodyEn, titleEs, bodyEs, titleAr, bodyAr, titleBn, bodyBn);

            if (isEdit) {
                FormTemplate updated = templateService.updateTemplate(
                        ds,
                        actor,
                        id,
                        new UpdateTemplateRequest(category, signerAudience, fields, labels, cleanFeeId, active));
                redirect.addAttribute(
                        "notice",
                        "Saved template \"" + updated.englishTitle() + "\" (v" + updated.versionNumber() + ").");
                return "redirect:/forms";
            } else {
                FormTemplate created = templateService.createTemplate(
                        ds,
                        actor,
                        new CreateTemplateRequest(
                                cleanSchoolId, templateKey, category, signerAudience, fields, labels, cleanFeeId));
                redirect.addAttribute(
                        "notice",
                        "Created template \"" + created.englishTitle() + "\" (" + created.templateKey() + ").");
                return "redirect:/forms";
            }
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (DataIntegrityViolationException e) {
            redirect.addAttribute("error", "A template with that key already exists.");
        } catch (IllegalArgumentException | IllegalStateException e) {
            redirect.addAttribute("error", e.getMessage());
        }

        if (isEdit) {
            return "redirect:/forms/templates/" + id + "/edit";
        }
        if (cleanSchoolId != null) {
            redirect.addAttribute("schoolId", cleanSchoolId);
        }
        return "redirect:/forms/templates/new";
    }

    // ---- Assignment Creation & Lifecycle (/forms/assignments/new, POST /forms/assignments, publish/close) ---

    @GetMapping("/forms/assignments/new")
    @AuditsStudentAccess(action = "opened_digital_form_assignment_creator")
    public String newAssignmentPage(
            @RequestParam(name = "templateId", required = false) Long templateId,
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        FormsWorkspaceAccess workspace = requireManageWorkspace(ds, actor);
        Long cleanSchoolId = schoolId != null && schoolId > 0 ? schoolId : null;
        if (cleanSchoolId != null && !workspace.canManageSchool(cleanSchoolId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to assign forms for this school.");
        }

        List<SchoolOption> manageableSchools = manageableSchools(ds, actor, workspace);
        Long selectedSchool = cleanSchoolId != null
                ? cleanSchoolId
                : (!manageableSchools.isEmpty() ? manageableSchools.getFirst().id() : null);

        List<FormTemplate> templates;
        List<SectionOption> sections;
        List<StudentGroupOption> groups;
        List<FeeCatalogOption> feeOptions;
        try {
            templates = templateService.listTemplates(ds, actor, cleanSchoolId, true);
            sections = assignmentService.listTargetableSections(ds, actor, cleanSchoolId);
            groups = assignmentService.listTargetableGroups(ds, actor);
            feeOptions = templateService.listLinkableFeeCatalogItems(ds, actor, cleanSchoolId);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }

        List<Long> allowedSchoolIds = manageableSchools.stream().map(SchoolOption::id).toList();
        List<String> gradeLevels = loadActiveGradeLevels(ds, allowedSchoolIds);
        List<StudentChoice> students = loadActiveStudents(ds, allowedSchoolIds);

        FormTemplate preselectedTemplate = null;
        if (templateId != null && templateId > 0) {
            for (FormTemplate t : templates) {
                if (t.id() == templateId) {
                    preselectedTemplate = t;
                    break;
                }
            }
        }

        populateShellAttributes(model, tenant, manageableSchools, selectedSchool, workspace, request);
        model.addAttribute("templates", templates);
        model.addAttribute("preselectedTemplate", preselectedTemplate);
        model.addAttribute("sections", sections);
        model.addAttribute("groups", groups);
        model.addAttribute("feeOptions", feeOptions);
        model.addAttribute("gradeLevels", gradeLevels);
        model.addAttribute("students", students);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "forms/assignment_new";
    }

    @PostMapping("/forms/assignments")
    @AuditsStudentAccess(action = "created_digital_form_assignment")
    public String createAssignment(
            @RequestParam("templateId") long templateId,
            @RequestParam(name = "title", required = false) String title,
            @RequestParam("targetScope") String targetScope,
            @RequestParam(name = "targetSchoolId", required = false) Long targetSchoolId,
            @RequestParam(name = "targetGradeLevel", required = false) String targetGradeLevel,
            @RequestParam(name = "targetSectionId", required = false) Long targetSectionId,
            @RequestParam(name = "targetGroupId", required = false) Long targetGroupId,
            @RequestParam(name = "targetStudentId", required = false) Long targetStudentId,
            @RequestParam(name = "targetStudentSisId", required = false) String targetStudentSisId,
            @RequestParam(name = "portalTargets", required = false) String portalTargets,
            @RequestParam(name = "feeCatalogId", required = false) Long feeCatalogId,
            @RequestParam(name = "autoAssessFee", defaultValue = "false") boolean autoAssessFee,
            @RequestParam(name = "dueOn", required = false) String dueOn,
            @RequestParam(name = "publishImmediately", defaultValue = "false") boolean publishImmediately,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        requireManageWorkspace(ds, actor);

        Long cleanSchoolId = targetSchoolId != null && targetSchoolId > 0 ? targetSchoolId : null;
        Long cleanSectionId = targetSectionId != null && targetSectionId > 0 ? targetSectionId : null;
        Long cleanGroupId = targetGroupId != null && targetGroupId > 0 ? targetGroupId : null;
        Long cleanStudentId = targetStudentId != null && targetStudentId > 0 ? targetStudentId : null;
        Long cleanFeeId = feeCatalogId != null && feeCatalogId > 0 ? feeCatalogId : null;

        try {
            if ("student".equalsIgnoreCase(targetScope) && cleanStudentId == null) {
                cleanStudentId = resolveStudentIdBySisId(ds, targetStudentSisId);
            }
            LocalDate parsedDueOn = parseOptionalDate(dueOn);

            FormAssignment created = assignmentService.createAssignment(
                    ds,
                    actor,
                    new CreateAssignmentRequest(
                            templateId,
                            null,
                            blankToNull(title),
                            targetScope,
                            cleanSchoolId,
                            blankToNull(targetGradeLevel),
                            cleanSectionId,
                            cleanGroupId,
                            cleanStudentId,
                            blankToNull(portalTargets),
                            cleanFeeId,
                            autoAssessFee && cleanFeeId != null,
                            parsedDueOn,
                            publishImmediately));
            redirect.addAttribute(
                    "notice",
                    publishImmediately
                            ? "Published \"" + created.title() + "\" to the portal."
                            : "Saved draft assignment \"" + created.title() + "\".");
            return "redirect:/forms/assignments/" + created.id() + "/tracker";
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException | IllegalStateException | DataIntegrityViolationException e) {
            redirect.addAttribute("error", e.getMessage());
            if (templateId > 0) {
                redirect.addAttribute("templateId", templateId);
            }
            if (cleanSchoolId != null) {
                redirect.addAttribute("schoolId", cleanSchoolId);
            }
            return "redirect:/forms/assignments/new";
        }
    }

    @PostMapping("/forms/assignments/{id}/publish")
    @AuditsStudentAccess(action = "published_digital_form_assignment")
    public String publishAssignment(
            @PathVariable("id") long assignmentId,
            @RequestParam(name = "returnTo", defaultValue = "tracker") String returnTo,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        requireManageWorkspace(ds, actor);

        try {
            FormAssignment published = assignmentService.publishAssignment(ds, actor, assignmentId);
            redirect.addAttribute("notice", "Published \"" + published.title() + "\" to portals.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            if (e.getMessage() != null && e.getMessage().contains("not found")) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
            }
            redirect.addAttribute("error", e.getMessage());
        } catch (IllegalStateException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "index".equals(returnTo)
                ? "redirect:/forms"
                : "redirect:/forms/assignments/" + assignmentId + "/tracker";
    }

    @PostMapping("/forms/assignments/{id}/close")
    @AuditsStudentAccess(action = "closed_digital_form_assignment")
    public String closeAssignment(
            @PathVariable("id") long assignmentId,
            @RequestParam(name = "returnTo", defaultValue = "tracker") String returnTo,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        requireManageWorkspace(ds, actor);

        try {
            FormAssignment closed = assignmentService.closeAssignment(ds, actor, assignmentId);
            redirect.addAttribute("notice", "Closed \"" + closed.title() + "\" to new signatures.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            if (e.getMessage() != null && e.getMessage().contains("not found")) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
            }
            redirect.addAttribute("error", e.getMessage());
        } catch (IllegalStateException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "index".equals(returnTo)
                ? "redirect:/forms"
                : "redirect:/forms/assignments/" + assignmentId + "/tracker";
    }

    // ---- Completion Tracker & 1-Click Reminders (/forms/assignments/{id}/tracker, remind-unsigned) ---------

    @GetMapping("/forms/assignments/{id}/tracker")
    @AuditsStudentAccess(action = "viewed_digital_form_tracker")
    public String trackerPage(
            @PathVariable("id") long assignmentId,
            @RequestParam(name = "status", defaultValue = "all") String status,
            @RequestParam(name = "q", required = false) String q,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        FormsWorkspaceAccess workspace = requireAnyFormsAccess(ds, actor);
        String normalizedStatus = normalizeTrackerStatusFilter(status);
        String serviceStatus = "all".equals(normalizedStatus) ? null : normalizedStatus;
        String cleanQuery = blankToNull(q);

        AssignmentTrackerView tracker;
        List<SchoolOption> schools;
        try {
            tracker = assignmentService.loadTracker(ds, actor, assignmentId, serviceStatus, cleanQuery);
            schools = assignmentService.listTargetableSchools(ds, actor);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        }

        FormAssignment assignment = tracker.assignment();
        boolean canManageAssignment = workspace.canManageSchool(assignment.targetSchoolId());
        boolean canRemindAssignment = canRemindFor(workspace, assignment) && reminderService != null;
        int unsignedCount = tracker.pendingCount() + tracker.overdueCount();
        int completionPct = completionPercent(tracker.signedCount(), tracker.totalTargeted());

        populateShellAttributes(model, tenant, schools, assignment.targetSchoolId(), workspace, request);
        model.addAttribute("tracker", tracker);
        model.addAttribute("selectedStatus", normalizedStatus);
        model.addAttribute("query", cleanQuery != null ? cleanQuery : "");
        model.addAttribute("canManageAssignment", canManageAssignment);
        model.addAttribute("canRemindAssignment", canRemindAssignment);
        model.addAttribute("unsignedCount", unsignedCount);
        model.addAttribute("completionPct", completionPct);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "forms/tracker";
    }

    @PostMapping("/forms/assignments/{id}/remind-unsigned")
    @AuditsStudentAccess(action = "queued_digital_form_reminders")
    public String remindUnsigned(
            @PathVariable("id") long assignmentId,
            @RequestParam(name = "channels", required = false) List<String> channels,
            @RequestParam(name = "customMessage", required = false) String customMessage,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        try {
            FormAssignment assignment = assignmentService.loadAssignmentUnchecked(ds, assignmentId)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Form assignment not found."));
            accessService.requireRemind(ds, actor, assignment.targetSchoolId());

            if (reminderService == null) {
                redirect.addAttribute(
                        "error", "Outreach reminders are not enabled for this environment.");
                return "redirect:/forms/assignments/" + assignmentId + "/tracker";
            }

            ReminderQueueResult result = reminderService.queueUnsignedReminders(
                    ds, actor, new ReminderQueueRequest(assignmentId, channels, blankToNull(customMessage)));

            if (result.unsignedStudentCount() == 0) {
                redirect.addAttribute("notice", "Every targeted student has already signed this form.");
            } else {
                StringBuilder msg = new StringBuilder();
                msg.append("Queued ").append(result.queuedDeliveries())
                        .append(" reminder delivery(ies) for ")
                        .append(result.unsignedStudentCount()).append(" unsigned student(s).");
                if (result.adultSuppressedStudentCount() > 0) {
                    msg.append(" ")
                            .append(result.adultSuppressedStudentCount())
                            .append(" adult student(s) suppressed per FERPA Age-18 rules.");
                }
                if (result.suppressedOptOutCount() > 0 || result.suppressedQuietHoursCount() > 0) {
                    msg.append(" Suppressed: ")
                            .append(result.suppressedOptOutCount()).append(" opt-out, ")
                            .append(result.suppressedQuietHoursCount()).append(" quiet hours.");
                }
                redirect.addAttribute("notice", msg.toString());
            }
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException | IllegalStateException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/forms/assignments/" + assignmentId + "/tracker";
    }

    // ---- Shared Authorization, Data & Formatting Helpers ---------------------------------------------------

    private FormsWorkspaceAccess requireAnyFormsAccess(DataSource ds, long actor) {
        FormsWorkspaceAccess workspace = accessService.workspaceAccessFor(ds, actor);
        if (!workspace.hasAnyFormsAccess()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to access Digital Forms.");
        }
        return workspace;
    }

    private FormsWorkspaceAccess requireManageWorkspace(DataSource ds, long actor) {
        FormsWorkspaceAccess workspace = accessService.workspaceAccessFor(ds, actor);
        if (!workspace.canManage()) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN, "Not authorized to create or edit digital forms.");
        }
        return workspace;
    }

    private List<SchoolOption> manageableSchools(
            DataSource ds, long actor, FormsWorkspaceAccess workspace) {
        return assignmentService.listTargetableSchools(ds, actor).stream()
                .filter(sc -> workspace.canManageSchool(sc.id()))
                .toList();
    }

    private static boolean canRemindFor(FormsWorkspaceAccess workspace, FormAssignment assignment) {
        if (!workspace.canRemind() || !assignment.isPublished()) {
            return false;
        }
        if (assignment.targetSchoolId() != null) {
            return workspace.canRemindSchool(assignment.targetSchoolId());
        }
        return workspace.districtWideRemind() || !workspace.remindSchoolIds().isEmpty();
    }

    private static List<FormFieldDefinition> parseFieldsOrThrow(String fieldsSchemaJson) {
        String clean = blankToNull(fieldsSchemaJson);
        if (clean == null) {
            throw new IllegalArgumentException("At least one form field definition is required.");
        }
        try {
            return DigitalFormTemplateService.parseFieldsSchema(clean);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Fields schema JSON is invalid: " + e.getMessage(), e);
        }
    }

    private static Map<String, LocalizedFormCopy> parseAndMergeLabels(
            String labelsJson,
            String titleEn,
            String bodyEn,
            String titleEs,
            String bodyEs,
            String titleAr,
            String bodyAr,
            String titleBn,
            String bodyBn) {
        Map<String, LocalizedFormCopy> parsed = new LinkedHashMap<>();
        String clean = blankToNull(labelsJson);
        if (clean != null) {
            try {
                parsed.putAll(DigitalFormTemplateService.parseLabelsJson(clean));
            } catch (RuntimeException e) {
                throw new IllegalArgumentException("Multilingual labels JSON is invalid: " + e.getMessage(), e);
            }
        }
        mergeFallbackCopy(parsed, "en", titleEn, bodyEn);
        mergeFallbackCopy(parsed, "es", titleEs, bodyEs);
        mergeFallbackCopy(parsed, "ar", titleAr, bodyAr);
        mergeFallbackCopy(parsed, "bn", titleBn, bodyBn);
        return parsed;
    }

    private static void mergeFallbackCopy(
            Map<String, LocalizedFormCopy> target, String lang, String title, String body) {
        String cleanTitle = title == null ? "" : title.trim();
        String cleanBody = body == null ? "" : body.trim();
        LocalizedFormCopy existing = target.get(lang);
        if (existing == null) {
            if ("en".equals(lang) || !cleanTitle.isEmpty() || !cleanBody.isEmpty()) {
                target.put(lang, new LocalizedFormCopy(cleanTitle, cleanBody, Map.of()));
            }
            return;
        }
        String resolvedTitle = (existing.title() != null && !existing.title().isBlank())
                ? existing.title()
                : cleanTitle;
        String resolvedBody = (existing.body() != null && !existing.body().isBlank())
                ? existing.body()
                : cleanBody;
        target.put(lang, new LocalizedFormCopy(resolvedTitle, resolvedBody, existing.fieldLabels()));
    }

    private static LocalizedFormCopy copyOrEmpty(Map<String, LocalizedFormCopy> map, String lang) {
        if (map == null) {
            return new LocalizedFormCopy("", "", Map.of());
        }
        LocalizedFormCopy found = map.get(lang);
        return found != null ? found : new LocalizedFormCopy("", "", Map.of());
    }

    private static List<String> loadActiveGradeLevels(DataSource ds, List<Long> schoolIds) {
        if (schoolIds.isEmpty()) {
            return List.of();
        }
        String placeholders = String.join(", ", schoolIds.stream().map(id -> "?").toList());
        return JdbcClient.create(ds)
                .sql("SELECT DISTINCT grade_level FROM dbo.students "
                        + "WHERE status COLLATE DATABASE_DEFAULT = N'active' "
                        + "AND grade_level IS NOT NULL AND LEN(LTRIM(RTRIM(grade_level))) > 0 "
                        + "AND school_id IN (" + placeholders + ") "
                        + "ORDER BY grade_level ASC")
                .params(schoolIds)
                .query(String.class)
                .list();
    }

    private static List<StudentChoice> loadActiveStudents(DataSource ds, List<Long> schoolIds) {
        if (schoolIds.isEmpty()) {
            return List.of();
        }
        String placeholders = String.join(", ", schoolIds.stream().map(id -> "?").toList());
        return JdbcClient.create(ds)
                .sql("SELECT TOP (250) st.id, st.sis_id, st.first_name, st.last_name, "
                        + "COALESCE(st.grade_level, N'') AS grade_level, COALESCE(sc.name, N'') AS school_name "
                        + "FROM dbo.students AS st "
                        + "LEFT JOIN dbo.schools AS sc ON sc.id = st.school_id "
                        + "WHERE st.status COLLATE DATABASE_DEFAULT = N'active' "
                        + "AND st.school_id IN (" + placeholders + ") "
                        + "ORDER BY st.last_name ASC, st.first_name ASC, st.id ASC")
                .params(schoolIds)
                .query((rs, n) -> new StudentChoice(
                        rs.getLong("id"),
                        rs.getString("sis_id"),
                        rs.getString("last_name") + ", " + rs.getString("first_name"),
                        rs.getString("grade_level"),
                        rs.getString("school_name")))
                .list();
    }

    private static Long resolveStudentIdBySisId(DataSource ds, String rawSisId) {
        String cleanSis = blankToNull(rawSisId);
        if (cleanSis == null) {
            throw new IllegalArgumentException("Choose a student or enter a Student ID.");
        }
        return JdbcClient.create(ds)
                .sql("""
                        SELECT TOP (1) id
                        FROM dbo.students
                        WHERE sis_id COLLATE DATABASE_DEFAULT = ?
                          AND status COLLATE DATABASE_DEFAULT = N'active'
                        ORDER BY id ASC
                        """)
                .param(cleanSis)
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException(
                        "No active student matched Student ID " + cleanSis + "."));
    }

    private static LocalDate parseOptionalDate(String raw) {
        String clean = blankToNull(raw);
        if (clean == null) {
            return null;
        }
        try {
            return LocalDate.parse(clean);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("Due date must use YYYY-MM-DD format.");
        }
    }

    private void populateShellAttributes(
            Model model,
            TenantDescriptor tenant,
            List<SchoolOption> visibleSchools,
            Long selectedSchoolId,
            FormsWorkspaceAccess workspace,
            HttpServletRequest request) {
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", schoolNameFor(visibleSchools, selectedSchoolId));
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("schools", visibleSchools);
        model.addAttribute("selectedSchoolId", selectedSchoolId);
        model.addAttribute("workspace", workspace);
    }

    static String schoolNameFor(List<SchoolOption> schools, Long selectedSchoolId) {
        if (selectedSchoolId != null) {
            for (SchoolOption sc : schools) {
                if (sc.id() == selectedSchoolId) {
                    return sc.name();
                }
            }
        }
        return schools.size() == 1 ? schools.getFirst().name() : "All assigned schools";
    }

    static long requireActor(HttpServletRequest request) {
        var auth = TemplateSecurity.currentUser();
        if (auth != null && auth.userId() > 0) {
            return auth.userId();
        }
        if (request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE) instanceof Number id && id.longValue() > 0) {
            return id.longValue();
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to continue.");
    }

    static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
    }

    static String requestPath(HttpServletRequest request) {
        String q = request.getQueryString();
        return q == null || q.isEmpty() ? request.getRequestURI() : request.getRequestURI() + "?" + q;
    }

    private static String blankToNull(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String normalizeAssignmentStatusFilter(String raw) {
        if (raw == null || raw.isBlank()) {
            return "all";
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "draft" -> "draft";
            case "published" -> "published";
            case "closed" -> "closed";
            default -> "all";
        };
    }

    private static String normalizeTrackerStatusFilter(String raw) {
        if (raw == null || raw.isBlank()) {
            return "all";
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case DigitalFormModels.COMPLETION_SIGNED -> DigitalFormModels.COMPLETION_SIGNED;
            case DigitalFormModels.COMPLETION_PENDING -> DigitalFormModels.COMPLETION_PENDING;
            case DigitalFormModels.COMPLETION_OVERDUE -> DigitalFormModels.COMPLETION_OVERDUE;
            default -> "all";
        };
    }

    // ---- JTE Display Helpers (immutable, zero logic inside templates) --------------------------------------

    public static String formatTimestamp(Instant instant) {
        if (instant == null) {
            return "—";
        }
        return TIMESTAMP_FMT.format(instant.atZone(SchedulingClock.districtZone()));
    }

    public static String formatDate(LocalDate date) {
        if (date == null) {
            return "No due date";
        }
        return DATE_FMT.format(date);
    }

    public static String formatMoney(BigDecimal amount) {
        if (amount == null) {
            return "$0.00";
        }
        return "$" + amount.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    public static String categoryLabel(String category) {
        if (category == null) {
            return "General";
        }
        return switch (category.toLowerCase(Locale.ROOT)) {
            case "handbook" -> "Handbook";
            case "aup" -> "Acceptable Use (AUP)";
            case "photo_release" -> "Photo Release";
            case "field_trip" -> "Field Trip";
            case "athletic" -> "Athletic";
            default -> "General";
        };
    }

    public static String audienceLabel(String signerAudience) {
        if (signerAudience == null) {
            return "Guardian";
        }
        return switch (signerAudience.toLowerCase(Locale.ROOT)) {
            case "student" -> "Student";
            case "both" -> "Guardian + Student";
            default -> "Guardian";
        };
    }

    public static String portalTargetsLabel(String portalTargets) {
        if (portalTargets == null) {
            return "Family Portal";
        }
        return switch (portalTargets.toLowerCase(Locale.ROOT)) {
            case "student" -> "Student Portal";
            case "both" -> "Family + Student Portals";
            default -> "Family Portal";
        };
    }

    public static String statusLabel(String status) {
        if (status == null) {
            return "Draft";
        }
        return switch (status.toLowerCase(Locale.ROOT)) {
            case "published" -> "Published";
            case "closed" -> "Closed";
            default -> "Draft";
        };
    }

    public static String scopeSummary(FormAssignment a) {
        if (a == null) {
            return "—";
        }
        return switch (a.targetScope()) {
            case "school" -> a.targetSchoolName() != null ? "School · " + a.targetSchoolName() : "School";
            case "grade" -> {
                String g = "Grade " + (a.targetGradeLevel() != null ? a.targetGradeLevel() : "");
                yield a.targetSchoolName() != null ? g + " · " + a.targetSchoolName() : g + " (District)";
            }
            case "section" -> a.targetSectionLabel() != null ? "Section · " + a.targetSectionLabel() : "Section";
            case "group" -> a.targetGroupName() != null ? "Group · " + a.targetGroupName() : "Student group";
            case "student" -> "Individual student";
            default -> a.targetScope();
        };
    }

    public static int completionPercent(int signedCount, int totalTargeted) {
        if (totalTargeted <= 0) {
            return 0;
        }
        return Math.min(100, Math.max(0, Math.round((signedCount * 100.0f) / totalTargeted)));
    }

    public static List<String> languageSummary(FormTemplate t) {
        if (t == null || t.labelsByLanguage() == null || t.labelsByLanguage().isEmpty()) {
            return List.of("EN");
        }
        List<String> langs = new ArrayList<>();
        for (String code : List.of("en", "es", "ar", "bn")) {
            LocalizedFormCopy c = t.labelsByLanguage().get(code);
            if (c != null && ((c.title() != null && !c.title().isBlank())
                    || (c.body() != null && !c.body().isBlank())
                    || !c.fieldLabels().isEmpty())) {
                langs.add(code.toUpperCase(Locale.ROOT));
            }
        }
        return langs.isEmpty() ? List.of("EN") : List.copyOf(langs);
    }
}
