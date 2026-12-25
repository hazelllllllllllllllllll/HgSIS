package org.hydrogen.showcase;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Date;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Showcase Seeder Part 3: Forms, OLR Custom Forms, Behavior Redesign (V099), PA 394 Seclusion &amp;
 * Restraint (V068), PBIS / School Store / CICO (V091), MTSS Small Groups &amp; Data Sync Hub (V097),
 * Longitudinal Assessments (V058), Emergency Health Stock &amp; Clinical Notes (V070/V017),
 * Cafeteria Dietary &amp; Verification Extras (V026), SpEd Extras (V012/V069/V093), and
 * FERPA / Privacy / Vendor DPAs (V061/V072).
 *
 * <p>Strictly idempotent and safe against all append-only immutability triggers
 * ({@code THROW 51030}/{@code 51032}/{@code 52090}/{@code 52091}).
 */
public final class ShowcaseFormsBehaviorSupportSeeder {

    private static final Logger log = LoggerFactory.getLogger(ShowcaseFormsBehaviorSupportSeeder.class);

    private static final ZoneId DISTRICT_ZONE = ZoneId.of("America/Detroit");
    private static final LocalDate YEAR_START = LocalDate.of(2026, 8, 25);
    private static final String HIGH_SCHOOL = "Alder Ridge High School";
    private static final String ELEM_SCHOOL = "Cedar Creek Elementary";

    private static final String DEFAULT_KEK_VERSION = "kek-v1";
    private static final String COUNSELING_CONFORMANCE_KEK_LABEL =
            "hydrogen-conformance-only-counseling-confidential-notes-kek";
    private static final String COUNSELING_CRYPTO_PURPOSE = "counseling-confidential-notes";
    private static final String HEALTH_CONFORMANCE_KEK_LABEL =
            "hydrogen-conformance-only-health-clinical-notes-kek";
    private static final String HEALTH_CRYPTO_PURPOSE = "health-clinical-notes";
    private static final String SPED_CONFORMANCE_KEK_LABEL =
            "hydrogen-conformance-only-sped-clinical-notes-kek";
    private static final String SPED_CRYPTO_PURPOSE = "sped-clinical-notes";

    private static final byte ENVELOPE_FORMAT_V2 = 2;
    private static final int GCM_NONCE_BYTES = 12;
    private static final int GCM_TAG_BITS = 128;
    private static final SecureRandom SEED_CRYPTO_RANDOM = new SecureRandom();

    private ShowcaseFormsBehaviorSupportSeeder() {}

    record StudentRow(
            long id, long schoolId, String sisId, String firstName, String lastName, String gradeLevel) {
        String displayName() {
            return firstName + " " + lastName;
        }
    }

    record GuardianLinkRow(
            long guardianId,
            Long userId,
            String firstName,
            String lastName,
            long studentId,
            long schoolId,
            String sisId,
            String studentFirstName,
            String studentLastName,
            String gradeLevel) {
        String guardianFullName() {
            return firstName + " " + lastName;
        }

        String studentDisplayName() {
            return studentFirstName + " " + studentLastName;
        }
    }

    record SupportPlanRow(long id, long studentId, long schoolId, String planType, Long caseManagerUserId) {}

    record SeedContext(
            JdbcClient db,
            LocalDate today,
            Instant now,
            long yearId,
            long hsId,
            long elemId,
            String districtSlug,
            long adminId,
            long schoolAdminId,
            long registrarId,
            long teacherId,
            long nurseId,
            long cafeteriaId,
            long counselorId,
            long spedUserId,
            long parentUserId,
            List<Long> counselorUserIds,
            List<Long> staffUserIds,
            List<StudentRow> allStudents,
            List<StudentRow> hsStudents,
            List<StudentRow> elemStudents,
            List<StudentRow> k3Students,
            List<GuardianLinkRow> guardianLinks,
            Map<Long, String> schoolNames) {}

    /**
     * Populates District A with Forms, OLR Custom Forms, Behavior Redesign, PBIS/CICO, MTSS/Sync,
     * Assessments, Health Extras, Cafeteria Extras, SpEd Extras, and Privacy/FERPA showcase data.
     *
     * @param ds District A SQL Server DataSource
     */
    public static void seed(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        long startedAtMs = System.currentTimeMillis();
        JdbcClient db = JdbcClient.create(ds);
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        LocalDate today = LocalDate.now(DISTRICT_ZONE);

        SeedContext ctx = loadContext(db, today, now);
        if (ctx == null) {
            log.warn("ShowcaseFormsBehaviorSupportSeeder skipped: missing school year, schools, or active students");
            return;
        }

        Map<String, Long> templateIds = seedDigitalFormsAndOlr(ctx);
        seedBehaviorRedesignAndSeclusionRestraint(ctx, templateIds);
        seedPbisStoreAndCico(ctx);
        seedMtssGroupsSyncAndAssessments(ctx);
        seedHealthCafeteriaSpedAndPrivacy(ctx);

        long elapsedMs = System.currentTimeMillis() - startedAtMs;
        log.info(
                "ShowcaseFormsBehaviorSupportSeeder completed for {} ({} active students) in {} ms",
                ctx.districtSlug(),
                ctx.allStudents().size(),
                elapsedMs);
    }

    // ---- Context loading ---------------------------------------------------------------------------

    private static SeedContext loadContext(JdbcClient db, LocalDate today, Instant now) {
        Long yearId = db.sql("SELECT TOP (1) id FROM dbo.school_years WHERE is_current = 1 ORDER BY id DESC")
                .query(Long.class).optional().orElse(null);
        Long hsId = schoolId(db, HIGH_SCHOOL);
        Long elemId = schoolId(db, ELEM_SCHOOL);
        Long adminId = userId(db, "admin@a.test");
        if (yearId == null || hsId == null || adminId == null) {
            return null;
        }
        long resolvedElemId = elemId != null ? elemId : hsId;

        Map<Long, String> schoolNames = new LinkedHashMap<>();
        db.sql("SELECT id, name FROM dbo.schools WHERE active = 1")
                .query((rs, n) -> {
                    schoolNames.put(rs.getLong("id"), rs.getString("name"));
                    return null;
                }).list();

        List<StudentRow> allStudents = db.sql("""
                        SELECT id, school_id, sis_id, first_name, last_name, grade_level
                        FROM dbo.students
                        WHERE status = N'active'
                        ORDER BY id ASC
                        """)
                .query((rs, n) -> new StudentRow(
                        rs.getLong("id"),
                        rs.getLong("school_id"),
                        rs.getString("sis_id"),
                        rs.getString("first_name"),
                        rs.getString("last_name"),
                        rs.getString("grade_level")))
                .list();
        if (allStudents.isEmpty()) {
            return null;
        }

        List<StudentRow> hsStudents = new ArrayList<>();
        List<StudentRow> elemStudents = new ArrayList<>();
        List<StudentRow> k3Students = new ArrayList<>();
        for (StudentRow s : allStudents) {
            if (s.schoolId() == hsId) {
                hsStudents.add(s);
            } else if (s.schoolId() == resolvedElemId) {
                elemStudents.add(s);
            }
            String g = s.gradeLevel() == null ? "" : s.gradeLevel().trim().toUpperCase(Locale.ROOT);
            if ("K".equals(g) || "KG".equals(g) || "01".equals(g) || "1".equals(g)
                    || "02".equals(g) || "2".equals(g) || "03".equals(g) || "3".equals(g)) {
                k3Students.add(s);
            }
        }
        if (hsStudents.isEmpty()) {
            hsStudents = allStudents;
        }
        if (elemStudents.isEmpty()) {
            elemStudents = allStudents;
        }
        if (k3Students.isEmpty()) {
            k3Students = elemStudents;
        }

        List<GuardianLinkRow> guardianLinks = db.sql("""
                        SELECT g.id AS guardian_id, g.user_id, g.first_name, g.last_name,
                               sg.student_id, st.school_id, st.sis_id,
                               st.first_name AS student_first_name, st.last_name AS student_last_name,
                               st.grade_level
                        FROM dbo.guardians g
                        JOIN dbo.student_guardians sg ON sg.guardian_id = g.id AND sg.ended_at IS NULL
                        JOIN dbo.students st ON st.id = sg.student_id AND st.status = N'active'
                        ORDER BY sg.emergency_priority ASC, g.id ASC, sg.student_id ASC
                        """)
                .query((rs, n) -> {
                    long rawUid = rs.getLong("user_id");
                    Long uid = rs.wasNull() ? null : rawUid;
                    return new GuardianLinkRow(
                            rs.getLong("guardian_id"),
                            uid,
                            rs.getString("first_name"),
                            rs.getString("last_name"),
                            rs.getLong("student_id"),
                            rs.getLong("school_id"),
                            rs.getString("sis_id"),
                            rs.getString("student_first_name"),
                            rs.getString("student_last_name"),
                            rs.getString("grade_level"));
                })
                .list();

        long schoolAdminId = userIdOr(db, "schooladmin.a@a.test", adminId);
        long registrarId = userIdOr(db, "registrar.a@a.test", adminId);
        long teacherId = userIdOr(db, "teacher.a@a.test", adminId);
        long nurseId = userIdOr(db, "nurse.a@a.test", adminId);
        long cafeteriaId = userIdOr(db, "cafeteria@a.test", adminId);
        long counselorId = userIdOr(db, "counselor@a.test", schoolAdminId);
        long spedUserId = userIdOr(db, "sped@a.test", counselorId);
        long parentUserId = userIdOr(db, "parent.a@a.test", adminId);

        List<Long> counselorUserIds = db.sql("""
                        SELECT DISTINCT u.id
                        FROM dbo.users u
                        JOIN dbo.user_role_assignments ura ON ura.user_id = u.id AND ura.active = 1
                        JOIN dbo.roles r ON r.id = ura.role_id
                        WHERE u.status = N'active'
                          AND r.role_key COLLATE DATABASE_DEFAULT IN (N'counselor', N'interventionist', N'school_admin')
                        ORDER BY u.id ASC
                        """)
                .query(Long.class).list();
        if (counselorUserIds.isEmpty()) {
            counselorUserIds = List.of(counselorId);
        }

        List<Long> staffUserIds = db.sql("""
                        SELECT DISTINCT u.id
                        FROM dbo.users u
                        JOIN dbo.user_role_assignments ura ON ura.user_id = u.id AND ura.active = 1
                        JOIN dbo.roles r ON r.id = ura.role_id
                        WHERE u.status = N'active'
                          AND r.role_key COLLATE DATABASE_DEFAULT NOT IN (N'guardian', N'parent', N'student')
                        ORDER BY u.id ASC
                        """)
                .query(Long.class).list();
        if (staffUserIds.isEmpty()) {
            staffUserIds = List.of(adminId, schoolAdminId, teacherId, nurseId, counselorId);
        }

        String districtSlug = db.sql("SELECT TOP (1) slug FROM dbo.districts ORDER BY id ASC")
                .query(String.class).optional().orElse("district-a");

        return new SeedContext(
                db,
                today,
                now,
                yearId,
                hsId,
                resolvedElemId,
                districtSlug,
                adminId,
                schoolAdminId,
                registrarId,
                teacherId,
                nurseId,
                cafeteriaId,
                counselorId,
                spedUserId,
                parentUserId,
                counselorUserIds,
                staffUserIds,
                allStudents,
                hsStudents,
                elemStudents,
                k3Students,
                guardianLinks,
                schoolNames);
    }

    // ---- 1. Digital Forms & E-Signatures (V090) + OLR Custom Forms (V098) --------------------------

    private record TemplateSpec(
            String key,
            Long schoolId,
            String category,
            String signerAudience,
            String fieldsSchemaJson,
            String labelsJson,
            String enTitle,
            String enBody,
            String esTitle,
            String esBody) {}

    private static Map<String, Long> seedDigitalFormsAndOlr(SeedContext ctx) {
        JdbcClient db = ctx.db();
        LocalDate today = ctx.today();
        Instant now = ctx.now();

        List<TemplateSpec> templates = List.of(
                new TemplateSpec(
                        "device_1to1_takehome",
                        null,
                        "aup",
                        "both",
                        """
                        [{"key":"accept_device_care","type":"attestation","required":true},{"key":"protection_plan","type":"select","required":true,"options":["Standard District Care","Optional Accidental Damage Protection","In-Building Day Loaner Only"]},{"key":"home_wifi_access","type":"yes_no","required":true},{"key":"family_notes","type":"text","required":false}]
                        """.trim(),
                        """
                        {"en":{"title":"1:1 Chromebook Take-Home Agreement","body":"Students issued a district Chromebook agree to bring the device charged daily, store it in its protective sleeve, and report accidental damage promptly to the Media Center.","fields":{"accept_device_care":"I have read and agree to the 1:1 Chromebook care and return expectations.","protection_plan":"Device Protection Selection","home_wifi_access":"Does the student have reliable home Wi-Fi access?","family_notes":"Optional family technology notes"}},"es":{"title":"Acuerdo de Chromebook 1:1 para Llevar a Casa","body":"Los estudiantes que reciben un Chromebook del distrito aceptan traer el dispositivo cargado cada dia, guardarlo en su funda protectora y reportar cualquier dano accidental con prontitud.","fields":{"accept_device_care":"He leido y acepto las normas de cuidado y devolucion del Chromebook 1:1.","protection_plan":"Seleccion de proteccion del dispositivo","home_wifi_access":"Tiene el estudiante acceso confiable a Wi-Fi en casa?","family_notes":"Notas opcionales de tecnologia de la familia"}}}
                        """.trim(),
                        "1:1 Chromebook Take-Home Agreement",
                        "Students issued a district Chromebook agree to bring the device charged daily, store it in its protective sleeve, and report accidental damage promptly to the Media Center.",
                        "Acuerdo de Chromebook 1:1 para Llevar a Casa",
                        "Los estudiantes que reciben un Chromebook del distrito aceptan traer el dispositivo cargado cada dia, guardarlo en su funda protectora y reportar cualquier dano accidental con prontitud."),
                new TemplateSpec(
                        "technology_aup_2026",
                        null,
                        "aup",
                        "both",
                        """
                        [{"key":"read_aup_policy","type":"attestation","required":true},{"key":"digital_citizenship","type":"checkbox","required":true},{"key":"filtering_ack","type":"checkbox","required":true}]
                        """.trim(),
                        """
                        {"en":{"title":"Student Acceptable Use Policy","body":"District network access, school email, and instructional applications are provided for educational purposes in accordance with CIPA filtering and student digital citizenship standards.","fields":{"read_aup_policy":"I acknowledge and agree to the 2026-27 Student Acceptable Use Policy.","digital_citizenship":"Student will practice respectful, safe digital citizenship on district systems.","filtering_ack":"I understand district devices use automated content filtering on and off campus."}},"es":{"title":"Politica de Uso Aceptable para Estudiantes","body":"El acceso a la red del distrito, el correo escolar y las aplicaciones educativas se proporcionan con fines academicos conforme al filtrado CIPA y las normas de ciudadania digital.","fields":{"read_aup_policy":"Reconozco y acepto la Politica de Uso Aceptable 2026-27.","digital_citizenship":"El estudiante practicara una ciudadania digital segura y respetuosa.","filtering_ack":"Comprendo que los dispositivos del distrito utilizan filtrado automatico dentro y fuera del campus."}}}
                        """.trim(),
                        "Student Acceptable Use Policy",
                        "District network access, school email, and instructional applications are provided for educational purposes in accordance with CIPA filtering and student digital citizenship standards.",
                        "Politica de Uso Aceptable para Estudiantes",
                        "El acceso a la red del distrito, el correo escolar y las aplicaciones educativas se proporcionan con fines academicos conforme al filtrado CIPA y las normas de ciudadania digital."),
                new TemplateSpec(
                        "media_photo_release",
                        null,
                        "photo_release",
                        "guardian",
                        """
                        [{"key":"yearbook_permission","type":"yes_no","required":true},{"key":"newsletter_permission","type":"yes_no","required":true},{"key":"local_press_permission","type":"yes_no","required":true},{"key":"special_restrictions","type":"text","required":false}]
                        """.trim(),
                        """
                        {"en":{"title":"Media & Yearbook Photo Release","body":"Select your family preferences for student portraits, classroom activity photos, school yearbooks, and district newsletters under annual FERPA directory guidelines.","fields":{"yearbook_permission":"Include student portrait and name in the school yearbook","newsletter_permission":"Allow classroom and event photos in district newsletters","local_press_permission":"Allow recognition photos in local community press","special_restrictions":"Optional photo or publication restrictions"}},"es":{"title":"Autorizacion de Fotos para Medios y Anuario","body":"Seleccione las preferencias de su familia para retratos escolares, fotos de actividades, anuarios y boletines del distrito segun las normas anuales de FERPA.","fields":{"yearbook_permission":"Incluir retrato y nombre del estudiante en el anuario escolar","newsletter_permission":"Permitir fotos de eventos en boletines del distrito","local_press_permission":"Permitir fotos de reconocimiento en prensa local","special_restrictions":"Restricciones opcionales de fotos o publicaciones"}}}
                        """.trim(),
                        "Media & Yearbook Photo Release",
                        "Select your family preferences for student portraits, classroom activity photos, school yearbooks, and district newsletters under annual FERPA directory guidelines.",
                        "Autorizacion de Fotos para Medios y Anuario",
                        "Seleccione las preferencias de su familia para retratos escolares, fotos de actividades, anuarios y boletines del distrito segun las normas anuales de FERPA."),
                new TemplateSpec(
                        "science_museum_trip",
                        ctx.elemId(),
                        "field_trip",
                        "guardian",
                        """
                        [{"key":"trip_permission","type":"attestation","required":true},{"key":"lunch_preference","type":"select","required":true,"options":["School Sack Lunch","Bringing Lunch From Home"]},{"key":"emergency_contact_info","type":"emergency_contact","required":true},{"key":"medical_notes","type":"text","required":false}]
                        """.trim(),
                        """
                        {"en":{"title":"Fall Science Center Field Trip Slip","body":"Students will travel by district bus to the Michigan Science Center for hands-on Earth and Space exhibits from 9:00 AM to 2:15 PM with classroom teachers and approved chaperones.","fields":{"trip_permission":"I grant permission for my student to attend the Fall Science Center field trip.","lunch_preference":"Lunch Preference","emergency_contact_info":"Day-of-Trip Emergency Contact Name & Phone","medical_notes":"Medication or allergy notes for trip nurse"}},"es":{"title":"Permiso de Excursion de Otono al Centro de Ciencias","body":"Los estudiantes viajaran en autobus del distrito al Centro de Ciencias de Michigan de 9:00 AM a 2:15 PM con docentes y acompanantes aprobados.","fields":{"trip_permission":"Autorizo a mi estudiante a participar en la excursion al Centro de Ciencias.","lunch_preference":"Preferencia de almuerzo","emergency_contact_info":"Nombre y telefono de contacto de emergencia para el dia de la excursion","medical_notes":"Notas medicas o de alergias para la enfermera"}}}
                        """.trim(),
                        "Fall Science Center Field Trip Slip",
                        "Students will travel by district bus to the Michigan Science Center for hands-on Earth and Space exhibits from 9:00 AM to 2:15 PM with classroom teachers and approved chaperones.",
                        "Permiso de Excursion de Otono al Centro de Ciencias",
                        "Los estudiantes viajaran en autobus del distrito al Centro de Ciencias de Michigan de 9:00 AM a 2:15 PM con docentes y acompanantes aprobados."),
                new TemplateSpec(
                        "bullying_harassment_investigation",
                        null,
                        "general",
                        "guardian",
                        """
                        [{"key":"reported_pattern","type":"select","required":true,"options":["Verbal / Relational","Cyber / Digital","Physical Intimidation","Combined Pattern"]},{"key":"witnesses_interviewed","type":"yes_no","required":true},{"key":"safety_plan_created","type":"yes_no","required":true},{"key":"target_family_notified_on","type":"date","required":true},{"key":"investigation_summary","type":"text","required":true}]
                        """.trim(),
                        """
                        {"en":{"title":"Bullying / Harassment Investigation Addendum","body":"Structured administrative inquiry form documenting witness interviews, Matt's Safe School Law (MCL 380.1310b) family notification, and student safety plan steps.","fields":{"reported_pattern":"Primary Reported Pattern","witnesses_interviewed":"Were student and staff witnesses interviewed?","safety_plan_created":"Was a building safety and supervision plan created?","target_family_notified_on":"Date Target Student Family Notified","investigation_summary":"Objective findings and restorative follow-up summary"}},"es":{"title":"Anexo de Investigacion de Acoso Escolar","body":"Formulario estructurado para documentar entrevistas a testigos, notificacion a las familias conforme a la ley escolar segura de Michigan y medidas del plan de seguridad.","fields":{"reported_pattern":"Patron principal reportado","witnesses_interviewed":"Se entrevistaron testigos estudiantiles y del personal?","safety_plan_created":"Se creo un plan de seguridad y supervision?","target_family_notified_on":"Fecha de notificacion a la familia","investigation_summary":"Resumen objetivo de hallazgos y seguimiento restaurativo"}}}
                        """.trim(),
                        "Bullying / Harassment Investigation Addendum",
                        "Structured administrative inquiry form documenting witness interviews, Matt's Safe School Law (MCL 380.1310b) family notification, and student safety plan steps.",
                        "Anexo de Investigacion de Acoso Escolar",
                        "Formulario estructurado para documentar entrevistas a testigos, notificacion a las familias conforme a la ley escolar segura de Michigan y medidas del plan de seguridad."),
                new TemplateSpec(
                        "bus_conduct_slip",
                        null,
                        "general",
                        "guardian",
                        """
                        [{"key":"route_number","type":"text","required":true},{"key":"bus_violation_type","type":"select","required":true,"options":["Out of Seat While Moving","Loud Disruption","Refusal to Follow Driver Directions","Peer Conflict on Bus"]},{"key":"seat_reassigned","type":"yes_no","required":true},{"key":"driver_statement","type":"text","required":true}]
                        """.trim(),
                        """
                        {"en":{"title":"Bus Conduct Slip","body":"Transportation safety report documenting route behavior, driver de-escalation steps, seating adjustments, and parent communication.","fields":{"route_number":"Bus Route Number","bus_violation_type":"Bus Safety Category","seat_reassigned":"Was the student moved to an assigned front seat?","driver_statement":"Driver observation and prior coaching steps"}},"es":{"title":"Reporte de Conducta en el Autobus","body":"Informe de seguridad de transporte que documenta la conducta en la ruta, las medidas del conductor, el cambio de asiento y la comunicacion familiar.","fields":{"route_number":"Numero de ruta del autobus","bus_violation_type":"Categoria de seguridad en el autobus","seat_reassigned":"Se reasigno al estudiante a un asiento delantero?","driver_statement":"Observacion del conductor y medidas previas"}}}
                        """.trim(),
                        "Bus Conduct Slip",
                        "Transportation safety report documenting route behavior, driver de-escalation steps, seating adjustments, and parent communication.",
                        "Reporte de Conducta en el Autobus",
                        "Informe de seguridad de transporte que documenta la conducta en la ruta, las medidas del conductor, el cambio de asiento y la comunicacion familiar."),
                new TemplateSpec(
                        "restorative_reflection_sheet",
                        null,
                        "general",
                        "student",
                        """
                        [{"key":"what_happened","type":"text","required":true},{"key":"who_was_affected","type":"text","required":true},{"key":"repair_commitment","type":"text","required":true},{"key":"ready_for_conference","type":"yes_no","required":true}]
                        """.trim(),
                        """
                        {"en":{"title":"Restorative Reflection Sheet","body":"Guided student reflection completed prior to a restorative circle or administrator return-to-class conversation.","fields":{"what_happened":"What happened from your perspective?","who_was_affected":"Who was impacted by this choice and how?","repair_commitment":"What concrete step will you take to repair harm and reset?","ready_for_conference":"Are you ready for a restorative check-in with staff or peers?"}},"es":{"title":"Hoja de Reflexion Restaurativa","body":"Reflexion guiada del estudiante completada antes de un circulo restaurativo o una conversacion de regreso a clase.","fields":{"what_happened":"Que sucedio desde tu perspectiva?","who_was_affected":"Quien se vio afectado por esta decision y de que manera?","repair_commitment":"Que paso concreto tomaras para reparar el dano y reiniciar?","ready_for_conference":"Estas listo para una reunion restaurativa?"}}}
                        """.trim(),
                        "Restorative Reflection Sheet",
                        "Guided student reflection completed prior to a restorative circle or administrator return-to-class conversation.",
                        "Hoja de Reflexion Restaurativa",
                        "Reflexion guiada del estudiante completada antes de un circulo restaurativo o una conversacion de regreso a clase."),
                new TemplateSpec(
                        "behavior_support_contract",
                        null,
                        "general",
                        "both",
                        """
                        [{"key":"target_behavior_goal","type":"text","required":true},{"key":"daily_checkin_mentor","type":"text","required":true},{"key":"family_support_plan","type":"text","required":true},{"key":"review_date","type":"date","required":true},{"key":"contract_ack","type":"attestation","required":true}]
                        """.trim(),
                        """
                        {"en":{"title":"Behavior Support Contract","body":"Collaborative student, guardian, and building administrator agreement defining positive replacement behaviors, daily mentor check-ins, and a 4-week review date.","fields":{"target_behavior_goal":"Primary Positive Behavior Goal","daily_checkin_mentor":"Assigned Building Mentor","family_support_plan":"Home-School Communication & Reinforcement Plan","review_date":"Scheduled 4-Week Review Date","contract_ack":"We agree to partner on this proactive support contract."}},"es":{"title":"Contrato de Apoyo Conductual","body":"Acuerdo colaborativo entre estudiante, familia y administracion escolar que define metas positivas, seguimiento diario con mentor y fecha de revision.","fields":{"target_behavior_goal":"Meta principal de conducta positiva","daily_checkin_mentor":"Mentor escolar asignado","family_support_plan":"Plan de comunicacion y refuerzo hogar-escuela","review_date":"Fecha programada de revision en 4 semanas","contract_ack":"Aceptamos colaborar en este contrato de apoyo conductual."}}}
                        """.trim(),
                        "Behavior Support Contract",
                        "Collaborative student, guardian, and building administrator agreement defining positive replacement behaviors, daily mentor check-ins, and a 4-week review date.",
                        "Contrato de Apoyo Conductual",
                        "Acuerdo colaborativo entre estudiante, familia y administracion escolar que define metas positivas, seguimiento diario con mentor y fecha de revision."));

        Map<String, Long> templateIds = new LinkedHashMap<>();
        Map<String, TemplateSpec> templateByKey = new LinkedHashMap<>();
        for (TemplateSpec t : templates) {
            templateByKey.put(t.key(), t);
            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.digital_form_templates WHERE template_key = ?)
                                INSERT INTO dbo.digital_form_templates (
                                    school_id, template_key, category, signer_audience, version_number,
                                    fields_schema_json, labels_json, active, created_by_user_id
                                )
                                VALUES (?, ?, ?, ?, 1, ?, ?, 1, ?)
                            """)
                    .params(
                            t.key(),
                            nullableLong(t.schoolId()),
                            t.key(),
                            t.category(),
                            t.signerAudience(),
                            t.fieldsSchemaJson(),
                            t.labelsJson(),
                            ctx.adminId())
                    .update();

            Long tid = db.sql("SELECT TOP (1) id FROM dbo.digital_form_templates WHERE template_key = ?")
                    .param(t.key()).query(Long.class).single();
            templateIds.put(t.key(), tid);
        }

        // 6 published assignments across HS, Elementary, and District Grade 09
        record AssignmentSpec(
                String title,
                String templateKey,
                String targetScope,
                Long targetSchoolId,
                String targetGradeLevel,
                String portalTargets,
                LocalDate dueOn) {}

        List<AssignmentSpec> assignments = List.of(
                new AssignmentSpec(
                        "2026-27 1:1 Chromebook Take-Home Agreement — Alder Ridge HS",
                        "device_1to1_takehome", "school", ctx.hsId(), null, "both", today.plusDays(14)),
                new AssignmentSpec(
                        "2026-27 1:1 Chromebook Take-Home Agreement — Cedar Creek Elementary",
                        "device_1to1_takehome", "school", ctx.elemId(), null, "family", today.plusDays(14)),
                new AssignmentSpec(
                        "2026-27 Student Acceptable Use Policy — Alder Ridge HS",
                        "technology_aup_2026", "school", ctx.hsId(), null, "both", today.plusDays(10)),
                new AssignmentSpec(
                        "2026-27 Student Acceptable Use Policy — Cedar Creek Elementary",
                        "technology_aup_2026", "school", ctx.elemId(), null, "family", today.plusDays(10)),
                new AssignmentSpec(
                        "2026-27 Media & Yearbook Photo Release — District Grade 09",
                        "media_photo_release", "grade", null, "09", "family", today.plusDays(21)),
                new AssignmentSpec(
                        "Fall Science Center Field Trip Slip — Cedar Creek Elementary",
                        "science_museum_trip", "school", ctx.elemId(), null, "family", today.plusDays(7)));

        Map<String, Long> assignmentIds = new LinkedHashMap<>();
        Instant publishedAt = now.minus(18, ChronoUnit.DAYS);
        for (AssignmentSpec a : assignments) {
            Long tid = templateIds.get(a.templateKey());
            if (tid == null) {
                continue;
            }
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.digital_form_assignments
                                WHERE title = ? AND school_year_id = ?
                            )
                                INSERT INTO dbo.digital_form_assignments (
                                    template_id, template_version, school_year_id, title,
                                    target_scope, target_school_id, target_grade_level,
                                    portal_targets, auto_assess_fee, due_on, status,
                                    published_at, created_by_user_id
                                )
                                VALUES (?, 1, ?, ?, ?, ?, ?, ?, 0, ?, N'published', ?, ?)
                            """)
                    .params(
                            a.title(), ctx.yearId(),
                            tid, ctx.yearId(), a.title(),
                            a.targetScope(), nullableLong(a.targetSchoolId()), nullableText(a.targetGradeLevel()),
                            a.portalTargets(), Date.valueOf(a.dueOn()), utc(publishedAt), ctx.registrarId())
                    .update();

            Long aid = db.sql("""
                            SELECT TOP (1) id FROM dbo.digital_form_assignments
                            WHERE title = ? AND school_year_id = ? ORDER BY id ASC
                            """)
                    .params(a.title(), ctx.yearId()).query(Long.class).single();
            assignmentIds.put(a.title(), aid);
        }

        // Map one primary guardian per student for realistic guardian signatures
        Map<Long, GuardianLinkRow> primaryGuardianByStudent = new LinkedHashMap<>();
        for (GuardianLinkRow gl : ctx.guardianLinks()) {
            primaryGuardianByStudent.putIfAbsent(gl.studentId(), gl);
        }

        // Seed 115+ append-only digital_form_submissions with canonical snapshot JSON + exact SHA-256 digest
        Long studentPortalUserId = userId(db, "student.a@a.test");
        String[] langs = {"en", "en", "en", "en", "en", "es", "en", "ar", "en", "bn"};
        int subIndex = 0;

        for (AssignmentSpec a : assignments) {
            Long aid = assignmentIds.get(a.title());
            Long tid = templateIds.get(a.templateKey());
            TemplateSpec tpl = templateByKey.get(a.templateKey());
            if (aid == null || tid == null || tpl == null) {
                continue;
            }

            List<StudentRow> eligible = new ArrayList<>();
            for (StudentRow s : ctx.allStudents()) {
                if ("school".equals(a.targetScope()) && a.targetSchoolId() != null && s.schoolId() == a.targetSchoolId()) {
                    eligible.add(s);
                } else if ("grade".equals(a.targetScope()) && a.targetGradeLevel() != null
                        && a.targetGradeLevel().equalsIgnoreCase(s.gradeLevel())) {
                    eligible.add(s);
                }
            }

            int targetCount = switch (a.templateKey()) {
                case "device_1to1_takehome" -> Math.min(eligible.size(), 26);
                case "technology_aup_2026" -> Math.min(eligible.size(), 24);
                case "media_photo_release" -> Math.min(eligible.size(), 18);
                default -> Math.min(eligible.size(), 20);
            };

            for (int i = 0; i < targetCount; i++) {
                StudentRow stu = eligible.get(i);
                GuardianLinkRow gl = primaryGuardianByStudent.get(stu.id());
                if (gl == null) {
                    continue;
                }
                subIndex++;
                String lang = langs[subIndex % langs.length];
                Instant signedAt = now.minus(1 + (subIndex % 16), ChronoUnit.DAYS)
                        .minus((subIndex * 17L) % 360, ChronoUnit.MINUTES)
                        .truncatedTo(ChronoUnit.MILLIS);
                long signerUserId = gl.userId() != null ? gl.userId() : ctx.parentUserId();
                String signedName = gl.guardianFullName();
                String schoolName = ctx.schoolNames().getOrDefault(stu.schoolId(), HIGH_SCHOOL);

                String responsesJson = sampleResponsesJson(a.templateKey(), subIndex, gl);
                String snapshotJson = buildFormSnapshotJson(
                        aid, a.title(), tid, tpl, stu, schoolName,
                        "guardian", signerUserId, gl.guardianId(), signedName, lang,
                        "192.0.2." + (10 + (subIndex % 200)), signedAt, responsesJson);
                String sha256 = computeFormContentSha256(snapshotJson, "guardian", signerUserId, signedName, signedAt);

                insertDigitalFormSubmissionIfMissing(
                        db, aid, stu.id(), "guardian", signerUserId, gl.guardianId(),
                        signedName, lang, "192.0.2." + (10 + (subIndex % 200)),
                        "Mozilla/5.0 FamilyPortal/2026", signedAt, responsesJson, snapshotJson, sha256);

                // Add student co-signatures on HS 'both' assignments for the first 6 students when student user exists
                if ("both".equals(a.portalTargets()) && i < 6 && studentPortalUserId != null) {
                    Instant stuSignedAt = signedAt.plus(35, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.MILLIS);
                    String stuSnap = buildFormSnapshotJson(
                            aid, a.title(), tid, tpl, stu, schoolName,
                            "student", studentPortalUserId, null, stu.displayName(), "en",
                            "198.51.100." + (20 + i), stuSignedAt, responsesJson);
                    String stuSha = computeFormContentSha256(
                            stuSnap, "student", studentPortalUserId, stu.displayName(), stuSignedAt);
                    insertDigitalFormSubmissionIfMissing(
                            db, aid, stu.id(), "student", studentPortalUserId, null,
                            stu.displayName(), "en", "198.51.100." + (20 + i),
                            "Mozilla/5.0 ChromebookStudentPortal/2026", stuSignedAt, responsesJson, stuSnap, stuSha);
                }
            }
        }

        // Ensure active dbo.olr_public_campaigns row exists for current school year and attach 3 OLR forms (V098)
        String allowedSchoolsJson = "[" + ctx.hsId() + "," + ctx.elemId() + "]";
        db.sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.olr_public_campaigns WHERE school_year_id = ?)
                            INSERT INTO dbo.olr_public_campaigns (
                                school_year_id, public_olr_enabled, allowed_school_ids_json,
                                welcome_message, data_confirmation_enabled, gate_schedule_until_confirmed,
                                updated_by_user_id
                            )
                            VALUES (?, 1, ?, N'Welcome to 2026-27 Online Registration and Annual Data Confirmation for Alder Ridge High School and Cedar Creek Elementary.', 1, 0, ?)
                        """)
                .params(ctx.yearId(), ctx.yearId(), allowedSchoolsJson, ctx.registrarId())
                .update();

        Long campaignId = db.sql("SELECT TOP (1) id FROM dbo.olr_public_campaigns WHERE school_year_id = ?")
                .param(ctx.yearId()).query(Long.class).single();

        Object[][] olrForms = {
            {"device_1to1_takehome", "optional", "[\"03\",\"04\",\"05\",\"09\",\"10\",\"11\",\"12\"]", 1, 10},
            {"technology_aup_2026", "required", "[]", 1, 20},
            {"media_photo_release", "optional", "[]", 1, 30}
        };
        for (Object[] of : olrForms) {
            Long tid = templateIds.get((String) of[0]);
            if (tid == null) {
                continue;
            }
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.olr_campaign_forms
                                WHERE campaign_id = ? AND template_id = ?
                            )
                                INSERT INTO dbo.olr_campaign_forms (
                                    campaign_id, template_id, requirement_mode, grade_levels_json,
                                    include_in_data_confirmation, sort_order, created_by_user_id
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?)
                            """)
                    .params(
                            campaignId, tid,
                            campaignId, tid, of[1], of[2], of[3], of[4], ctx.registrarId())
                    .update();
        }

        // Attach completed custom form responses to existing dbo.pre_enrollment_packets (V098)
        record PacketRow(long id, String studentLast, String preferredLang, String eSignedName) {}
        List<PacketRow> packets = db.sql("""
                        SELECT TOP (15) id, student_last_name, preferred_language, e_signed_name
                        FROM dbo.pre_enrollment_packets
                        ORDER BY id ASC
                        """)
                .query((rs, n) -> new PacketRow(
                        rs.getLong("id"),
                        rs.getString("student_last_name"),
                        rs.getString("preferred_language"),
                        rs.getString("e_signed_name")))
                .list();

        int pktIdx = 0;
        for (PacketRow pkt : packets) {
            pktIdx++;
            String lang = normalizeSupportedLang(pkt.preferredLang());
            String signer = (pkt.eSignedName() != null && !pkt.eSignedName().isBlank())
                    ? pkt.eSignedName()
                    : ("Parent of " + pkt.studentLast());
            Instant signedAt = now.minus(2 + (pktIdx % 10), ChronoUnit.DAYS);

            String[] keys = {"technology_aup_2026", "device_1to1_takehome", "media_photo_release"};
            for (int k = 0; k < keys.length; k++) {
                Long tid = templateIds.get(keys[k]);
                if (tid == null) {
                    continue;
                }
                boolean optedIn = !(k == 2 && pktIdx % 4 == 0);
                String respJson = switch (keys[k]) {
                    case "technology_aup_2026" ->
                            "{\"digital_citizenship\":true,\"filtering_ack\":true,\"read_aup_policy\":true}";
                    case "device_1to1_takehome" ->
                            "{\"accept_device_care\":true,\"home_wifi_access\":\"yes\",\"protection_plan\":\"Standard District Care\"}";
                    default -> optedIn
                            ? "{\"local_press_permission\":\"yes\",\"newsletter_permission\":\"yes\",\"yearbook_permission\":\"yes\"}"
                            : "{\"local_press_permission\":\"no\",\"newsletter_permission\":\"no\",\"yearbook_permission\":\"yes\",\"special_restrictions\":\"Yearbook portrait only\"}";
                };
                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.pre_enrollment_form_responses
                                    WHERE packet_id = ? AND template_id = ?
                                )
                                    INSERT INTO dbo.pre_enrollment_form_responses (
                                        packet_id, template_id, template_version, opted_in,
                                        responses_json, signed_name, signed_language, signed_at
                                    )
                                    VALUES (?, ?, 1, ?, ?, ?, ?, ?)
                                """)
                        .params(
                                pkt.id(), tid,
                                pkt.id(), tid, optedIn ? 1 : 0, respJson, signer, lang, utc(signedAt))
                        .update();
            }
        }

        return templateIds;
    }

    private static void insertDigitalFormSubmissionIfMissing(
            JdbcClient db,
            long assignmentId,
            long studentId,
            String signerRole,
            long signerUserId,
            Long guardianId,
            String signedName,
            String signedLanguage,
            String signerIp,
            String userAgent,
            Instant signedAt,
            String responsesJson,
            String snapshotJson,
            String contentSha256) {
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.digital_form_submissions
                            WHERE assignment_id = ? AND student_id = ? AND signer_role = ?
                        )
                            INSERT INTO dbo.digital_form_submissions (
                                assignment_id, student_id, signer_role, signer_user_id, guardian_id,
                                signed_name, signed_language, signer_ip, signer_user_agent, signed_at,
                                responses_json, signed_snapshot_json, content_sha256
                            )
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """)
                .params(
                        assignmentId, studentId, signerRole,
                        assignmentId, studentId, signerRole, signerUserId, nullableLong(guardianId),
                        signedName, signedLanguage, signerIp, userAgent, utc(signedAt),
                        responsesJson, snapshotJson, contentSha256)
                .update();
    }

    private static String sampleResponsesJson(String templateKey, int idx, GuardianLinkRow gl) {
        return switch (templateKey) {
            case "device_1to1_takehome" -> {
                String plan = switch (idx % 3) {
                    case 0 -> "Optional Accidental Damage Protection";
                    case 1 -> "Standard District Care";
                    default -> "Standard District Care";
                };
                String wifi = (idx % 9 == 0) ? "no" : "yes";
                yield "{\"accept_device_care\":true,\"home_wifi_access\":\"" + wifi
                        + "\",\"protection_plan\":\"" + plan + "\"}";
            }
            case "technology_aup_2026" ->
                    "{\"digital_citizenship\":true,\"filtering_ack\":true,\"read_aup_policy\":true}";
            case "media_photo_release" -> {
                String press = (idx % 4 == 0) ? "no" : "yes";
                String news = (idx % 5 == 0) ? "no" : "yes";
                yield "{\"local_press_permission\":\"" + press + "\",\"newsletter_permission\":\"" + news
                        + "\",\"yearbook_permission\":\"yes\"}";
            }
            default -> {
                String lunch = (idx % 2 == 0) ? "School Sack Lunch" : "Bringing Lunch From Home";
                yield "{\"emergency_contact_info\":\"" + escapeJson(gl.guardianFullName())
                        + " (734-555-01" + String.format(Locale.US, "%02d", 10 + (idx % 89)) + ")\","
                        + "\"lunch_preference\":\"" + lunch + "\",\"trip_permission\":true}";
            }
        };
    }

    private static String buildFormSnapshotJson(
            long assignmentId,
            String assignmentTitle,
            long templateId,
            TemplateSpec tpl,
            StudentRow stu,
            String schoolName,
            String signerRole,
            long signerUserId,
            Long guardianId,
            String signedName,
            String signedLanguage,
            String signerIp,
            Instant signedAt,
            String responsesJson) {
        String locTitle = "es".equals(signedLanguage) ? tpl.esTitle() : tpl.enTitle();
        String locBody = "es".equals(signedLanguage) ? tpl.esBody() : tpl.enBody();
        String guardianJson = guardianId == null ? "null" : String.valueOf(guardianId);
        return "{"
                + "\"assignmentId\":" + assignmentId + ","
                + "\"assignmentTitle\":\"" + escapeJson(assignmentTitle) + "\","
                + "\"category\":\"" + escapeJson(tpl.category()) + "\","
                + "\"fields\":" + tpl.fieldsSchemaJson() + ","
                + "\"guardianId\":" + guardianJson + ","
                + "\"localizedBody\":\"" + escapeJson(locBody) + "\","
                + "\"localizedTitle\":\"" + escapeJson(locTitle) + "\","
                + "\"responses\":" + responsesJson + ","
                + "\"schoolId\":" + stu.schoolId() + ","
                + "\"schoolName\":\"" + escapeJson(schoolName) + "\","
                + "\"signedAtUtc\":\"" + signedAt.truncatedTo(ChronoUnit.MILLIS).toString() + "\","
                + "\"signedLanguage\":\"" + escapeJson(signedLanguage) + "\","
                + "\"signedName\":\"" + escapeJson(signedName) + "\","
                + "\"signerIp\":\"" + escapeJson(signerIp) + "\","
                + "\"signerRole\":\"" + escapeJson(signerRole) + "\","
                + "\"signerUserId\":" + signerUserId + ","
                + "\"studentDisplayName\":\"" + escapeJson(stu.displayName()) + "\","
                + "\"studentId\":" + stu.id() + ","
                + "\"studentSisId\":\"" + escapeJson(stu.sisId()) + "\","
                + "\"templateId\":" + templateId + ","
                + "\"templateKey\":\"" + escapeJson(tpl.key()) + "\","
                + "\"templateVersion\":1"
                + "}";
    }

    private static String computeFormContentSha256(
            String signedSnapshotJson,
            String signerRole,
            long signerUserId,
            String signedName,
            Instant signedAt) {
        String canonicalPayload = signedSnapshotJson
                + "|" + signerRole.trim().toLowerCase(Locale.ROOT)
                + "|" + signerUserId
                + "|" + signedName.trim()
                + "|" + signedAt.truncatedTo(ChronoUnit.MILLIS).toString();
        return sha256Hex(canonicalPayload);
    }

    // ---- 2. Behavior Redesign (V099) + Expanded Discipline + PA 394 Seclusion/Restraint (V068) -----

    private static void seedBehaviorRedesignAndSeclusionRestraint(
            SeedContext ctx, Map<String, Long> templateIds) {
        JdbcClient db = ctx.db();
        LocalDate today = ctx.today();
        Instant now = ctx.now();

        // 2a. 16 plain-English quick-chips mapped to valid Michigan MSDS behavior codes
        Object[][] chips = {
            // Minor (7)
            {"minor", "Classroom Disruption", "disruption", 10},
            {"minor", "Off-Task Device / Phone", "technology_misuse", 20},
            {"minor", "Hallway or Class Skipping", "truancy_skipping", 30},
            {"minor", "Refusal to Follow Directions", "insubordination", 40},
            {"minor", "Disrespectful Language", "insubordination", 50},
            {"minor", "Cafeteria or Bus Horseplay", "disruption", 60},
            {"minor", "Minor Property Misuse", "vandalism", 70},
            // Major (6)
            {"major", "Bullying or Harassment", "bullying_harassment", 110},
            {"major", "Physical Aggression", "physical_aggression", 120},
            {"major", "Peer Fighting", "fighting", 130},
            {"major", "Property Damage / Vandalism", "vandalism", 140},
            {"major", "Theft / Unauthorized Taking", "theft", 150},
            {"major", "Vaping / Tobacco Possession", "substance_tobacco_vape", 160},
            // Safety-Critical (3)
            {"safety_critical", "Controlled Substance Possession", "substance_drugs", 210},
            {"safety_critical", "Non-Firearm Weapon Possession", "weapon_non_firearm", 220},
            {"safety_critical", "Serious Physical Safety Threat", "physical_aggression", 230}
        };

        for (Object[] c : chips) {
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.discipline_behavior_chips
                                WHERE school_id IS NULL AND label = ?
                            )
                                INSERT INTO dbo.discipline_behavior_chips (
                                    school_id, severity_tier, label, msds_behavior_code,
                                    sort_order, active, created_by_user_id
                                )
                                VALUES (NULL, ?, ?, ?, ?, 1, ?)
                            """)
                    .params(c[1], c[0], c[1], c[2], c[3], ctx.schoolAdminId())
                    .update();
        }

        // 2b. 4 conditional form triggers
        Object[][] triggers = {
            {"bullying_harassment_investigation", "behavior", "bullying_harassment", 1, 10},
            {"bus_conduct_slip", "location", "bus", 1, 20},
            {"restorative_reflection_sheet", "severity", "major", 0, 30},
            {"behavior_support_contract", "manual_only", null, 0, 40}
        };
        for (Object[] tr : triggers) {
            Long tid = templateIds.get((String) tr[0]);
            if (tid == null) {
                continue;
            }
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.discipline_form_triggers
                                WHERE school_id IS NULL AND template_id = ? AND trigger_kind = ?
                            )
                                INSERT INTO dbo.discipline_form_triggers (
                                    school_id, template_id, trigger_kind, trigger_value,
                                    required_on_intake, sort_order, active, created_by_user_id
                                )
                                VALUES (NULL, ?, ?, ?, ?, ?, 1, ?)
                            """)
                    .params(
                            tid, tr[1],
                            tid, tr[1], nullableText((String) tr[2]), tr[3], tr[4], ctx.schoolAdminId())
                    .update();
        }

        // 2c. 30 additional realistic discipline incidents, participants (with "Already tried: ..." notes), & actions
        record IncSpec(
                String number,
                boolean hs,
                int studentIdx,
                int daysAgo,
                String time,
                String location,
                String behavior,
                String severity,
                String status,
                String summary,
                String alreadyTried,
                String actionType,
                String removalDays,
                String notifyMethod,
                boolean addVictim,
                boolean seclusionUsed,
                boolean restraintUsed) {}

        List<IncSpec> incidents = List.of(
                new IncSpec("SC2-INC-2026-001", true, 3, 27, "08:35", "classroom", "disruption", "minor", "closed",
                        "Repeatedly interrupted Algebra I mini-lesson and talked over lab directions.",
                        "Already tried: Verbal redirect, Seat / proximity change. Student continued disrupting peer table.",
                        "restorative_conference", "0.00", "email", false, false, false),
                new IncSpec("SC2-INC-2026-002", false, 2, 26, "07:45", "bus", "disruption", "minor", "closed",
                        "Stood in bus aisle and tossed backpack toward rear seats on Route 12 morning run.",
                        "Already tried: Verbal redirect, 1-on-1 check-in. Driver requested building follow-up and front seat assignment.",
                        "parent_conference", "0.00", "phone", false, false, false),
                new IncSpec("SC2-INC-2026-003", true, 7, 25, "10:15", "hallway", "bullying_harassment", "major", "resolved",
                        "Repeated mocking remarks directed at ninth-grade peer near locker bay C over three days.",
                        "Already tried: 1-on-1 check-in, Messaged family. Escalated for structured bullying inquiry.",
                        "restorative_conference", "0.00", "in_person", true, false, false),
                new IncSpec("SC2-INC-2026-004", true, 11, 24, "13:05", "classroom", "technology_misuse", "minor", "closed",
                        "Used phone during timed Chemistry assessment despite posted testing procedure.",
                        "Already tried: Verbal redirect, Seat / proximity change. Phone secured at front desk until dismissal.",
                        "detention", "0.00", "email", false, false, false),
                new IncSpec("SC2-INC-2026-005", false, 4, 23, "11:50", "playground", "physical_aggression", "major", "resolved",
                        "Tackled classmate during tag game and refused whistle stop; peer evaluated at clinic with scrape.",
                        "Already tried: Cool-down / break pass, 1-on-1 check-in. Staff escorted student inside for debrief.",
                        "restorative_conference", "0.00", "phone", true, false, false),
                new IncSpec("SC2-INC-2026-006", true, 15, 22, "09:20", "hallway", "truancy_skipping", "minor", "closed",
                        "Left Period 2 Biology on restroom pass and remained in stairwell for 22 minutes.",
                        "Already tried: Verbal redirect, 1-on-1 check-in. Reviewed hall-pass expectations with counselor.",
                        "detention", "0.00", "portal", false, false, false),
                new IncSpec("SC2-INC-2026-007", true, 18, 21, "12:15", "cafeteria", "insubordination", "major", "resolved",
                        "Refused supervisor request to clear tray and used profanity in main dining hall.",
                        "Already tried: Verbal redirect, Cool-down / break pass, 1-on-1 check-in. Requested admin support.",
                        "in_school_suspension", "1.00", "phone", false, false, false),
                new IncSpec("SC2-INC-2026-008", false, 6, 20, "15:18", "bus", "physical_aggression", "major", "resolved",
                        "Shoved younger rider while boarding Route 07 afternoon bus after seat disagreement.",
                        "Already tried: Verbal redirect, Seat / proximity change. Bus driver completed conduct slip.",
                        "loss_of_privileges", "0.00", "phone", true, false, false),
                new IncSpec("SC2-INC-2026-009", true, 21, 19, "14:10", "online", "bullying_harassment", "major", "resolved",
                        "Posted demeaning edited image of classmate in shared class group chat after school.",
                        "Already tried: Messaged family, 1-on-1 check-in. Building admin initiated bullying investigation.",
                        "in_school_suspension", "1.00", "in_person", true, false, false),
                new IncSpec("SC2-INC-2026-010", false, 8, 18, "10:40", "classroom", "disruption", "minor", "closed",
                        "Knocked over supply caddies during math centers and shouted across room.",
                        "Already tried: Cool-down / break pass, Seat / proximity change. Completed calm-corner reset.",
                        "counseling_referral", "0.00", "portal", false, false, false),
                new IncSpec("SC2-INC-2026-011", true, 24, 17, "11:25", "gym", "fighting", "major", "resolved",
                        "Mutual shoving and punches exchanged after intramural basketball foul call.",
                        "Already tried: Verbal redirect. Coaches separated both students immediately without injury.",
                        "out_of_school_suspension", "2.00", "in_person", true, false, false),
                new IncSpec("SC2-INC-2026-012", true, 27, 16, "08:55", "hallway", "substance_tobacco_vape", "major", "resolved",
                        "Detected vaping device in hallway restroom sensor alert; student turned over device voluntarily.",
                        "Already tried: 1-on-1 check-in. Parent conference held and health cessation module assigned.",
                        "in_school_suspension", "1.00", "in_person", false, false, false),
                new IncSpec("SC2-INC-2026-013", false, 10, 15, "09:40", "classroom", "physical_aggression", "safety_critical", "resolved",
                        "Threw wooden chair toward peers during acute frustration; brief emergency physical escort used for safety.",
                        "Already tried: Cool-down / break pass, Verbal redirect, 1-on-1 check-in. Emergency PA 394 team responded.",
                        "counseling_referral", "0.00", "in_person", false, false, true),
                new IncSpec("SC2-INC-2026-014", true, 29, 14, "13:30", "classroom", "vandalism", "major", "resolved",
                        "Carved initials into woodshop workbench surface during independent build period.",
                        "Already tried: Verbal redirect, 1-on-1 check-in. Student assisted custodian with sanding repair.",
                        "restorative_conference", "0.00", "phone", false, false, false),
                new IncSpec("SC2-INC-2026-015", false, 12, 14, "07:52", "bus", "insubordination", "minor", "closed",
                        "Refused to remain seated and opened window despite freezing rain warning on Route 14.",
                        "Already tried: Verbal redirect, Seat / proximity change. Assigned front-row seat for two weeks.",
                        "parent_conference", "0.00", "phone", false, false, false),
                new IncSpec("SC2-INC-2026-016", true, 31, 13, "10:05", "cafeteria", "theft", "major", "resolved",
                        "Took unattended wireless earbuds from commons charging station; item recovered intact.",
                        "Already tried: 1-on-1 check-in, Messaged family. Returned item and held restorative conference.",
                        "in_school_suspension", "0.50", "phone", true, false, false),
                new IncSpec("SC2-INC-2026-017", true, 33, 12, "14:25", "classroom", "insubordination", "minor", "closed",
                        "Refused to put away headphones and walked out of English seminar without permission.",
                        "Already tried: Verbal redirect, Cool-down / break pass. Met with assistant principal at dismissal.",
                        "detention", "0.00", "email", false, false, false),
                new IncSpec("SC2-INC-2026-018", false, 14, 11, "12:20", "cafeteria", "bullying_harassment", "major", "under_review",
                        "Repeatedly excluded classmate from lunch table and spread rumors across grade level.",
                        "Already tried: 1-on-1 check-in, Seat / proximity change, Messaged family. Counselor investigating.",
                        "restorative_conference", "0.00", "phone", true, false, false),
                new IncSpec("SC2-INC-2026-019", true, 35, 10, "11:10", "hallway", "physical_aggression", "safety_critical", "resolved",
                        "Attempted to strike peer in hallway after escalated argument; brief emergency seclusion space used until calm.",
                        "Already tried: Verbal redirect, Cool-down / break pass. PA 394 observation and parent notification logged.",
                        "out_of_school_suspension", "1.00", "in_person", true, true, false),
                new IncSpec("SC2-INC-2026-020", true, 37, 9, "09:45", "classroom", "technology_misuse", "minor", "closed",
                        "Installed unauthorized proxy extension on school Chromebook during study hall.",
                        "Already tried: Verbal redirect, Messaged family. IT reset browser profile and reviewed AUP.",
                        "loss_of_privileges", "0.00", "email", false, false, false),
                new IncSpec("SC2-INC-2026-021", false, 16, 8, "13:15", "playground", "disruption", "minor", "closed",
                        "Grabbed kickball from younger grade group and refused to return equipment at bell.",
                        "Already tried: Verbal redirect, 1-on-1 check-in. Apologized to recess aide and peers.",
                        "restorative_conference", "0.00", "portal", false, false, false),
                new IncSpec("SC2-INC-2026-022", true, 39, 7, "08:20", "hallway", "truancy_skipping", "minor", "resolved",
                        "Arrived 18 minutes late to Period 1 after lingering in parking lot with friends.",
                        "Already tried: Verbal redirect, Messaged family. Assigned morning check-in with mentor.",
                        "detention", "0.00", "portal", false, false, false),
                new IncSpec("SC2-INC-2026-023", true, 41, 6, "12:50", "bus", "bullying_harassment", "major", "under_review",
                        "Taunted middle-route transfer rider and blocked aisle exit on Route 03 afternoon shuttle.",
                        "Already tried: Verbal redirect, Seat / proximity change. Bus slip and bullying addendum triggered.",
                        "loss_of_privileges", "0.00", "phone", true, false, false),
                new IncSpec("SC2-INC-2026-024", false, 18, 5, "10:25", "classroom", "insubordination", "minor", "resolved",
                        "Tore up reading worksheet and hid under desk during phonics group transition.",
                        "Already tried: Cool-down / break pass, 1-on-1 check-in. Transitioned back after 5-minute break.",
                        "counseling_referral", "0.00", "phone", false, false, false),
                new IncSpec("SC2-INC-2026-025", true, 43, 4, "13:45", "gym", "vandalism", "major", "under_review",
                        "Damaged locker hinge in athletics corridor after practice dismissal.",
                        "Already tried: 1-on-1 check-in. Maintenance estimate requested and parent meeting scheduled.",
                        "in_school_suspension", "1.00", "phone", false, false, false),
                new IncSpec("SC2-INC-2026-026", true, 45, 3, "11:35", "cafeteria", "disruption", "minor", "open",
                        "Threw milk carton toward trash bin from across lunchroom, spilling onto floor.",
                        "Already tried: Verbal redirect, 1-on-1 check-in. Student cleaned area and awaits admin follow-up.",
                        "detention", "0.00", "email", false, false, false),
                new IncSpec("SC2-INC-2026-027", false, 20, 3, "15:10", "bus", "disruption", "minor", "open",
                        "Loud yelling and standing near stairwell during Route 09 drop-off approach.",
                        "Already tried: Verbal redirect, Seat / proximity change. Bus conduct slip submitted.",
                        "parent_conference", "0.00", "phone", false, false, false),
                new IncSpec("SC2-INC-2026-028", true, 47, 2, "09:10", "classroom", "substance_tobacco_vape", "major", "under_review",
                        "Possessed flavored nicotine pouch tin visible on desk during History lecture.",
                        "Already tried: 1-on-1 check-in, Messaged family. Referred to building administration.",
                        "in_school_suspension", "1.00", "phone", false, false, false),
                new IncSpec("SC2-INC-2026-029", true, 49, 1, "14:00", "online", "technology_misuse", "minor", "open",
                        "Shared quiz answer screenshot in unauthorized peer chat channel.",
                        "Already tried: 1-on-1 check-in, Messaged family. Academic integrity conference pending.",
                        "parent_conference", "0.00", "email", false, false, false),
                new IncSpec("SC2-INC-2026-030", false, 22, 1, "11:15", "playground", "physical_aggression", "major", "open",
                        "Pushed peer off swing during recess turn dispute; restorative conference scheduled tomorrow.",
                        "Already tried: Cool-down / break pass, Verbal redirect. Guardian contacted by phone.",
                        "restorative_conference", "0.00", "phone", true, false, false));

        Map<String, Long> incidentIdByNum = new LinkedHashMap<>();
        Map<String, StudentRow> incidentStudentByNum = new LinkedHashMap<>();
        List<StudentRow> hs = ctx.hsStudents();
        List<StudentRow> elem = ctx.elemStudents();

        for (IncSpec inc : incidents) {
            List<StudentRow> pool = inc.hs() ? hs : elem;
            StudentRow offender = pool.get(inc.studentIdx() % pool.size());
            LocalDate occDate = today.minusDays(inc.daysAgo());
            long reporterId = ctx.staffUserIds().get(inc.studentIdx() % ctx.staffUserIds().size());

            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.discipline_incidents WHERE incident_number = ?)
                                INSERT INTO dbo.discipline_incidents (
                                    school_id, school_year_id, incident_number, occurred_on, occurred_time,
                                    location_code, behavior_code, severity, seclusion_used, restraint_used,
                                    status, summary, reported_by_user_id, assigned_admin_user_id
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                            """)
                    .params(
                            inc.number(),
                            offender.schoolId(), ctx.yearId(), inc.number(), Date.valueOf(occDate), inc.time(),
                            inc.location(), inc.behavior(), inc.severity(),
                            inc.seclusionUsed() ? 1 : 0, inc.restraintUsed() ? 1 : 0,
                            inc.status(), inc.summary(), reporterId, ctx.schoolAdminId())
                    .update();

            Long incId = db.sql("SELECT TOP (1) id FROM dbo.discipline_incidents WHERE incident_number = ?")
                    .param(inc.number()).query(Long.class).single();
            incidentIdByNum.put(inc.number(), incId);
            incidentStudentByNum.put(inc.number(), offender);

            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.discipline_participants
                                WHERE incident_id = ? AND student_id = ?
                            )
                                INSERT INTO dbo.discipline_participants (
                                    incident_id, student_id, role, parent_notified,
                                    parent_notified_at, parent_notification_method, notes
                                )
                                VALUES (?, ?, N'offender', 1, ?, ?, ?)
                            """)
                    .params(
                            incId, offender.id(),
                            incId, offender.id(), utc(now.minus(inc.daysAgo(), ChronoUnit.DAYS)),
                            inc.notifyMethod(), inc.alreadyTried())
                    .update();

            if (inc.addVictim() && pool.size() > 1) {
                StudentRow victim = pool.get((inc.studentIdx() + 1) % pool.size());
                if (victim.id() != offender.id()) {
                    db.sql("""
                                    IF NOT EXISTS (
                                        SELECT 1 FROM dbo.discipline_participants
                                        WHERE incident_id = ? AND student_id = ?
                                    )
                                        INSERT INTO dbo.discipline_participants (
                                            incident_id, student_id, role, parent_notified,
                                            parent_notified_at, parent_notification_method, notes
                                        )
                                        VALUES (?, ?, N'victim', 1, ?, N'phone', N'Target student checked in with counselor; safety plan and parent update documented.')
                                    """)
                            .params(incId, victim.id(), incId, victim.id(), utc(now.minus(inc.daysAgo(), ChronoUnit.DAYS)))
                            .update();
                }
            }

            BigDecimal remDays = new BigDecimal(inc.removalDays());
            LocalDate startOn = occDate.plusDays(1);
            LocalDate endOn = remDays.compareTo(new BigDecimal("1.00")) > 0 ? startOn.plusDays(1) : startOn;
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.discipline_actions
                                WHERE incident_id = ? AND student_id = ? AND action_type = ?
                            )
                                INSERT INTO dbo.discipline_actions (
                                    incident_id, student_id, action_type, removal_days,
                                    starts_on, ends_on, restorative_plan, idea_mdr_required,
                                    decided_by_user_id, action_status
                                )
                                VALUES (?, ?, ?, ?, ?, ?, N'Restorative debrief, skill coaching, and family partnership follow-up.', 0, ?, N'executed')
                            """)
                    .params(
                            incId, offender.id(), inc.actionType(),
                            incId, offender.id(), inc.actionType(), remDays,
                            Date.valueOf(startOn), Date.valueOf(endOn), ctx.schoolAdminId())
                    .update();
        }

        // 2d. 14 completed/attached custom forms on major/bullying/bus incidents (dbo.discipline_incident_forms)
        Object[][] incForms = {
            {"SC2-INC-2026-002", "bus_conduct_slip", "auto_trigger", "completed",
                "{\"bus_violation_type\":\"Out of Seat While Moving\",\"driver_statement\":\"Student stood twice near Elm St stop after two verbal warnings.\",\"route_number\":\"Route 12\",\"seat_reassigned\":\"yes\"}"},
            {"SC2-INC-2026-003", "bullying_harassment_investigation", "auto_trigger", "completed",
                "{\"investigation_summary\":\"Interviewed three witnesses; established hallway monitoring and restorative apology circle.\",\"reported_pattern\":\"Verbal / Relational\",\"safety_plan_created\":\"yes\",\"target_family_notified_on\":\"" + today.minusDays(25) + "\",\"witnesses_interviewed\":\"yes\"}"},
            {"SC2-INC-2026-003", "restorative_reflection_sheet", "auto_trigger", "completed",
                "{\"ready_for_conference\":\"yes\",\"repair_commitment\":\"Respect personal space and apologize in counselor-led check-in.\",\"what_happened\":\"Made repeated jokes at classmate near lockers.\",\"who_was_affected\":\"Classmate and nearby peers in hallway.\"}"},
            {"SC2-INC-2026-005", "restorative_reflection_sheet", "auto_trigger", "completed",
                "{\"ready_for_conference\":\"yes\",\"repair_commitment\":\"Follow recess touch-tag rules and check in with recess supervisor.\",\"what_happened\":\"Tackled friend during tag when frustrated about being out.\",\"who_was_affected\":\"Classmate who scraped knee and recess group.\"}"},
            {"SC2-INC-2026-007", "restorative_reflection_sheet", "auto_trigger", "completed",
                "{\"ready_for_conference\":\"yes\",\"repair_commitment\":\"Use calm-down pass instead of arguing with lunch staff.\",\"what_happened\":\"Raised voice and refused tray cleanup at lunch.\",\"who_was_affected\":\"Cafeteria staff and students nearby.\"}"},
            {"SC2-INC-2026-007", "behavior_support_contract", "admin_attached", "completed",
                "{\"contract_ack\":true,\"daily_checkin_mentor\":\"School Counselor\",\"family_support_plan\":\"Weekly Friday phone update and positive home privileges for goal weeks.\",\"review_date\":\"" + today.plusDays(14) + "\",\"target_behavior_goal\":\"Use cool-down pass and respectful tone during unstructured transitions.\"}"},
            {"SC2-INC-2026-008", "bus_conduct_slip", "auto_trigger", "completed",
                "{\"bus_violation_type\":\"Peer Conflict on Bus\",\"driver_statement\":\"Separated riders at boarding door and assigned Row 1 seat for remainder of month.\",\"route_number\":\"Route 07\",\"seat_reassigned\":\"yes\"}"},
            {"SC2-INC-2026-009", "bullying_harassment_investigation", "auto_trigger", "completed",
                "{\"investigation_summary\":\"Verified screenshot evidence, contacted both guardians within 24 hours, removed post, and instituted digital citizenship coaching.\",\"reported_pattern\":\"Cyber / Digital\",\"safety_plan_created\":\"yes\",\"target_family_notified_on\":\"" + today.minusDays(19) + "\",\"witnesses_interviewed\":\"yes\"}"},
            {"SC2-INC-2026-011", "restorative_reflection_sheet", "auto_trigger", "completed",
                "{\"ready_for_conference\":\"yes\",\"repair_commitment\":\"Step away during competitive gym disagreements and request coach mediation.\",\"what_happened\":\"Shoved teammate after contested foul during PE basketball.\",\"who_was_affected\":\"Teammate, PE class, and coach.\"}"},
            {"SC2-INC-2026-011", "behavior_support_contract", "admin_attached", "completed",
                "{\"contract_ack\":true,\"daily_checkin_mentor\":\"Assistant Principal\",\"family_support_plan\":\"Daily point-sheet review at home with athletics coach alignment.\",\"review_date\":\"" + today.plusDays(21) + "\",\"target_behavior_goal\":\"Demonstrate safe conflict resolution in gym and hallways for 20 consecutive days.\"}"},
            {"SC2-INC-2026-015", "bus_conduct_slip", "auto_trigger", "completed",
                "{\"bus_violation_type\":\"Refusal to Follow Driver Directions\",\"driver_statement\":\"Opened emergency-adjacent window during rain after reminder; moved behind driver.\",\"route_number\":\"Route 14\",\"seat_reassigned\":\"yes\"}"},
            {"SC2-INC-2026-018", "bullying_harassment_investigation", "auto_trigger", "completed",
                "{\"investigation_summary\":\"Counselor met with lunch table group; structured seating and daily adult check-ins put in place.\",\"reported_pattern\":\"Verbal / Relational\",\"safety_plan_created\":\"yes\",\"target_family_notified_on\":\"" + today.minusDays(11) + "\",\"witnesses_interviewed\":\"yes\"}"},
            {"SC2-INC-2026-023", "bus_conduct_slip", "auto_trigger", "completed",
                "{\"bus_violation_type\":\"Peer Conflict on Bus\",\"driver_statement\":\"Blocked aisle near stop 4; driver intervened immediately and logged referral.\",\"route_number\":\"Route 03\",\"seat_reassigned\":\"yes\"}"},
            {"SC2-INC-2026-023", "bullying_harassment_investigation", "auto_trigger", "pending",
                "{\"reported_pattern\":\"Verbal / Relational\",\"safety_plan_created\":\"yes\",\"witnesses_interviewed\":\"yes\"}"}
        };

        for (Object[] inf : incForms) {
            Long incId = incidentIdByNum.get((String) inf[0]);
            Long tid = templateIds.get((String) inf[1]);
            if (incId == null || tid == null) {
                continue;
            }
            boolean completed = "completed".equals(inf[3]);
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.discipline_incident_forms
                                WHERE incident_id = ? AND template_id = ?
                            )
                                INSERT INTO dbo.discipline_incident_forms (
                                    incident_id, template_id, template_version, trigger_source,
                                    status, responses_json, completed_by_user_id, completed_at
                                )
                                VALUES (?, ?, 1, ?, ?, ?, ?, ?)
                            """)
                    .params(
                            incId, tid,
                            incId, tid, inf[2], inf[3], inf[4],
                            nullableLong(completed ? ctx.schoolAdminId() : null),
                            nullableTimestamp(completed ? utc(now.minus(3, ChronoUnit.DAYS)) : null))
                    .update();
        }

        // 2e. 2 realistic Michigan PA 394 (MCL 380.1307-1307h) Seclusion & Restraint records
        Long restraintIncId = incidentIdByNum.get("SC2-INC-2026-013");
        StudentRow restraintStu = incidentStudentByNum.get("SC2-INC-2026-013");
        if (restraintIncId != null && restraintStu != null) {
            Instant occ = today.minusDays(15).atTime(LocalTime.of(9, 42)).atZone(DISTRICT_ZONE).toInstant();
            Instant end = occ.plus(6, ChronoUnit.MINUTES);
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.seclusion_restraint_events
                                WHERE discipline_incident_id = ?
                            )
                                INSERT INTO dbo.seclusion_restraint_events (
                                    student_id, school_id, discipline_incident_id, event_kind,
                                    occurred_at, ended_at, duration_minutes,
                                    prohibited_practice_flagged, prohibited_practice_kind,
                                    continuous_observation_verified, observer_user_id,
                                    emergency_justification, parent_verbal_notice_at,
                                    written_report_due_on, written_report_sent_at,
                                    debrief_completed_on, debrief_notes, eip_required, recorded_by_user_id
                                )
                                VALUES (
                                    ?, ?, ?, N'emergency_restraint',
                                    ?, ?, 6,
                                    0, NULL,
                                    1, ?,
                                    N'Imminent physical danger to classmates after wooden chair was thrown in classroom; CPI-trained staff used brief standing transport hold only until immediate threat ceased.',
                                    ?, ?, ?,
                                    ?, N'Multidisciplinary staff and guardian debrief completed within 48 hours; proactive sensory break cues and Emergency Intervention Plan initiated.',
                                    1, ?
                                )
                            """)
                    .params(
                            restraintIncId,
                            restraintStu.id(), restraintStu.schoolId(), restraintIncId,
                            utc(occ), utc(end), ctx.schoolAdminId(),
                            utc(end.plus(40, ChronoUnit.MINUTES)),
                            Date.valueOf(today.minusDays(14)),
                            utc(end.plus(4, ChronoUnit.HOURS)),
                            Date.valueOf(today.minusDays(13)),
                            ctx.schoolAdminId())
                    .update();
        }

        Long seclusionIncId = incidentIdByNum.get("SC2-INC-2026-019");
        StudentRow seclusionStu = incidentStudentByNum.get("SC2-INC-2026-019");
        if (seclusionIncId != null && seclusionStu != null) {
            Instant occ = today.minusDays(10).atTime(LocalTime.of(11, 14)).atZone(DISTRICT_ZONE).toInstant();
            Instant end = occ.plus(9, ChronoUnit.MINUTES);
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.seclusion_restraint_events
                                WHERE discipline_incident_id = ?
                            )
                                INSERT INTO dbo.seclusion_restraint_events (
                                    student_id, school_id, discipline_incident_id, event_kind,
                                    occurred_at, ended_at, duration_minutes,
                                    prohibited_practice_flagged, prohibited_practice_kind,
                                    continuous_observation_verified, observer_user_id,
                                    emergency_justification, parent_verbal_notice_at,
                                    written_report_due_on, written_report_sent_at,
                                    debrief_completed_on, debrief_notes, eip_required, recorded_by_user_id
                                )
                                VALUES (
                                    ?, ?, ?, N'emergency_seclusion',
                                    ?, ?, 9,
                                    0, NULL,
                                    1, ?,
                                    N'Student attempted repeated physical strikes in crowded corridor; guided to supervised de-escalation room with continuous visual monitoring until safe calm restored.',
                                    ?, ?, ?,
                                    ?, N'Same-day verbal parent call and written PA 394 notice sent; counselor debriefed triggers and updated hallway transition plan.',
                                    0, ?
                                )
                            """)
                    .params(
                            seclusionIncId,
                            seclusionStu.id(), seclusionStu.schoolId(), seclusionIncId,
                            utc(occ), utc(end), ctx.counselorId(),
                            utc(end.plus(30, ChronoUnit.MINUTES)),
                            Date.valueOf(today.minusDays(9)),
                            utc(end.plus(3, ChronoUnit.HOURS)),
                            Date.valueOf(today.minusDays(8)),
                            ctx.schoolAdminId())
                    .update();
        }
    }

    // ---- 3. PBIS, School Store & CICO (V091) -------------------------------------------------------

    private static void seedPbisStoreAndCico(SeedContext ctx) {
        JdbcClient db = ctx.db();
        LocalDate today = ctx.today();
        Instant now = ctx.now();

        // 3a. 5 school-wide PBIS expectations at both HS and Elementary
        Object[][] expectations = {
            {"RESPECT", "Respect", "Listen actively, honor differences, and treat peers and staff with courtesy.", 2, "teal", 10},
            {"RESPONSIBILITY", "Responsibility", "Arrive prepared, complete learning tasks, and care for shared spaces.", 2, "blue", 20},
            {"SAFETY", "Safety", "Keep hands and feet to self, follow lab and hallway procedures, and report hazards.", 2, "emerald", 30},
            {"KINDNESS", "Kindness", "Include others, offer help proactively, and build a welcoming school community.", 3, "amber", 40},
            {"PERSEVERANCE", "Perseverance", "Stay focused through challenging work, seek feedback, and celebrate growth.", 3, "indigo", 50}
        };

        long[] schoolIds = ctx.hsId() == ctx.elemId() ? new long[] {ctx.hsId()} : new long[] {ctx.hsId(), ctx.elemId()};
        Map<Long, List<Long>> expectationIdsBySchool = new LinkedHashMap<>();
        for (long sid : schoolIds) {
            List<Long> expIds = new ArrayList<>();
            for (Object[] e : expectations) {
                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.pbis_expectations
                                    WHERE school_id = ? AND code = ?
                                )
                                    INSERT INTO dbo.pbis_expectations (
                                        school_id, code, label, description, default_points,
                                        badge_color, sort_order, active
                                    )
                                    VALUES (?, ?, ?, ?, ?, ?, ?, 1)
                                """)
                        .params(sid, e[0], sid, e[0], e[1], e[2], e[3], e[4], e[5])
                        .update();
                Long eid = db.sql("SELECT TOP (1) id FROM dbo.pbis_expectations WHERE school_id = ? AND code = ?")
                        .params(sid, e[0]).query(Long.class).single();
                expIds.add(eid);
            }
            expectationIdsBySchool.put(sid, expIds);
        }

        // 3b. 10 school store rewards (5 HS + 5 Elementary)
        Object[][] storeItems = {
            {ctx.hsId(), "Homework Pass", "privilege", "Redeem for one excused daily practice assignment in a participating class.", 25, 45},
            {ctx.hsId(), "School Hoodie", "merchandise", "Alder Ridge High School fleece spirit hoodie from the student store.", 120, 15},
            {ctx.hsId(), "Front-of-Line Lunch Pass", "privilege", "Skip the main lunch line with one friend for a full week.", 20, 60},
            {ctx.hsId(), "Study Lounge Priority Pass", "privilege", "Reserved quiet commons table during advisory and lunch periods.", 35, 30},
            {ctx.hsId(), "Hot Cocoa & Snack Voucher", "treat", "Redeem at the Friday morning student leadership cart.", 15, 50},
            {ctx.elemId(), "Lunch with Principal", "experience", "Special VIP lunch table with the principal and a friend.", 50, 12},
            {ctx.elemId(), "Art Supply Kit", "merchandise", "Colored pencils, sketchbook, and watercolor marker bundle.", 45, 25},
            {ctx.elemId(), "Extra Recess Class Pass", "privilege", "Earn 15 extra minutes of supervised outdoor play for your homeroom.", 75, 10},
            {ctx.elemId(), "Line Leader for a Week", "privilege", "Lead your class transitions and hold the morning greeting sign.", 20, 30},
            {ctx.elemId(), "Book Fair Voucher ($5)", "merchandise", "Redeemable toward any paperback book at the Cedar Creek book fair.", 40, 28}
        };

        Map<Long, List<Long>> storeIdsBySchool = new LinkedHashMap<>();
        for (Object[] item : storeItems) {
            long sid = (Long) item[0];
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.pbis_store_items
                                WHERE school_id = ? AND title = ?
                            )
                                INSERT INTO dbo.pbis_store_items (
                                    school_id, title, category, description, point_cost, stock_qty, active
                                )
                                VALUES (?, ?, ?, ?, ?, ?, 1)
                            """)
                    .params(sid, item[1], sid, item[1], item[2], item[3], item[4], item[5])
                    .update();
            Long itemId = db.sql("SELECT TOP (1) id FROM dbo.pbis_store_items WHERE school_id = ? AND title = ?")
                    .params(sid, item[1]).query(Long.class).single();
            storeIdsBySchool.computeIfAbsent(sid, k -> new ArrayList<>()).add(itemId);
        }

        // 3c. 60 daily Check-In/Check-Out (CICO) check-ins across 12 Tier 2 students over the last 2 weeks
        Map<Long, Long> cicoPlanByStudent = new HashMap<>();
        db.sql("""
                        SELECT student_id, id
                        FROM dbo.mtss_intervention_plans
                        WHERE school_year_id = ? AND domain = N'behavior_cico' AND status = N'active'
                        """)
                .param(ctx.yearId())
                .query((rs, n) -> {
                    cicoPlanByStudent.putIfAbsent(rs.getLong("student_id"), rs.getLong("id"));
                    return null;
                }).list();

        List<LocalDate> recentWeekdays = recentInstructionalWeekdays(today, 5);
        List<StudentRow> cicoStudents = new ArrayList<>();
        for (int i = 0; i < Math.min(6, ctx.elemStudents().size()); i++) {
            cicoStudents.add(ctx.elemStudents().get((i * 3) % ctx.elemStudents().size()));
        }
        for (int i = 0; i < Math.min(6, ctx.hsStudents().size()); i++) {
            StudentRow s = ctx.hsStudents().get((i * 4) % ctx.hsStudents().size());
            if (cicoStudents.stream().noneMatch(existing -> existing.id() == s.id())) {
                cicoStudents.add(s);
            }
        }

        String[] cicoNotes = {
            "Strong morning check-in; met daily respect and focus goals.",
            "Used break pass appropriately during math block and finished strong.",
            "Positive peer collaboration in afternoon lab; guardian reviewed sheet.",
            "Needed one reminder during transitions; responded quickly to feedback.",
            "Exceeded daily point goal and earned bonus PBIS recognition."
        };

        for (int si = 0; si < cicoStudents.size(); si++) {
            StudentRow stu = cicoStudents.get(si);
            Long mtssPlanId = cicoPlanByStudent.get(stu.id());
            for (int di = 0; di < recentWeekdays.size(); di++) {
                LocalDate day = recentWeekdays.get(di);
                int seed = si * 7 + di * 3;
                int p1 = 2;
                int p2 = (seed % 5 == 0) ? 1 : 2;
                int p3 = (seed % 4 == 0) ? 1 : 2;
                int p4 = (seed % 6 == 0) ? 1 : 2;
                int p5 = 2;
                int earned = p1 + p2 + p3 + p4 + p5;
                int possible = 10;
                boolean goalMet = earned * 100 >= possible * 80;

                String periodScoresJson = "["
                        + "{\"period\":\"Morning Arrival\",\"earned\":" + p1 + ",\"possible\":2,\"note\":\"Checked in on time\"},"
                        + "{\"period\":\"Block 1 / ELA\",\"earned\":" + p2 + ",\"possible\":2},"
                        + "{\"period\":\"Block 2 / Math\",\"earned\":" + p3 + ",\"possible\":2},"
                        + "{\"period\":\"Lunch & Transitions\",\"earned\":" + p4 + ",\"possible\":2},"
                        + "{\"period\":\"Afternoon Block\",\"earned\":" + p5 + ",\"possible\":2,\"note\":\"Strong finish\"}"
                        + "]";

                Instant morningIn = day.atTime(LocalTime.of(8, 5)).atZone(DISTRICT_ZONE).toInstant();
                Instant afternoonOut = day.atTime(LocalTime.of(14, 48)).atZone(DISTRICT_ZONE).toInstant();
                LocalDate guardianSigned = (seed % 4 != 0) ? day : null;

                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.pbis_cico_checkins
                                    WHERE student_id = ? AND checkin_date = ?
                                )
                                    INSERT INTO dbo.pbis_cico_checkins (
                                        student_id, school_id, school_year_id, mtss_plan_id,
                                        checkin_date, daily_goal_pct,
                                        morning_checked_in_at, afternoon_checked_out_at,
                                        period_scores_json, points_earned, points_possible,
                                        goal_met, guardian_signed_on, notes, recorded_by_user_id
                                    )
                                    VALUES (?, ?, ?, ?, ?, 80.00, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                                """)
                        .params(
                                stu.id(), Date.valueOf(day),
                                stu.id(), stu.schoolId(), ctx.yearId(), nullableLong(mtssPlanId),
                                Date.valueOf(day), utc(morningIn), utc(afternoonOut),
                                periodScoresJson, earned, possible,
                                goalMet ? 1 : 0, nullableDate(guardianSigned),
                                cicoNotes[seed % cicoNotes.length], ctx.counselorId())
                        .update();
            }
        }

        // 3d. 360+ append-only PBIS point ledger awards & store redemptions across scaled students (THROW 52091 safe)
        Integer existingLedgerCount = db.sql(
                        "SELECT COUNT(*) FROM dbo.pbis_point_ledger WHERE school_year_id = ?")
                .param(ctx.yearId()).query(Integer.class).single();
        if (existingLedgerCount != null && existingLedgerCount < 350) {
            String[] locations = {"classroom", "hallway", "cafeteria", "playground", "library", "bus"};
            String[] earnNotes = {
                "Helped organize lab supplies and assisted a classmate without being asked.",
                "Demonstrated calm leadership during hallway transition and greeted peers warmly.",
                "Persisted through multi-step word problems and explained strategy to group.",
                "Cleaned shared lunch table and modeled respectful cafeteria expectations.",
                "Arrived prepared with charged Chromebook and supported a new transfer student.",
                "Showed kindness during group project by ensuring every teammate had a voice."
            };
            Map<Long, Integer> earnedByStudent = new HashMap<>();

            int earnRows = 330;
            for (int i = 0; i < earnRows; i++) {
                StudentRow stu = ctx.allStudents().get(i % ctx.allStudents().size());
                List<Long> expIds = expectationIdsBySchool.getOrDefault(stu.schoolId(),
                        expectationIdsBySchool.values().iterator().next());
                Long expId = expIds.get(i % expIds.size());
                int pts = (i % 5 == 0) ? 5 : ((i % 3 == 0) ? 3 : 2);
                long awarder = ctx.staffUserIds().get(i % ctx.staffUserIds().size());
                Instant awardedAt = now.minus(1 + (i % 24), ChronoUnit.DAYS)
                        .minus((i * 29L) % 420, ChronoUnit.MINUTES);

                db.sql("""
                                INSERT INTO dbo.pbis_point_ledger (
                                    student_id, school_id, school_year_id, entry_type,
                                    points_delta, expectation_id, store_item_id,
                                    location_code, note, awarded_by_user_id, created_at
                                )
                                VALUES (?, ?, ?, N'earn', ?, ?, NULL, ?, ?, ?, ?)
                                """)
                        .params(
                                stu.id(), stu.schoolId(), ctx.yearId(),
                                pts, expId, locations[i % locations.length],
                                earnNotes[i % earnNotes.length], awarder, utc(awardedAt))
                        .update();
                earnedByStudent.merge(stu.id(), pts, Integer::sum);
            }

            // 30 realistic school store redemptions (spend entries) for students with ample earned balance
            int spendCount = 0;
            for (int i = 0; i < ctx.allStudents().size() && spendCount < 30; i++) {
                StudentRow stu = ctx.allStudents().get(i);
                int bal = earnedByStudent.getOrDefault(stu.id(), 0);
                if (bal < 8) {
                    continue;
                }
                List<Long> schoolStore = storeIdsBySchool.getOrDefault(stu.schoolId(),
                        storeIdsBySchool.values().iterator().next());
                Long itemId = schoolStore.get(spendCount % schoolStore.size());
                int spendPts = Math.min(bal - 2, 5 + (spendCount % 4));
                Instant redeemedAt = now.minus(1 + (spendCount % 10), ChronoUnit.DAYS);

                db.sql("""
                                INSERT INTO dbo.pbis_point_ledger (
                                    student_id, school_id, school_year_id, entry_type,
                                    points_delta, expectation_id, store_item_id,
                                    location_code, note, awarded_by_user_id, created_at
                                )
                                VALUES (?, ?, ?, N'spend', ?, NULL, ?, N'school_store', N'Redeemed PBIS school store reward.', ?, ?)
                                """)
                        .params(
                                stu.id(), stu.schoolId(), ctx.yearId(),
                                -spendPts, itemId, ctx.schoolAdminId(), utc(redeemedAt))
                        .update();
                spendCount++;
            }
        }
    }

    // ---- 4. MTSS Groups, Progress Probes, EWS, Sync Hub (V097) & Assessments (V058) ----------------

    private static void seedMtssGroupsSyncAndAssessments(SeedContext ctx) {
        JdbcClient db = ctx.db();
        LocalDate today = ctx.today();
        Instant now = ctx.now();

        // 4a. Expand active MTSS intervention plans (36+ plans across 6 domains, including 8 K-3 RBG3 IRIP plans)
        record PlanTemplate(
                String domain,
                String tier,
                boolean elemOnly,
                String iripFocus,
                String structuredLitFocus,
                String goal,
                String strategy,
                String metricName,
                String metricUnit,
                BigDecimal baseline,
                BigDecimal target,
                int count) {}

        List<PlanTemplate> planTemplates = List.of(
                new PlanTemplate("reading_irip", "tier_3", true, "phonics",
                        "Explicit systematic phonics decoding, CVCe/vowel-team blending, and decodable text fluency",
                        "Increase oral reading fluency and phonics decoding accuracy to grade-level benchmark.",
                        "Daily 35-minute Orton-Gillingham small-group phonics & Read-at-Home family packet.",
                        "DIBELS ORF", "WCPM", new BigDecimal("42.00"), new BigDecimal("78.00"), 8),
                new PlanTemplate("reading_general", "tier_2", true, null, null,
                        "Improve reading fluency and comprehension accuracy to 85% on biweekly passages.",
                        "Guided repeated reading and vocabulary mapping 3x/week in literacy studio.",
                        "Fluency Benchmark", "WCPM", new BigDecimal("74.00"), new BigDecimal("105.00"), 7),
                new PlanTemplate("math", "tier_2", false, null, null,
                        "Achieve 80% mastery on foundational linear equations and fraction operations.",
                        "Small-group worked-example math lab 3x/week with concrete-representational scaffolds.",
                        "Algebra Foundations Probe", "%", new BigDecimal("54.00"), new BigDecimal("82.00"), 7),
                new PlanTemplate("social_emotional", "tier_2", false, null, null,
                        "Maintain 85%+ assignment completion using weekly planner and chunking checklist.",
                        "Executive functioning small-group coaching on prioritization and binder audits.",
                        "Task Initiation & Completion", "%", new BigDecimal("58.00"), new BigDecimal("88.00"), 7),
                new PlanTemplate("behavior_cico", "tier_2", true, null, null,
                        "Meet 80%+ daily Check-In/Check-Out point sheet goal across 4 consecutive weeks.",
                        "Daily morning greeting, period point sheet, and afternoon celebration check-out.",
                        "Daily CICO Goal Rate", "%", new BigDecimal("64.00"), new BigDecimal("85.00"), 7),
                new PlanTemplate("attendance_support", "tier_3", false, null, null,
                        "Sustain 92%+ weekly attendance and eliminate unexcused first-hour tardies.",
                        "Morning mentor greeting, barrier check-in, and biweekly family attendance coaching.",
                        "Weekly Attendance Rate", "%", new BigDecimal("76.00"), new BigDecimal("92.00"), 6));

        int studentCursor = 0;
        for (PlanTemplate pt : planTemplates) {
            List<StudentRow> pool;
            if ("reading_irip".equals(pt.domain())) {
                pool = ctx.k3Students();
            } else if (pt.elemOnly()) {
                pool = ctx.elemStudents();
            } else {
                pool = ctx.hsStudents();
            }
            for (int i = 0; i < pt.count() && i < pool.size(); i++) {
                StudentRow stu = pool.get((studentCursor + i) % pool.size());
                boolean isIrip = "reading_irip".equals(pt.domain());
                long leadUserId = ctx.counselorUserIds().get((studentCursor + i) % ctx.counselorUserIds().size());
                LocalDate startDate = YEAR_START.plusDays(18);

                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.mtss_intervention_plans
                                    WHERE student_id = ? AND school_year_id = ? AND domain = ?
                                )
                                    INSERT INTO dbo.mtss_intervention_plans (
                                        student_id, school_id, school_year_id, tier, domain, status,
                                        goal_statement, strategy_summary, classroom_supports_summary,
                                        applies_to_host_schools, metric_name, metric_unit,
                                        baseline_score, target_score, monitoring_cadence_days,
                                        starts_on, target_end_on,
                                        irip_identified_on, irip_parent_notified_on, irip_read_at_home_provided,
                                        irip_focus_area, irip_teacher_signed_on, irip_principal_signed_on,
                                        irip_parent_signed_on, structured_literacy_focus, lead_user_id
                                    )
                                    VALUES (
                                        ?, ?, ?, ?, ?, N'active',
                                        ?, ?, N'Chunked directions, visual anchor charts, and biweekly family progress summary.',
                                        0, ?, ?,
                                        ?, ?, 14,
                                        ?, ?,
                                        ?, ?, ?,
                                        ?, ?, ?,
                                        ?, ?, ?
                                    )
                                """)
                        .params(
                                stu.id(), ctx.yearId(), pt.domain(),
                                stu.id(), stu.schoolId(), ctx.yearId(), pt.tier(), pt.domain(),
                                pt.goal(), pt.strategy(), pt.metricName(), pt.metricUnit(),
                                pt.baseline(), pt.target(),
                                Date.valueOf(startDate), Date.valueOf(LocalDate.of(2027, 5, 28)),
                                nullableDate(isIrip ? startDate.minusDays(8) : null),
                                nullableDate(isIrip ? startDate.minusDays(3) : null),
                                isIrip ? 1 : 0,
                                nullableText(pt.iripFocus()),
                                nullableDate(isIrip ? startDate : null),
                                nullableDate(isIrip ? startDate.plusDays(1) : null),
                                nullableDate(isIrip ? startDate.plusDays(3) : null),
                                nullableText(pt.structuredLitFocus()),
                                leadUserId)
                        .update();
            }
            studentCursor += 3;
        }

        // 4b. 6 active Tier 2/3 small groups (dbo.mtss_intervention_groups) — preserving any existing group
        Object[][] groups = {
            {ctx.elemId(), "Cedar Creek Reading Fluency Studio", "tier_2", "reading_general", "Tue/Thu 09:30", "Room 108", 30},
            {ctx.elemId(), "Cedar Creek Phonics & IRIP Intensive", "tier_3", "reading_irip", "Mon-Fri 10:15", "Literacy Lab B", 35},
            {ctx.hsId(), "Alder Ridge Algebra Foundations Lab", "tier_2", "math", "Mon/Wed/Fri 14:15", "Room 214", 40},
            {ctx.hsId(), "Alder Ridge Executive Functioning Cohort", "tier_2", "social_emotional", "Tue/Thu 13:20", "Counseling Rm A", 30},
            {ctx.elemId(), "Cedar Creek Check-In/Check-Out Mentors", "tier_2", "behavior_cico", "Daily 08:05 & 14:45", "Support Suite", 15},
            {ctx.hsId(), "Alder Ridge Attendance Recovery Circle", "tier_3", "attendance_support", "Mon/Wed 08:00", "Success Center", 25}
        };

        Map<String, Long> groupIdByDomain = new LinkedHashMap<>();
        for (int i = 0; i < groups.length; i++) {
            Object[] g = groups[i];
            long leadId = ctx.counselorUserIds().get(i % ctx.counselorUserIds().size());
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.mtss_intervention_groups
                                WHERE school_id = ? AND school_year_id = ? AND group_name = ?
                            )
                                INSERT INTO dbo.mtss_intervention_groups (
                                    school_id, school_year_id, group_name, tier, domain,
                                    schedule_label, room_label, planned_minutes, lead_user_id, active
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 1)
                            """)
                    .params(
                            g[0], ctx.yearId(), g[1],
                            g[0], ctx.yearId(), g[1], g[2], g[3], g[4], g[5], g[6], leadId)
                    .update();

            Long gid = db.sql("""
                            SELECT TOP (1) id FROM dbo.mtss_intervention_groups
                            WHERE school_id = ? AND school_year_id = ? AND group_name = ? ORDER BY id ASC
                            """)
                    .params(g[0], ctx.yearId(), g[1]).query(Long.class).single();
            groupIdByDomain.put((String) g[3], gid);
        }

        // 4c. 42+ group memberships (dbo.mtss_group_members) & 140+ progress points (dbo.mtss_progress_points)
        record ActivePlanRow(
                long id, long studentId, String domain, BigDecimal baseline, BigDecimal target, long leadUserId) {}
        List<ActivePlanRow> activePlans = db.sql("""
                        SELECT id, student_id, domain, baseline_score, target_score, lead_user_id
                        FROM dbo.mtss_intervention_plans
                        WHERE school_year_id = ? AND status = N'active'
                        ORDER BY id ASC
                        """)
                .param(ctx.yearId())
                .query((rs, n) -> new ActivePlanRow(
                        rs.getLong("id"),
                        rs.getLong("student_id"),
                        rs.getString("domain"),
                        rs.getBigDecimal("baseline_score"),
                        rs.getBigDecimal("target_score"),
                        rs.getLong("lead_user_id")))
                .list();

        Map<Long, Integer> membersPerGroup = new HashMap<>();
        String[] probeNotes = {
            "Consistent participation in small group; applied decoding strategy independently.",
            "Steady upward progress toward biweekly aimline; shared update with family.",
            "Slight plateau on multi-step prompts; added extra guided modeling this week.",
            "Exceeded aimline target on timed check; ready to review goal growth at next team meeting."
        };

        for (int pi = 0; pi < activePlans.size(); pi++) {
            ActivePlanRow plan = activePlans.get(pi);
            Long gid = groupIdByDomain.get(plan.domain());
            if (gid != null && membersPerGroup.getOrDefault(gid, 0) < 8) {
                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.mtss_group_members
                                    WHERE group_id = ? AND plan_id = ? AND active = 1
                                )
                                    INSERT INTO dbo.mtss_group_members (group_id, plan_id, student_id, active)
                                    VALUES (?, ?, ?, 1)
                                """)
                        .params(gid, plan.id(), gid, plan.id(), plan.studentId())
                        .update();
                membersPerGroup.merge(gid, 1, Integer::sum);
            }

            BigDecimal base = plan.baseline() != null ? plan.baseline() : new BigDecimal("55.00");
            BigDecimal tgt = plan.target() != null ? plan.target() : new BigDecimal("85.00");
            BigDecimal span = tgt.subtract(base);

            // 4 biweekly progress probes over the last 8 weeks
            for (int w = 0; w < 4; w++) {
                LocalDate recOn = today.minusDays(49L - (w * 14L));
                BigDecimal frac = BigDecimal.valueOf((w + 1) * 0.18 + ((pi % 3) * 0.04));
                BigDecimal aimline = base.add(span.multiply(BigDecimal.valueOf((w + 1) * 0.20)))
                        .setScale(2, RoundingMode.HALF_UP);
                BigDecimal score = base.add(span.multiply(frac)).setScale(2, RoundingMode.HALF_UP);
                String trend;
                int cmp = score.compareTo(aimline);
                if (cmp > 0) {
                    trend = "above_aimline";
                } else if (cmp == 0) {
                    trend = "on_aimline";
                } else if (w == 2 && pi % 5 == 0) {
                    trend = "flat";
                } else {
                    trend = "below_aimline";
                }

                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.mtss_progress_points
                                    WHERE plan_id = ? AND recorded_on = ?
                                )
                                    INSERT INTO dbo.mtss_progress_points (
                                        plan_id, student_id, recorded_on, score_value,
                                        target_aimline_value, trend_status, observation_note, recorded_by_user_id
                                    )
                                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                                """)
                        .params(
                                plan.id(), Date.valueOf(recOn),
                                plan.id(), plan.studentId(), Date.valueOf(recOn),
                                score, aimline, trend, probeNotes[(pi + w) % probeNotes.length],
                                plan.leadUserId())
                        .update();
            }
        }

        // 4d. Counseling EWS thresholds (District + HS + Elementary)
        Object[][] thresholds = {
            {null, 1000, 500, 3, 5, 2, "1.00", 2, 1, "0.500"},
            {ctx.hsId(), 1000, 600, 3, 6, 2, "1.00", 2, 1, "0.450"},
            {ctx.elemId(), 1000, 500, 3, 4, 1, "0.50", 1, 1, "0.500"}
        };
        for (Object[] th : thresholds) {
            Long sid = (Long) th[0];
            if (sid == null) {
                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.counseling_ews_thresholds
                                    WHERE school_id IS NULL AND school_year_id = ?
                                )
                                    INSERT INTO dbo.counseling_ews_thresholds (
                                        school_id, school_year_id, chronic_absence_high_bps, chronic_absence_mod_bps,
                                        unexcused_streak_days, tardy_count_20d, behavior_major_high,
                                        behavior_removal_days_high, failing_courses_high, failing_courses_mod,
                                        gpa_drop_threshold
                                    )
                                    VALUES (NULL, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                                """)
                        .params(ctx.yearId(), ctx.yearId(), th[1], th[2], th[3], th[4], th[5],
                                new BigDecimal((String) th[6]), th[7], th[8], new BigDecimal((String) th[9]))
                        .update();
            } else {
                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.counseling_ews_thresholds
                                    WHERE school_id = ? AND school_year_id = ?
                                )
                                    INSERT INTO dbo.counseling_ews_thresholds (
                                        school_id, school_year_id, chronic_absence_high_bps, chronic_absence_mod_bps,
                                        unexcused_streak_days, tardy_count_20d, behavior_major_high,
                                        behavior_removal_days_high, failing_courses_high, failing_courses_mod,
                                        gpa_drop_threshold
                                    )
                                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                                """)
                        .params(sid, ctx.yearId(), sid, ctx.yearId(), th[1], th[2], th[3], th[4], th[5],
                                new BigDecimal((String) th[6]), th[7], th[8], new BigDecimal((String) th[9]))
                        .update();
            }
        }

        // 4e. 80 student counselor assignments (respecting ux_student_counselor_primary_open)
        String[] reasons = {"academy_cohort", "sibling_alignment", "special_program", "manual_override"};
        int assignLimit = Math.min(80, ctx.allStudents().size());
        for (int i = 0; i < assignLimit; i++) {
            StudentRow stu = ctx.allStudents().get(i);
            long counselorUserId = ctx.counselorUserIds().get(i % ctx.counselorUserIds().size());
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.student_counselor_assignments
                                WHERE student_id = ? AND school_year_id = ?
                                  AND active = 1 AND is_primary = 1 AND effective_to IS NULL
                            )
                                INSERT INTO dbo.student_counselor_assignments (
                                    student_id, school_id, school_year_id, counselor_user_id,
                                    is_primary, assignment_reason, effective_from, notes, active, assigned_by_user_id
                                )
                                VALUES (?, ?, ?, ?, 1, ?, ?, N'2026-27 caseload alignment.', 1, ?)
                            """)
                    .params(
                            stu.id(), ctx.yearId(),
                            stu.id(), stu.schoolId(), ctx.yearId(), counselorUserId,
                            reasons[i % reasons.length], Date.valueOf(YEAR_START), ctx.schoolAdminId())
                    .update();
        }

        // 4f. 15 Tier-3 AES-256-GCM encrypted counseling confidential notes
        String[][] counselingNotes = {
            {"individual_session", "Academic Stress & Study Routine Check-In",
                "Met individually to review Q1 exam schedule and build a manageable nightly homework block. Student identified quiet media center time as a helpful protective factor."},
            {"individual_session", "Peer Transition & New-Student Adjustment",
                "Checked in regarding social adjustment following fall transfer. Student joined robotics club and reports stronger peer connection during lunch."},
            {"family_sensitive", "Family Transition & Morning Routine Support",
                "Guardian shared temporary morning transportation schedule change. Coordinated flexible morning check-in pass with front desk and homeroom teacher."},
            {"individual_session", "Test Anxiety Coping Strategies",
                "Practiced paced breathing and chunking strategies prior to upcoming benchmark assessment. Student comfortable asking teacher for clarifying examples."},
            {"external_clinician_consult", "Community Therapist Coordination (Signed ROI)",
                "Held brief phone consult with community clinician under active parent release. Aligned school break-pass language with home coping strategies."},
            {"crisis_risk_assessment", "Preventive Well-Being Screen & Safety Plan",
                "Completed structured well-being check following teacher concern; low acute risk identified. Collaborative coping card and guardian follow-up completed same day."},
            {"individual_session", "Attendance Goal Setting & Mentor Match",
                "Reviewed attendance trend together and identified morning alarm barrier. Paired student with preferred staff mentor for Monday/Wednesday greetings."},
            {"family_sensitive", "Caregiver Medical Leave Support Check-In",
                "Family requested quiet academic flexibility during relative's hospital recovery. Shared non-confidential pacing plan with classroom teachers."},
            {"individual_session", "Postsecondary Pathway & Scholarship Planning",
                "Explored skilled-trades apprenticeship and community college dual-enrollment timelines. Student excited to attend spring career fair."},
            {"individual_session", "Conflict Resolution Skill Coaching",
                "Role-played assertive communication scripts following peer disagreement in hallway. Student demonstrated reflective problem solving."},
            {"external_clinician_consult", "Pediatric Sleep Hygiene Alignment",
                "Reviewed daytime fatigue supports recommended by family provider with parent consent. Adjusted advisory check-in to monitor energy and focus."},
            {"individual_session", "Executive Functioning & Binder Reset",
                "Organized digital folders and color-coded assignment tracker for core courses. Student committed to Friday afternoon counselor check-in."},
            {"family_sensitive", "Housing Stability Resource Coordination",
                "Connected family with district stability liaison for bus routing continuity and weekend pantry pack enrollment."},
            {"individual_session", "Restorative Re-Entry Debrief",
                "Completed return-to-class check-in focusing on classroom belonging and early self-advocacy cues when feeling overwhelmed."},
            {"mandated_report_log", "Consultation & Protective Documentation Log",
                "Documented required administrative consultation and confirmation reference number per Michigan Child Protection Law protocol; student safety plan active."}
        };

        for (int i = 0; i < counselingNotes.length; i++) {
            StudentRow stu = ctx.allStudents().get((i * 5) % ctx.allStudents().size());
            String noteType = counselingNotes[i][0];
            String title = counselingNotes[i][1];
            String plaintext = counselingNotes[i][2];
            String slug = ctx.districtSlug().trim().toLowerCase(Locale.ROOT);
            String aad = slug + "|" + stu.id() + "|" + stu.schoolId() + "|" + noteType;
            String ciphertext = encryptEnvelope(
                    COUNSELING_CONFORMANCE_KEK_LABEL, DEFAULT_KEK_VERSION, COUNSELING_CRYPTO_PURPOSE,
                    slug, aad, plaintext);

            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.counseling_confidential_notes
                                WHERE student_id = ? AND title = ?
                            )
                                INSERT INTO dbo.counseling_confidential_notes (
                                    student_id, school_id, note_type, title,
                                    body_ciphertext, kek_version, author_user_id
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?)
                            """)
                    .params(
                            stu.id(), title,
                            stu.id(), stu.schoolId(), noteType, title,
                            ciphertext, DEFAULT_KEK_VERSION, ctx.counselorId())
                    .update();
        }

        // 4g. MTSS Data Sync Hub: 3 profiles + 8 completed sync runs (V097)
        Object[][] syncProfiles = {
            {"Legacy SIS Roster Sync", "roster_oneroster",
                "{\"studentIdColumn\":\"sourcedId\",\"firstNameColumn\":\"givenName\",\"lastNameColumn\":\"familyName\",\"gradeColumn\":\"grades\",\"schoolCodeColumn\":\"schoolCode\"}"},
            {"NWEA MAP Screener Import", "screener_nwea",
                "{\"studentIdColumn\":\"sis_id\",\"testDateColumn\":\"test_date\",\"subjectColumn\":\"subject\",\"scaleScoreColumn\":\"rit_score\",\"percentileColumn\":\"percentile\"}"},
            {"i-Ready Diagnostic Import", "screener_iready",
                "{\"studentIdColumn\":\"sis_id\",\"testDateColumn\":\"test_date\",\"subjectColumn\":\"subject\",\"scaleScoreColumn\":\"scale_score\",\"placementColumn\":\"placement\"}"}
        };

        Map<String, Long> profileIds = new LinkedHashMap<>();
        for (Object[] sp : syncProfiles) {
            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.mtss_sync_profiles WHERE profile_name = ?)
                                INSERT INTO dbo.mtss_sync_profiles (
                                    profile_name, source_kind, mapping_json, active, created_by_user_id
                                )
                                VALUES (?, ?, ?, 1, ?)
                            """)
                    .params(sp[0], sp[0], sp[1], sp[2], ctx.adminId())
                    .update();
            Long pid = db.sql("SELECT TOP (1) id FROM dbo.mtss_sync_profiles WHERE profile_name = ?")
                    .param(sp[0]).query(Long.class).single();
            profileIds.put((String) sp[0], pid);
        }

        Object[][] syncRuns = {
            {"Legacy SIS Roster Sync", "roster_oneroster", "nightly_oneroster_2026_10_01.csv", 103, 103, 103, 0, 21,
                "{\"schoolsSynced\":2,\"newEnrollments\":4,\"ewsTriggered\":true}"},
            {"Legacy SIS Roster Sync", "sis_attendance_csv", "weekly_attendance_sync_2026_10_08.csv", 515, 512, 512, 3, 18,
                "{\"attendanceDays\":5,\"chronicFlagsUpdated\":9}"},
            {"NWEA MAP Screener Import", "screener_nwea", "nwea_map_fall_2026_reading_math.csv", 120, 118, 118, 2, 16,
                "{\"subjects\":[\"Reading\",\"Mathematics\"],\"rbg3Alerts\":5}"},
            {"i-Ready Diagnostic Import", "screener_iready", "iready_fall_2026_diagnostic.csv", 60, 58, 58, 2, 14,
                "{\"subjects\":[\"Reading\",\"Mathematics\"],\"tier2Recommendations\":11}"},
            {null, "screener_acadience", "acadience_dibels_fall_k5.csv", 42, 42, 42, 0, 11,
                "{\"dyslexiaScreeners\":42,\"rbg3Alerts\":6}"},
            {"Legacy SIS Roster Sync", "sis_grades_csv", "midterm_grades_sync_2026_10_18.csv", 310, 308, 308, 2, 8,
                "{\"failingCourseAlerts\":14,\"ewsRefreshed\":true}"},
            {"NWEA MAP Screener Import", "screener_nwea", "nwea_map_winter_preview_2026.csv", 80, 79, 79, 1, 4,
                "{\"growthPercentilesComputed\":79,\"medianCgp\":57}"},
            {"i-Ready Diagnostic Import", "screener_iready", "iready_winter_progress_2026.csv", 48, 48, 48, 0, 2,
                "{\"studentsMeetingStretchGrowth\":19,\"ewsRefreshed\":true}"}
        };

        for (Object[] sr : syncRuns) {
            Long pid = sr[0] == null ? null : profileIds.get((String) sr[0]);
            Instant started = now.minus((Integer) sr[7], ChronoUnit.DAYS);
            Instant finished = started.plus(45, ChronoUnit.SECONDS);
            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.mtss_sync_runs WHERE source_label = ?)
                                INSERT INTO dbo.mtss_sync_runs (
                                    profile_id, source_kind, source_label, dry_run, status,
                                    rows_total, rows_matched, rows_upserted, rows_skipped,
                                    summary_json, started_by_user_id, started_at, finished_at
                                )
                                VALUES (?, ?, ?, 0, N'completed', ?, ?, ?, ?, ?, ?, ?, ?)
                            """)
                    .params(
                            sr[2],
                            nullableLong(pid), sr[1], sr[2], sr[3], sr[4], sr[5], sr[6],
                            sr[8], ctx.adminId(), utc(started), utc(finished))
                    .update();
        }

        // 4h. 3 assessment import batches + 220+ longitudinal student_assessments (V058)
        Object[][] batches = {
            {"nwea_map", "nwea_map_growth_fall_winter_2026_27.csv", 120, 120, 0, 4},
            {"i_ready", "iready_diagnostic_fall_2026_district_a.csv", 52, 52, 0, 3},
            {"dibels", "acadience_dibels_k5_benchmark_2026.csv", 24, 24, 0, 6}
        };
        Map<String, Long> batchIds = new LinkedHashMap<>();
        for (Object[] b : batches) {
            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.assessment_import_batches WHERE file_name = ?)
                                INSERT INTO dbo.assessment_import_batches (
                                    assessment_family, file_name, status, total_rows,
                                    imported_rows, skipped_rows, rbg3_alerts_triggered, uploaded_by_user_id
                                )
                                VALUES (?, ?, N'committed', ?, ?, ?, ?, ?)
                            """)
                    .params(b[1], b[0], b[1], b[2], b[3], b[4], b[5], ctx.adminId())
                    .update();
            Long bid = db.sql("SELECT TOP (1) id FROM dbo.assessment_import_batches WHERE file_name = ?")
                    .param(b[1]).query(Long.class).single();
            batchIds.put((String) b[0], bid);
        }

        Map<Long, Long> iripPlanByStudent = new HashMap<>();
        db.sql("""
                        SELECT student_id, id
                        FROM dbo.mtss_intervention_plans
                        WHERE school_year_id = ? AND domain = N'reading_irip' AND status = N'active'
                        """)
                .param(ctx.yearId())
                .query((rs, n) -> {
                    iripPlanByStudent.putIfAbsent(rs.getLong("student_id"), rs.getLong("id"));
                    return null;
                }).list();

        LocalDate fallMapDate = LocalDate.of(2026, 9, 17);
        LocalDate winterMapDate = LocalDate.of(2026, 12, 3);
        LocalDate fallIreadyDate = LocalDate.of(2026, 9, 22);
        LocalDate mstepDate = LocalDate.of(2026, 4, 21);
        LocalDate psatDate = LocalDate.of(2026, 10, 14);
        LocalDate dibelsDate = LocalDate.of(2026, 9, 11);

        // NWEA MAP Reading & Math (Fall + Winter) across 35 students = up to 140 rows
        int mapLimit = Math.min(35, ctx.allStudents().size());
        for (int i = 0; i < mapLimit; i++) {
            StudentRow stu = ctx.allStudents().get(i);
            int baseRit = stu.schoolId() == ctx.hsId() ? 218 : 186;
            int fallReadRit = baseRit + ((i * 7) % 28) - 10;
            int fallReadPct = clampPct(25 + ((i * 11) % 68));
            int winterReadRit = fallReadRit + 3 + (i % 5);
            int winterReadPct = clampPct(fallReadPct + 3);
            int fallMathRit = baseRit + 2 + ((i * 5) % 26) - 9;
            int fallMathPct = clampPct(28 + ((i * 9) % 65));
            int winterMathRit = fallMathRit + 4 + (i % 4);
            int winterMathPct = clampPct(fallMathPct + 2);
            boolean rbg3 = isK3Grade(stu.gradeLevel()) && fallReadPct < 35;

            insertAssessmentIfMissing(db, stu, ctx.yearId(), "nwea_map", "Reading", "fall", fallMapDate,
                    BigDecimal.valueOf(fallReadRit), fallReadPct, proficiencyForPct(fallReadPct),
                    clampPct(45 + (i % 40)), 620 + (fallReadRit - 180) * 10, rbg3,
                    rbg3 ? iripPlanByStudent.get(stu.id()) : null, batchIds.get("nwea_map"),
                    false, false, null, ctx.adminId());
            insertAssessmentIfMissing(db, stu, ctx.yearId(), "nwea_map", "Reading", "winter", winterMapDate,
                    BigDecimal.valueOf(winterReadRit), winterReadPct, proficiencyForPct(winterReadPct),
                    clampPct(50 + (i % 42)), 645 + (winterReadRit - 180) * 10, false,
                    null, batchIds.get("nwea_map"), false, false, null, ctx.adminId());
            insertAssessmentIfMissing(db, stu, ctx.yearId(), "nwea_map", "Mathematics", "fall", fallMapDate,
                    BigDecimal.valueOf(fallMathRit), fallMathPct, proficiencyForPct(fallMathPct),
                    clampPct(44 + (i % 44)), null, false, null, batchIds.get("nwea_map"),
                    false, false, null, ctx.adminId());
            insertAssessmentIfMissing(db, stu, ctx.yearId(), "nwea_map", "Mathematics", "winter", winterMapDate,
                    BigDecimal.valueOf(winterMathRit), winterMathPct, proficiencyForPct(winterMathPct),
                    clampPct(48 + (i % 44)), null, false, null, batchIds.get("nwea_map"),
                    false, false, null, ctx.adminId());
        }

        // i-Ready Reading & Math (Fall) across 26 students = 52 rows
        int ireadyLimit = Math.min(26, ctx.allStudents().size());
        for (int i = 0; i < ireadyLimit; i++) {
            StudentRow stu = ctx.allStudents().get((i + 20) % ctx.allStudents().size());
            int readScale = (stu.schoolId() == ctx.hsId() ? 610 : 505) + ((i * 13) % 70) - 25;
            int readPct = clampPct(24 + ((i * 7) % 70));
            int mathScale = (stu.schoolId() == ctx.hsId() ? 515 : 455) + ((i * 11) % 60) - 20;
            int mathPct = clampPct(26 + ((i * 13) % 68));
            boolean rbg3 = isK3Grade(stu.gradeLevel()) && readPct < 32;

            insertAssessmentIfMissing(db, stu, ctx.yearId(), "i_ready", "Reading", "fall", fallIreadyDate,
                    BigDecimal.valueOf(readScale), readPct, proficiencyForPct(readPct),
                    clampPct(48 + (i % 35)), null, rbg3,
                    rbg3 ? iripPlanByStudent.get(stu.id()) : null, batchIds.get("i_ready"),
                    false, false, null, ctx.adminId());
            insertAssessmentIfMissing(db, stu, ctx.yearId(), "i_ready", "Mathematics", "fall", fallIreadyDate,
                    BigDecimal.valueOf(mathScale), mathPct, proficiencyForPct(mathPct),
                    clampPct(46 + (i % 38)), null, false, null, batchIds.get("i_ready"),
                    false, false, null, ctx.adminId());
        }

        // M-STEP ELA & Mathematics (Summative) across 18 students = 36 rows
        int mstepLimit = Math.min(18, ctx.allStudents().size());
        for (int i = 0; i < mstepLimit; i++) {
            StudentRow stu = ctx.allStudents().get((i + 5) % ctx.allStudents().size());
            int elaPct = clampPct(30 + ((i * 9) % 64));
            int mathPct = clampPct(28 + ((i * 11) % 66));
            insertAssessmentIfMissing(db, stu, ctx.yearId(), "m_step", "ELA", "summative", mstepDate,
                    BigDecimal.valueOf(1480 + elaPct * 2), elaPct, proficiencyForPct(elaPct),
                    null, null, false, null, null, false, false, null, ctx.adminId());
            insertAssessmentIfMissing(db, stu, ctx.yearId(), "m_step", "Mathematics", "summative", mstepDate,
                    BigDecimal.valueOf(1475 + mathPct * 2), mathPct, proficiencyForPct(mathPct),
                    null, null, false, null, null, false, false, null, ctx.adminId());
        }

        // PSAT / SAT across 15 High School students = 15 rows
        int psatLimit = Math.min(15, ctx.hsStudents().size());
        for (int i = 0; i < psatLimit; i++) {
            StudentRow stu = ctx.hsStudents().get(i);
            int totalScore = 910 + ((i * 35) % 420);
            int pct = clampPct(32 + ((i * 7) % 64));
            insertAssessmentIfMissing(db, stu, ctx.yearId(), "psat_sat", "Composite EBRW & Math", "fall", psatDate,
                    BigDecimal.valueOf(totalScore), pct, proficiencyForPct(pct),
                    null, null, false, null, null, false, false, null, ctx.adminId());
        }

        // Acadience DIBELS K-5 Literacy + MDE Dyslexia Screener subskills across 20 Elementary students = 20 rows
        int dibelsLimit = Math.min(20, ctx.elemStudents().size());
        for (int i = 0; i < dibelsLimit; i++) {
            StudentRow stu = ctx.elemStudents().get(i);
            boolean risk = (i % 3 == 0) || iripPlanByStudent.containsKey(stu.id());
            int comp = risk ? (210 + (i * 5) % 45) : (315 + (i * 9) % 75);
            int pct = risk ? clampPct(12 + (i % 18)) : clampPct(52 + ((i * 7) % 42));
            String subskills = "{\"phonemic_awareness\":" + (risk ? 28 : 44)
                    + ",\"nonsense_word_fluency\":" + (risk ? 34 : 62)
                    + ",\"oral_reading_fluency\":" + (risk ? 52 : 98) + "}";
            boolean rbg3 = risk && isK3Grade(stu.gradeLevel());
            insertAssessmentIfMissing(db, stu, ctx.yearId(), "dibels", "Early Literacy Composite", "fall", dibelsDate,
                    BigDecimal.valueOf(comp), pct, proficiencyForPct(pct),
                    clampPct(45 + (i % 45)), null, rbg3,
                    rbg3 ? iripPlanByStudent.get(stu.id()) : null, batchIds.get("dibels"),
                    true, risk, subskills, ctx.adminId());
        }
    }

    private static void insertAssessmentIfMissing(
            JdbcClient db,
            StudentRow stu,
            long schoolYearId,
            String family,
            String subject,
            String window,
            LocalDate administeredOn,
            BigDecimal scaleScore,
            int percentile,
            String proficiency,
            Integer growthPct,
            Integer lexile,
            boolean rbg3Flagged,
            Long linkedIripPlanId,
            Long importBatchId,
            boolean isDyslexiaScreener,
            boolean dyslexiaRisk,
            String subskillsJson,
            long createdByUserId) {
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.student_assessments
                            WHERE student_id = ?
                              AND assessment_family = ?
                              AND subject_area = ?
                              AND administration_window = ?
                              AND administered_on = ?
                        )
                            INSERT INTO dbo.student_assessments (
                                student_id, school_id, school_year_id,
                                assessment_family, subject_area, administration_window, administered_on,
                                grade_tested, scale_score, percentile, proficiency_level,
                                growth_percentile, lexile_score, rbg3_flagged, linked_irip_plan_id,
                                import_batch_id, created_by_user_id,
                                is_mde_approved_dyslexia_screener, dyslexia_risk_flagged, subskill_scores_json
                            )
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """)
                .params(
                        stu.id(), family, subject, window, Date.valueOf(administeredOn),
                        stu.id(), stu.schoolId(), schoolYearId,
                        family, subject, window, Date.valueOf(administeredOn),
                        stu.gradeLevel(), scaleScore, percentile, proficiency,
                        nullableInt(growthPct), nullableInt(lexile), rbg3Flagged ? 1 : 0,
                        nullableLong(linkedIripPlanId), nullableLong(importBatchId), createdByUserId,
                        isDyslexiaScreener ? 1 : 0, dyslexiaRisk ? 1 : 0, nullableText(subskillsJson))
                .update();
    }

    // ---- 5. Health, Cafeteria Extras, SpEd Extras & Privacy/FERPA (V061/V068/V070/V072) ------------

    private static void seedHealthCafeteriaSpedAndPrivacy(SeedContext ctx) {
        JdbcClient db = ctx.db();
        LocalDate today = ctx.today();
        Instant now = ctx.now();

        // 5a. Emergency Stock Inventory (V070) — HS & Elementary (EpiPen 0.3mg, EpiPen Jr 0.15mg, Naloxone)
        Object[][] stockLots = {
            {ctx.hsId(), "epinephrine_adult", "EP26-ARHS-01", today.plusMonths(11), "Health Clinic Cabinet A (EpiPen 0.3mg)", 4},
            {ctx.hsId(), "epinephrine_pediatric", "EPJR26-ARHS-02", today.plusMonths(10), "Health Clinic Cabinet A (EpiPen Jr 0.15mg)", 2},
            {ctx.hsId(), "opioid_antagonist_naloxone", "NLX26-ARHS-01", today.plusMonths(16), "Front Desk AED Wall Box (Naloxone 4mg Nasal Spray)", 4},
            {ctx.elemId(), "epinephrine_adult", "EP26-CCE-01", today.plusMonths(12), "Clinic Emergency Kit (EpiPen 0.3mg)", 2},
            {ctx.elemId(), "epinephrine_pediatric", "EPJR26-CCE-02", today.plusMonths(9), "Clinic & Cafeteria Emergency Kit (EpiPen Jr 0.15mg)", 4},
            {ctx.elemId(), "opioid_antagonist_naloxone", "NLX26-CCE-01", today.plusMonths(15), "Main Reception Emergency Cabinet (Naloxone 4mg Nasal Spray)", 2}
        };

        Long elemPedStockId = null;
        for (Object[] lot : stockLots) {
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.health_emergency_stock_inventory
                                WHERE school_id = ? AND lot_number = ?
                            )
                                INSERT INTO dbo.health_emergency_stock_inventory (
                                    school_id, agent_kind, lot_number, expires_on,
                                    location_label, quantity_on_hand, status, recorded_by_user_id
                                )
                                VALUES (?, ?, ?, ?, ?, ?, N'active', ?)
                            """)
                    .params(
                            lot[0], lot[2],
                            lot[0], lot[1], lot[2], Date.valueOf((LocalDate) lot[3]),
                            lot[4], lot[5], ctx.nurseId())
                    .update();
            if ("EPJR26-CCE-02".equals(lot[2])) {
                elemPedStockId = db.sql("""
                                SELECT TOP (1) id FROM dbo.health_emergency_stock_inventory
                                WHERE school_id = ? AND lot_number = ?
                                """)
                        .params(lot[0], lot[2]).query(Long.class).single();
            }
        }

        // 5b. 8 Certified Emergency Health Trained Staff (V070)
        Object[][] trainedStaff = {
            {ctx.hsId(), ctx.nurseId(), "epinephrine_auto_injector", "Michigan Dept. of Health & Human Services"},
            {ctx.hsId(), ctx.nurseId(), "opioid_antagonist_naloxone", "Washtenaw County Health Department"},
            {ctx.hsId(), ctx.schoolAdminId(), "epinephrine_auto_injector", "American Red Cross Great Lakes"},
            {ctx.hsId(), ctx.schoolAdminId(), "cpr_aed", "American Heart Association"},
            {ctx.hsId(), ctx.counselorId(), "opioid_antagonist_naloxone", "Washtenaw County Health Department"},
            {ctx.elemId(), ctx.teacherId(), "epinephrine_auto_injector", "American Red Cross Great Lakes"},
            {ctx.elemId(), ctx.teacherId(), "seizure_first_aid", "Epilepsy Foundation of Michigan"},
            {ctx.elemId(), ctx.staffUserIds().get(ctx.staffUserIds().size() - 1), "diabetes_care", "Michigan School Nurses Association"}
        };
        for (int i = 0; i < trainedStaff.length; i++) {
            Object[] ts = trainedStaff[i];
            LocalDate certOn = today.minusMonths(2 + (i % 4));
            LocalDate expOn = certOn.plusYears(2);
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.health_trained_staff
                                WHERE school_id = ? AND user_id = ? AND training_kind = ?
                            )
                                INSERT INTO dbo.health_trained_staff (
                                    school_id, user_id, training_kind, certified_on, expires_on,
                                    instructor_or_org, status
                                )
                                VALUES (?, ?, ?, ?, ?, ?, N'active')
                            """)
                    .params(
                            ts[0], ts[1], ts[2],
                            ts[0], ts[1], ts[2], Date.valueOf(certOn), Date.valueOf(expOn), ts[3])
                    .update();
        }

        // 5c. 1 Append-Only Emergency Stock Administration (V070 — THROW 51032 safe)
        Integer existingAdminEvents = db.sql("SELECT COUNT(*) FROM dbo.health_emergency_stock_administrations")
                .query(Integer.class).single();
        if (existingAdminEvents != null && existingAdminEvents == 0) {
            StudentRow elemStu = ctx.elemStudents().get(0);
            Instant adminAt = today.minusDays(19).atTime(LocalTime.of(12, 18)).atZone(DISTRICT_ZONE).toInstant();
            db.sql("""
                            INSERT INTO dbo.health_emergency_stock_administrations (
                                school_id, student_id, stock_inventory_id, agent_kind,
                                administered_at, administered_by_user_id, known_prior_allergy,
                                used_school_stock, dose_count, ems_called_at, parent_notified_at,
                                outcome_notes, reported_to_mde_on
                            )
                            VALUES (?, ?, ?, N'epinephrine_pediatric', ?, ?, 1, 1, 1, ?, ?, ?, ?)
                            """)
                    .params(
                            ctx.elemId(), elemStu.id(), nullableLong(elemPedStockId),
                            utc(adminAt), ctx.nurseId(),
                            utc(adminAt.plus(2, ChronoUnit.MINUTES)),
                            utc(adminAt.plus(5, ChronoUnit.MINUTES)),
                            "Student presented with hives and mild wheezing after unintended nut exposure; 0.15mg school stock epinephrine administered immediately, EMS transported for observation, full recovery confirmed and MCL 380.1179a MDE report filed.",
                            Date.valueOf(today.minusDays(18)))
                    .update();
        }

        // 5d. 12 Tier-3 AES-256-GCM Encrypted Health Clinical Notes (V017)
        String[][] healthNotes = {
            {"nurse_assessment", "Asthma Peak-Flow Baseline & Inhaler Check",
                "Verified albuterol rescue inhaler expiration and spacer technique with student. Peak flow in green zone; return-to-PE guidance updated."},
            {"physician_order_note", "Anaphylaxis Action Plan Order Verified",
                "Reviewed signed pediatric allergist orders for dual-dose epinephrine auto-injector and cafeteria allergen banner synchronization."},
            {"care_conference", "504 Health Accommodation Review",
                "Met with guardian and counselor to confirm unrestricted water bottle access and nurse pass protocol during standardized testing."},
            {"nurse_assessment", "Post-Concussion Return-to-Learn Monitoring",
                "Completed day-4 symptom checklist following athletic trainer clearance stage 2. Student tolerating 30-minute screen blocks without headache."},
            {"physician_order_note", "Type 1 Diabetes CGM & Bolus Order Update",
                "Updated sliding-scale carbohydrate ratio from pediatric endocrinology clinic. Clinic backup juice and glucagon kit verified in cabinet."},
            {"nurse_assessment", "Vision Screening Follow-Up Confirmation",
                "Guardian confirmed optometrist appointment completed and new corrective lenses worn daily in class."},
            {"care_conference", "Seizure First-Aid Classroom Team Briefing",
                "Reviewed individualized seizure response protocol with homeroom teacher, bus driver, and substitute coverage folder."},
            {"sensitive_health", "Private Medication Timing Adjustment",
                "Coordinated confidential midday nurse-window medication schedule to minimize missed core instruction time."},
            {"nurse_assessment", "Seasonal Allergy & Clinic Check-In",
                "Evaluated mild rhinitis symptoms; afebrile, clear lungs, rested 10 minutes and returned to class comfortably."},
            {"physician_order_note", "Migraine Rescue Medication Standing Order",
                "Signed provider order on file for dark quiet room rest and guardian-supplied rescue dose upon aura onset."},
            {"care_conference", "Field Trip Nursing Coverage Plan",
                "Prepared emergency medication travel pouch and trained lead teacher on student asthma/allergy packet for upcoming science trip."},
            {"nurse_assessment", "Sports Physical & Orthopedic Clearance Check",
                "Confirmed orthopedist full-activity clearance letter on file prior to varsity winter conditioning."}
        };

        for (int i = 0; i < healthNotes.length; i++) {
            StudentRow stu = ctx.allStudents().get((i * 4 + 1) % ctx.allStudents().size());
            String noteType = healthNotes[i][0];
            String title = healthNotes[i][1];
            String plaintext = healthNotes[i][2];
            String slug = ctx.districtSlug().trim().toLowerCase(Locale.ROOT);
            String aad = slug + "|" + stu.id() + "|" + stu.schoolId() + "|" + noteType;
            String ciphertext = encryptEnvelope(
                    HEALTH_CONFORMANCE_KEK_LABEL, DEFAULT_KEK_VERSION, HEALTH_CRYPTO_PURPOSE,
                    slug, aad, plaintext);

            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.health_clinical_notes
                                WHERE student_id = ? AND title = ?
                            )
                                INSERT INTO dbo.health_clinical_notes (
                                    student_id, school_id, note_type, title,
                                    body_ciphertext, kek_version, author_user_id
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?)
                            """)
                    .params(
                            stu.id(), title,
                            stu.id(), stu.schoolId(), noteType, title,
                            ciphertext, DEFAULT_KEK_VERSION, ctx.nurseId())
                    .update();
        }

        // 5e. 15 Cafeteria Dietary & Allergy Notes (V026)
        Object[][] dietaryNotes = {
            {"medical_diet_order", "[\"peanut\",\"tree_nut\"]", "SEVERE PEANUT & TREE NUT ALLERGY — Nut-free tray & EpiPen protocol.", 1, "health_sync"},
            {"medical_diet_order", "[\"dairy\"]", "Severe Dairy / Milk Protein Allergy — Soy milk substitute approved.", 1, "health_sync"},
            {"medical_diet_order", "[\"gluten\"]", "Celiac Disease — Certified gluten-free entree & dedicated prep line.", 1, "food_service_director"},
            {"medical_diet_order", "[\"egg\"]", "Egg Allergy — Verify baked goods and breakfast entree ingredients.", 1, "health_sync"},
            {"medical_diet_order", "[\"shellfish\"]", "Shellfish Allergy — Avoid seafood salad and cross-contact items.", 1, "health_sync"},
            {"medical_diet_order", "[\"soy\"]", "Soy Allergy — Use soy-free sunbutter and verified grain sides.", 1, "food_service_director"},
            {"medical_diet_order", "[\"sesame\"]", "Sesame Allergy — Check buns, hummus, and snack wraps before serving.", 1, "health_sync"},
            {"religious_cultural", "[]", "Halal / No Pork Products — Offer certified halal or vegetarian entree.", 0, "parent_portal"},
            {"religious_cultural", "[]", "Vegetarian Diet — No meat or poultry entrees; bean/cheese options daily.", 0, "parent_portal"},
            {"religious_cultural", "[]", "Kosher-Style Preference — No pork or shellfish items.", 0, "parent_portal"},
            {"parent_restriction", "[]", "No A La Carte Sweets — Reimbursable meal and fruit/water only.", 0, "parent_portal"},
            {"parent_restriction", "[]", "No Caffeinated Beverages — Milk or bottled water only.", 0, "parent_portal"},
            {"texture_modification", "[]", "Soft-Mechanical Texture — Cut fresh fruit and entrees into bite-size pieces.", 1, "food_service_director"},
            {"medical_diet_order", "[\"peanut\"]", "Peanut Allergy — Separate allergen-safe seating available at lunch.", 1, "cafeteria_manager"},
            {"religious_cultural", "[]", "No Beef or Pork — Poultry, fish, or vegetarian tray options.", 0, "parent_portal"}
        };
        for (int i = 0; i < dietaryNotes.length; i++) {
            StudentRow stu = ctx.allStudents().get((i * 3 + 2) % ctx.allStudents().size());
            Object[] dn = dietaryNotes[i];
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.cafeteria_dietary_notes
                                WHERE student_id = ? AND cashier_banner_text = ?
                            )
                                INSERT INTO dbo.cafeteria_dietary_notes (
                                    student_id, note_type, allergen_tags_json, cashier_banner_text,
                                    hard_stop, source, active, created_by_user_id
                                )
                                VALUES (?, ?, ?, ?, ?, ?, 1, ?)
                            """)
                    .params(
                            stu.id(), dn[2],
                            stu.id(), dn[0], dn[1], dn[2], dn[3], dn[4], ctx.cafeteriaId())
                    .update();
        }

        // 5f. 4 USDA Cafeteria Verification Sample Cases (V026)
        record AppRow(long id, String finalStatus) {}
        List<AppRow> approvedApps = db.sql("""
                        SELECT TOP (4) id, final_status
                        FROM dbo.cafeteria_applications
                        WHERE school_year_id = ?
                          AND final_status IN (N'approved_free', N'approved_reduced')
                        ORDER BY id ASC
                        """)
                .param(ctx.yearId())
                .query((rs, n) -> new AppRow(rs.getLong("id"), rs.getString("final_status")))
                .list();

        String[] verStages = {"completed", "response_received", "first_request", "selected"};
        String[] verMethods = {"standard_3pct_error_prone", "standard_3pct_error_prone", "alternate_3pct_random", "alternate_1pct_plus_half"};
        for (int i = 0; i < approvedApps.size(); i++) {
            AppRow app = approvedApps.get(i);
            String caseCode = "USDA-VER-2026-0" + (i + 1);
            String origStatus = "approved_reduced".equals(app.finalStatus()) ? "reduced" : "free";
            String stage = verStages[i % verStages.length];
            boolean completed = "completed".equals(stage);
            LocalDate firstSent = i <= 2 ? today.minusDays(18 - i * 4L) : null;
            LocalDate respRec = i <= 1 ? today.minusDays(9 - i * 2L) : null;
            String finalRes = completed ? "no_change" : null;

            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.cafeteria_verification_cases
                                WHERE case_code = ? OR (school_year_id = ? AND application_id = ?)
                            )
                                INSERT INTO dbo.cafeteria_verification_cases (
                                    school_year_id, application_id, case_code, sampling_method,
                                    sampling_seed, error_prone, original_status, stage,
                                    first_request_sent_on, response_received_on, final_result,
                                    notes, assigned_user_id, completed_by_user_id, completed_at
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                            """)
                    .params(
                            caseCode, ctx.yearId(), app.id(),
                            ctx.yearId(), app.id(), caseCode, verMethods[i % verMethods.length],
                            20261001L + i, i < 2 ? 1 : 0, origStatus, stage,
                            nullableDate(firstSent), nullableDate(respRec), nullableText(finalRes),
                            completed
                                    ? "Pay stubs reviewed and household income verified with no change in eligibility."
                                    : "Annual USDA verification sample case tracked ahead of November 15 deadline.",
                            ctx.cafeteriaId(),
                            nullableLong(completed ? ctx.cafeteriaId() : null),
                            nullableTimestamp(completed ? utc(now.minus(5, ChronoUnit.DAYS)) : null))
                    .update();
        }

        // 5g. 3 Incoming Transfer IEP Intake Drafts (V093)
        List<SupportPlanRow> activePlans = db.sql("""
                        SELECT TOP (12) id, student_id, school_id, plan_type, case_manager_user_id
                        FROM dbo.support_plans
                        WHERE status = N'active'
                        ORDER BY id ASC
                        """)
                .query((rs, n) -> {
                    long rawCm = rs.getLong("case_manager_user_id");
                    Long cm = rs.wasNull() ? null : rawCm;
                    return new SupportPlanRow(
                            rs.getLong("id"), rs.getLong("student_id"), rs.getLong("school_id"),
                            rs.getString("plan_type"), cm);
                })
                .list();

        Object[][] transferDrafts = {
            {"transfer_iep_washtenaw_2026_01.pdf", "SLD", "pending_review", false,
                "Transfer IEP from Ann Arbor Public Schools — Primary eligibility: Specific Learning Disability (Reading Comprehension & Written Expression). LRE: 85% General Education. Annual goals: reading fluency 115 WCPM, multi-paragraph organizer. Related services: 90 min/week resource room.",
                "{\"planType\":\"iep\",\"primaryDisabilityCode\":\"SLD\",\"effectiveOn\":\"" + today.minusDays(5) + "\",\"annualReviewDueOn\":\"" + today.plusMonths(9) + "\",\"reevalDueOn\":\"" + today.plusYears(2) + "\",\"lreCode\":\"gen_ed_80_plus\",\"lreGenEdPct\":85.00,\"plaafpSummary\":\"Incoming Grade 5 transfer demonstrating grade-level math reasoning with decoding and written organization needs.\",\"plaafpAcademic\":\"Reads grade-level passages at 88 WCPM with 76% comprehension accuracy.\",\"plaafpFunctional\":\"Collaborates well in small groups; benefits from visual task checklists.\",\"goals\":[{\"domain\":\"reading\",\"goalText\":\"Read grade-level informational text at 115 WCPM with 85% comprehension accuracy.\",\"baseline\":\"88 WCPM / 76%\",\"targetCriteria\":\"85% across 3 consecutive probes\",\"targetDate\":\"" + today.plusMonths(9) + "\",\"sourceQuote\":\"Annual Reading Goal: 115 WCPM at 85%\",\"confidence\":0.94}],\"accommodations\":[{\"category\":\"testing\",\"description\":\"Extended time (1.5x) and read-aloud directions on classroom and state assessments\",\"appliesToHostSchools\":true,\"accommodationScope\":\"both\",\"sourceQuote\":\"Extended time 1.5x on all exams\",\"confidence\":0.96}],\"services\":[{\"serviceType\":\"Resource Room Instruction\",\"providerRole\":\"Special Education Teacher\",\"minutesPerPeriod\":90,\"frequencyUnit\":\"weekly\",\"setting\":\"resource_room\",\"sourceQuote\":\"90 min/week Resource Room ELA\",\"confidence\":0.92}],\"sourceQuotes\":[],\"extractionMode\":\"deterministic_fallback\",\"aiProviderId\":null}",
                "{\"overall\":0.94,\"byField\":{\"primaryDisabilityCode\":0.97,\"lreGenEdPct\":0.93,\"goals\":0.94,\"accommodations\":0.96},\"extractionMode\":\"deterministic_fallback\",\"aiUsed\":false,\"aiReason\":\"Local deterministic parser extracted transfer IEP sections for human SpEd verification.\"}"},
            {"transfer_iep_oakland_2026_02.pdf", "OHI", "pending_review", false,
                "Transfer IEP from Novi Community Schools — Primary eligibility: Other Health Impairment (ADHD). LRE: 90% General Education. Accommodations: preferential seating, chunked math assignments, frequent check-ins. Related services: 30 min/week school social work.",
                "{\"planType\":\"iep\",\"primaryDisabilityCode\":\"OHI\",\"effectiveOn\":\"" + today.minusDays(3) + "\",\"annualReviewDueOn\":\"" + today.plusMonths(10) + "\",\"reevalDueOn\":\"" + today.plusYears(2) + "\",\"lreCode\":\"gen_ed_80_plus\",\"lreGenEdPct\":90.00,\"plaafpSummary\":\"Incoming Grade 10 student with strong verbal analysis who benefits from structured executive functioning supports.\",\"plaafpAcademic\":\"Proficient on NWEA reading; inconsistent homework submission in Algebra II.\",\"plaafpFunctional\":\"Responds positively to daily planner check-ins and quiet testing environment.\",\"goals\":[{\"domain\":\"executive_functioning\",\"goalText\":\"Independently record and turn in 85% of core assignments across 4 consecutive weeks.\",\"baseline\":\"62% on-time submission\",\"targetCriteria\":\"85% weekly log\",\"targetDate\":\"" + today.plusMonths(10) + "\",\"sourceQuote\":\"Goal 1: 85% on-time assignment completion\",\"confidence\":0.91}],\"accommodations\":[{\"category\":\"classroom\",\"description\":\"Preferential seating near instruction and chunked multi-step assignments\",\"appliesToHostSchools\":true,\"accommodationScope\":\"classroom\",\"sourceQuote\":\"Preferential seating and chunked tasks\",\"confidence\":0.95}],\"services\":[{\"serviceType\":\"School Social Work\",\"providerRole\":\"School Social Worker\",\"minutesPerPeriod\":30,\"frequencyUnit\":\"weekly\",\"setting\":\"counseling_room\",\"sourceQuote\":\"30 min/week SSW consultation\",\"confidence\":0.90}],\"sourceQuotes\":[],\"extractionMode\":\"deterministic_fallback\",\"aiProviderId\":null}",
                "{\"overall\":0.92,\"byField\":{\"primaryDisabilityCode\":0.95,\"lreGenEdPct\":0.91,\"goals\":0.91,\"services\":0.90},\"extractionMode\":\"deterministic_fallback\",\"aiUsed\":false,\"aiReason\":\"Local deterministic parser extracted transfer IEP sections for human SpEd verification.\"}"},
            {"transfer_iep_wayne_2026_03.pdf", "SLI", "committed_draft", true,
                "Transfer IEP from Plymouth-Canton Schools — Primary eligibility: Speech and Language Impairment. LRE: 95% General Education. Articulation and expressive language therapy 60 min/week with SLP.",
                "{\"planType\":\"iep\",\"primaryDisabilityCode\":\"SLI\",\"effectiveOn\":\"" + today.minusDays(12) + "\",\"annualReviewDueOn\":\"" + today.plusMonths(11) + "\",\"reevalDueOn\":\"" + today.plusYears(3) + "\",\"lreCode\":\"gen_ed_80_plus\",\"lreGenEdPct\":95.00,\"plaafpSummary\":\"Incoming Grade 3 student progressing well on vocalic /r/ and narrative sequencing.\",\"plaafpAcademic\":\"On grade level in reading and math; occasional syntax omissions in oral presentations.\",\"plaafpFunctional\":\"Eager classroom participant; benefits from extra wait time during oral responses.\",\"goals\":[{\"domain\":\"speech_language\",\"goalText\":\"Produce vocalic /r/ with 85% accuracy in structured conversation across 3 sessions.\",\"baseline\":\"60% at phrase level\",\"targetCriteria\":\"85% conversational accuracy\",\"targetDate\":\"" + today.plusMonths(11) + "\",\"sourceQuote\":\"Speech Goal: 85% conversational /r/\",\"confidence\":0.95}],\"accommodations\":[{\"category\":\"classroom\",\"description\":\"Extended oral response wait time and visual vocabulary cues\",\"appliesToHostSchools\":true,\"accommodationScope\":\"classroom\",\"sourceQuote\":\"Wait time for oral responses\",\"confidence\":0.93}],\"services\":[{\"serviceType\":\"Speech-Language Therapy\",\"providerRole\":\"Speech-Language Pathologist\",\"minutesPerPeriod\":60,\"frequencyUnit\":\"weekly\",\"setting\":\"therapy_room\",\"sourceQuote\":\"60 min/week direct SLP therapy\",\"confidence\":0.96}],\"sourceQuotes\":[],\"extractionMode\":\"deterministic_fallback\",\"aiProviderId\":null}",
                "{\"overall\":0.95,\"byField\":{\"primaryDisabilityCode\":0.98,\"lreGenEdPct\":0.95,\"goals\":0.95,\"services\":0.96},\"extractionMode\":\"deterministic_fallback\",\"aiUsed\":false,\"aiReason\":\"Reviewed and committed to draft support plan by case manager.\"}"}
        };

        for (int i = 0; i < transferDrafts.length; i++) {
            Object[] td = transferDrafts[i];
            boolean commitRequested = (Boolean) td[3];
            Long committedPlanId = (commitRequested && !activePlans.isEmpty()) ? activePlans.get(0).id() : null;
            String reviewStatus = (commitRequested && committedPlanId != null) ? "committed_draft" : "pending_review";
            StudentRow stu = (committedPlanId != null)
                    ? findStudentOrDefault(ctx.allStudents(), activePlans.get(0).studentId(), ctx.allStudents().get(i))
                    : ctx.allStudents().get((i * 7 + 3) % ctx.allStudents().size());
            String excerpt = (String) td[4];
            String sha = sha256Hex(excerpt + "|" + td[0]);

            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.transfer_iep_intake_drafts
                                WHERE source_filename = ?
                            )
                                INSERT INTO dbo.transfer_iep_intake_drafts (
                                    student_id, school_id, source_filename, source_sha256,
                                    extracted_text_excerpt, draft_payload_json, confidence_json,
                                    review_status, committed_support_plan_id,
                                    uploaded_by_user_id, reviewed_by_user_id, reviewed_at
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                            """)
                    .params(
                            td[0],
                            stu.id(), stu.schoolId(), td[0], sha,
                            excerpt, td[5], td[6],
                            reviewStatus, nullableLong(committedPlanId),
                            ctx.spedUserId(),
                            nullableLong(committedPlanId != null ? ctx.spedUserId() : null),
                            nullableTimestamp(committedPlanId != null ? utc(now.minus(6, ChronoUnit.DAYS)) : null))
                    .update();
        }

        // 5h. 24 Longitudinal WIDA ACCESS / Screener Scores (V069) + 6 FLEP Monitoring Reviews
        List<Long> elStudentIds = db.sql("""
                        SELECT TOP (12) student_id
                        FROM dbo.student_el_profiles
                        ORDER BY id ASC
                        """)
                .query(Long.class).list();
        List<Long> widaStudents = new ArrayList<>(elStudentIds);
        for (StudentRow s : ctx.allStudents()) {
            if (widaStudents.size() >= 8) {
                break;
            }
            if (!widaStudents.contains(s.id())) {
                widaStudents.add(s.id());
            }
        }

        LocalDate[] widaDates = {
            LocalDate.of(2024, 9, 12),
            LocalDate.of(2025, 3, 10),
            LocalDate.of(2026, 3, 9)
        };
        String[] widaKinds = {"wida_screener", "wida_access", "wida_access"};
        for (int i = 0; i < Math.min(8, widaStudents.size()); i++) {
            long sid = widaStudents.get(i);
            BigDecimal base = new BigDecimal("2.10").add(BigDecimal.valueOf((i % 4) * 0.35));
            for (int y = 0; y < 3; y++) {
                BigDecimal comp = clampWida(base.add(BigDecimal.valueOf(y * 0.80)));
                BigDecimal list = clampWida(comp.add(new BigDecimal("0.30")));
                BigDecimal spk = clampWida(comp.subtract(new BigDecimal("0.20")));
                BigDecimal rdg = clampWida(comp.add(new BigDecimal("0.10")));
                BigDecimal wrt = clampWida(comp.subtract(new BigDecimal("0.15")));
                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.student_el_wida_history
                                    WHERE student_id = ? AND assessment_kind = ? AND administered_on = ?
                                )
                                    INSERT INTO dbo.student_el_wida_history (
                                        student_id, assessment_kind, administered_on,
                                        composite_score, listening_score, speaking_score,
                                        reading_score, writing_score
                                    )
                                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                                """)
                        .params(
                                sid, widaKinds[y], Date.valueOf(widaDates[y]),
                                sid, widaKinds[y], Date.valueOf(widaDates[y]),
                                comp, list, spk, rdg, wrt)
                        .update();
            }
        }

        // 6 FLEP 2-Year Monitoring Reviews (3 students x Year 1 & Year 2 = 6 rows)
        List<Long> flepStudents = db.sql("""
                        SELECT TOP (4) student_id
                        FROM dbo.student_el_profiles
                        WHERE el_status IN (N'flep', N'exited')
                        ORDER BY id ASC
                        """)
                .query(Long.class).list();
        List<Long> flepPool = new ArrayList<>(flepStudents);
        for (Long sid : widaStudents) {
            if (flepPool.size() >= 3) {
                break;
            }
            if (!flepPool.contains(sid)) {
                flepPool.add(sid);
            }
        }
        for (int i = 0; i < Math.min(3, flepPool.size()); i++) {
            long sid = flepPool.get(i);
            for (int monYear = 1; monYear <= 2; monYear++) {
                String status = (i == 2 && monYear == 2) ? "needs_support" : "on_track";
                LocalDate revDate = monYear == 1 ? LocalDate.of(2025, 10, 15) : today.minusDays(12);
                String note = "on_track".equals(status)
                        ? "Passing all core classes with grade-level reading proficiency; academic vocabulary strong."
                        : "On track in math and science; added targeted academic writing feedback in ELA.";
                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.el_flep_monitoring_reviews
                                    WHERE student_id = ? AND monitoring_year = ?
                                )
                                    INSERT INTO dbo.el_flep_monitoring_reviews (
                                        student_id, monitoring_year, reviewed_on,
                                        academic_status, reviewer_user_id, notes
                                    )
                                    VALUES (?, ?, ?, ?, ?, ?)
                                """)
                        .params(
                                sid, monYear,
                                sid, monYear, Date.valueOf(revDate), status, ctx.counselorId(), note)
                        .update();
            }
        }

        // 5i. 36+ IEP / 504 Plan Team Members (V012) & 12 Tier-3 Encrypted Plan Clinical Notes
        Map<Long, String> guardianNameByStudent = new HashMap<>();
        for (GuardianLinkRow gl : ctx.guardianLinks()) {
            guardianNameByStudent.putIfAbsent(gl.studentId(), gl.guardianFullName());
        }

        int planTeamLimit = Math.min(10, activePlans.size());
        for (int i = 0; i < planTeamLimit; i++) {
            SupportPlanRow plan = activePlans.get(i);
            long cmId = plan.caseManagerUserId() != null ? plan.caseManagerUserId() : ctx.spedUserId();
            String parentName = guardianNameByStudent.getOrDefault(plan.studentId(), "Parent / Guardian");
            LocalDate metOn = today.minusDays(20 + (i * 3L));

            Object[][] members = {
                {null, parentName, "Parent / Guardian", "parent_guardian"},
                {cmId, null, "Special Education Case Manager", "special_ed_teacher"},
                {ctx.teacherId(), null, "General Education Teacher", "general_ed_teacher"},
                {ctx.schoolAdminId(), null, "Building Principal / LEA Representative", "lea_representative"}
            };
            for (Object[] m : members) {
                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.plan_team_members
                                    WHERE support_plan_id = ? AND idea_required_role = ?
                                )
                                    INSERT INTO dbo.plan_team_members (
                                        support_plan_id, user_id, external_name, role_label,
                                        attended_on, idea_required_role, attendance_status
                                    )
                                    VALUES (?, ?, ?, ?, ?, ?, N'attended')
                                """)
                        .params(
                                plan.id(), m[3],
                                plan.id(), nullableLong((Long) m[0]), nullableText((String) m[1]),
                                m[2], Date.valueOf(metOn), m[3])
                        .update();
            }
        }

        String[][] spedNotes = {
            {"psych_eval", "Psychoeducational Cognitive & Achievement Summary",
                "WISC-V and WIAT-4 battery completed with guardian consent. Verbal comprehension in high-average range; targeted support recommended for reading fluency and processing speed."},
            {"clinical", "Speech-Language Progress Consultation",
                "Student generalizing expressive syntax frames during science lab discussions with minimal visual prompting."},
            {"meeting_notes", "Annual IEP Review Team Minutes",
                "Parent, general education teacher, case manager, and LEA representative reviewed benchmark progress and agreed to maintain 85% general education LRE placement."},
            {"behavior_plan", "Positive Behavior Intervention Plan Review",
                "Antecedent choice-boards and scheduled sensory breaks reduced classroom escape episodes by 70% over the past six weeks."},
            {"clinical", "Occupational Therapy Fine-Motor Assessment",
                "Adaptive pencil grip and keyboarding accommodations significantly improved written output endurance during 40-minute blocks."},
            {"meeting_notes", "Section 504 Periodic Re-Evaluation Minutes",
                "Team confirmed ongoing need for extended test time, preferential seating, and clinic health pass access across all core classes."},
            {"psych_eval", "Triennial Re-Evaluation Eligibility Review",
                "Multidisciplinary Evaluation Team verified continued IDEA eligibility with updated classroom observation and parent rating scales."},
            {"clinical", "Assistive Technology Read-Aloud Trial",
                "Text-to-speech toolbar enabled independent comprehension on grade-level social studies primary sources."},
            {"behavior_plan", "Functional Behavior Assessment Summary",
                "Direct ABC observations across three instructional blocks identified difficult independent writing transitions as primary trigger; pre-teaching routine added."},
            {"meeting_notes", "Postsecondary Transition Planning Conference",
                "Student participated directly in transition interview, selecting skilled trades exploration and community college tour for spring semester."},
            {"clinical", "Social Work Group Progress Note",
                "Practiced peer turn-taking and frustration self-rating scale; generalized coping steps during afternoon advisory."},
            {"meeting_notes", "Accommodation Implementation Fidelity Check",
                "All four core teachers verified receipt and active classroom application of current IEP testing and instructional accommodations."}
        };

        if (!activePlans.isEmpty()) {
            for (int i = 0; i < spedNotes.length; i++) {
                SupportPlanRow plan = activePlans.get(i % activePlans.size());
                String noteType = spedNotes[i][0];
                String title = spedNotes[i][1];
                String plaintext = spedNotes[i][2];
                String slug = ctx.districtSlug().trim().toLowerCase(Locale.ROOT);
                String aad = slug + "|" + plan.id() + "|" + plan.studentId();
                String ciphertext = encryptEnvelope(
                        SPED_CONFORMANCE_KEK_LABEL, DEFAULT_KEK_VERSION, SPED_CRYPTO_PURPOSE,
                        slug, aad, plaintext);

                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.plan_clinical_notes
                                    WHERE support_plan_id = ? AND title = ?
                                )
                                    INSERT INTO dbo.plan_clinical_notes (
                                        support_plan_id, student_id, note_type, title,
                                        body_ciphertext, kek_version, author_user_id
                                    )
                                    VALUES (?, ?, ?, ?, ?, ?, ?)
                                """)
                        .params(
                                plan.id(), title,
                                plan.id(), plan.studentId(), noteType, title,
                                ciphertext, DEFAULT_KEK_VERSION, ctx.spedUserId())
                        .update();
            }
        }

        // 5j. 12 Append-Only FERPA Disclosure Logs (V061 — THROW 51030 safe)
        Object[][] disclosures = {
            {"Registrar", "Ann Arbor Public Schools", "transfer_enrollment",
                "Incoming transfer student cumulative record request under 34 CFR 99.31(a)(2).",
                "[\"transcript\",\"immunizations\",\"attendance_summary\"]", "transfer_records_packet"},
            {"Admissions Processing", "University of Michigan", "parent_consent",
                "Signed guardian and student transcript release for early action application.",
                "[\"official_transcript\",\"gpa_summary\"]", "pesc_transcript_export"},
            {"State Reporting Desk", "Michigan CEPI / MSDS", "state_reporting",
                "Mandatory Fall General Collection pupil membership submission (MCL 388.1619).",
                "[\"demographics\",\"enrollment\",\"attendance\"]", "msds_fall_general"},
            {"Assessment Operations", "NWEA Assessment Analytics", "school_official",
                "Benchmark growth rostering under signed Vendor DPA (34 CFR 99.31(a)(1)(i)(B)).",
                "[\"rosters\",\"grade_level\"]", "oneroster_sync"},
            {"Medicaid School Services", "Michigan MDHHS Billing Audit", "audit_evaluation",
                "Parental consent on file for school-based speech therapy Medicaid reimbursement review.",
                "[\"service_minutes\",\"iep_eligibility\"]", "medicaid_837p_audit"},
            {"Emergency Responders", "Plymouth Community EMS", "health_safety_emergency",
                "Articulable emergency disclosure of severe allergy action plan during anaphylaxis response.",
                "[\"health_alert\",\"emergency_contacts\"]", "emergency_stock_response"},
            {"Student Services", "Washtenaw Intermediate School District", "school_official",
                "Regional special education itinerant SLP and OT service coordination.",
                "[\"iep_accommodations\",\"service_schedule\"]", "isd_consortium_handoff"},
            {"Financial Aid Verification", "Washtenaw Community College", "financial_aid",
                "Dual-enrollment tuition eligibility verification requested by student and guardian.",
                "[\"enrollment_verification\",\"grade_level\"]", "dual_enrollment_verify"},
            {"Admissions Processing", "Michigan State University", "parent_consent",
                "Guardian-authorized electronic high school transcript delivery.",
                "[\"official_transcript\",\"class_rank\"]", "pesc_transcript_export"},
            {"Accreditation Review Panel", "Cognia Midwest Accreditation", "accreditation",
                "De-identified program review sample inspected on site for district accreditation.",
                "[\"graduation_progress\",\"assessment_summary\"]", "accreditation_review"},
            {"Registrar", "Saline Area Schools", "transfer_enrollment",
                "Records transfer for relocating family under 34 CFR 99.34.",
                "[\"cumulative_ca60\",\"special_programs_summary\"]", "transfer_records_packet"},
            {"Title I Evaluation Unit", "Michigan Dept. of Education", "audit_evaluation",
                "Annual Title I / Section 31a longitudinal assessment compliance review.",
                "[\"assessment_proficiency\",\"program_participation\"]", "mde_title_i_eval"}
        };

        for (int i = 0; i < disclosures.length; i++) {
            StudentRow stu = ctx.allStudents().get((i * 6) % ctx.allStudents().size());
            Object[] d = disclosures[i];
            boolean isEmergency = "health_safety_emergency".equals(d[2]);
            Instant discAt = now.minus(2 + (i * 2L), ChronoUnit.DAYS);

            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.ferpa_disclosure_logs
                                WHERE student_id = ? AND recipient_party = ? AND source_action = ?
                            )
                                INSERT INTO dbo.ferpa_disclosure_logs (
                                    student_id, disclosed_at, disclosed_by_user_id,
                                    recipient_party, recipient_organization, ferpa_exception_code,
                                    legitimate_interest_basis, record_categories_json,
                                    redisclosure_notice_included, articulable_threat_notes, source_action
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1, ?, ?)
                            """)
                    .params(
                            stu.id(), d[0], d[5],
                            stu.id(), utc(discAt), ctx.registrarId(),
                            d[0], d[1], d[2], d[3], d[4],
                            nullableText(isEmergency
                                    ? "Acute anaphylactic symptoms requiring immediate EMS medication history disclosure."
                                    : null),
                            d[5])
                    .update();
        }

        // 5k. 2 Annual Privacy Notices (V061)
        Object[][] notices = {
            {"ferpa_annual", YEAR_START.minusDays(10),
                "District Family Portal, Multilingual Email Digest & Back-to-School Packet",
                "https://families.alderridge.k12.mi.us/privacy/ferpa-annual-notice-2026"},
            {"directory_info", YEAR_START.minusDays(10),
                "District Website, Annual Data Confirmation & Printed Family Handbook",
                "https://families.alderridge.k12.mi.us/privacy/directory-opt-out-notice-2026"}
        };
        for (Object[] n : notices) {
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.annual_privacy_notices
                                WHERE school_year_id = ? AND notice_kind = ?
                            )
                                INSERT INTO dbo.annual_privacy_notices (
                                    school_year_id, notice_kind, published_on,
                                    distribution_channel, notice_url, recorded_by_user_id
                                )
                                VALUES (?, ?, ?, ?, ?, ?)
                            """)
                    .params(
                            ctx.yearId(), n[0],
                            ctx.yearId(), n[0], Date.valueOf((LocalDate) n[1]),
                            n[2], n[3], ctx.adminId())
                    .update();
        }

        // 5l. 6 Active Vendor Data Privacy Agreements (V072)
        Object[][] vendors = {
            {"nwea_assessment", "NWEA Assessment Analytics", LocalDate.of(2025, 7, 1), LocalDate.of(2028, 6, 30),
                "[\"assessments\",\"demographics\",\"rosters\"]", "MI-DPA-2025-0104"},
            {"greatlakes_bus_routing", "Great Lakes Pupil Routing Systems", LocalDate.of(2025, 8, 15), LocalDate.of(2027, 8, 14),
                "[\"transportation\",\"addresses\",\"emergency_contacts\"]", "MI-DPA-2025-0211"},
            {"harbor_meal_pos", "Harbor Child Nutrition POS", LocalDate.of(2025, 7, 1), LocalDate.of(2028, 6, 30),
                "[\"meal_accounts\",\"dietary_alerts\",\"rosters\"]", "MI-DPA-2025-0309"},
            {"canvas_lms_federation", "Canvas Instructional LMS", LocalDate.of(2025, 6, 20), LocalDate.of(2028, 6, 19),
                "[\"rosters\",\"grades\",\"assignments\"]", "MI-DPA-2025-0418"},
            {"lakeshore_tutoring", "Lakeshore Academic Tutoring Collaborative", LocalDate.of(2026, 1, 10), LocalDate.of(2028, 1, 9),
                "[\"mtss_goals\",\"attendance_summary\",\"rosters\"]", "MI-DPA-2026-0052"},
            {"michigan_school_portraits", "Michigan School Portraits Studio", LocalDate.of(2025, 9, 1), LocalDate.of(2027, 8, 31),
                "[\"directory_info\",\"student_photos\"]", "MI-DPA-2025-0512"}
        };
        for (Object[] v : vendors) {
            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.vendor_data_agreements WHERE vendor_key = ?)
                                INSERT INTO dbo.vendor_data_agreements (
                                    vendor_key, vendor_name, dpa_signed_on, expires_on,
                                    school_official_exception, data_categories_json,
                                    contract_reference, active, recorded_by_user_id
                                )
                                VALUES (?, ?, ?, ?, 1, ?, ?, 1, ?)
                            """)
                    .params(
                            v[0],
                            v[0], v[1], Date.valueOf((LocalDate) v[2]), Date.valueOf((LocalDate) v[3]),
                            v[4], v[5], ctx.adminId())
                    .update();
        }
    }

    // ---- Shared Helpers ----------------------------------------------------------------------------

    private static List<LocalDate> recentInstructionalWeekdays(LocalDate today, int count) {
        List<LocalDate> days = new ArrayList<>(count);
        LocalDate cursor = today;
        while (days.size() < count) {
            DayOfWeek dow = cursor.getDayOfWeek();
            if (dow != DayOfWeek.SATURDAY && dow != DayOfWeek.SUNDAY) {
                days.add(cursor);
            }
            cursor = cursor.minusDays(1);
        }
        return days;
    }

    private static StudentRow findStudentOrDefault(List<StudentRow> all, long studentId, StudentRow fallback) {
        for (StudentRow s : all) {
            if (s.id() == studentId) {
                return s;
            }
        }
        return fallback;
    }

    private static boolean isK3Grade(String gradeLevel) {
        if (gradeLevel == null) {
            return false;
        }
        String g = gradeLevel.trim().toUpperCase(Locale.ROOT);
        return "K".equals(g) || "KG".equals(g) || "01".equals(g) || "1".equals(g)
                || "02".equals(g) || "2".equals(g) || "03".equals(g) || "3".equals(g);
    }

    private static int clampPct(int value) {
        return Math.max(1, Math.min(99, value));
    }

    private static BigDecimal clampWida(BigDecimal value) {
        BigDecimal min = new BigDecimal("1.00");
        BigDecimal max = new BigDecimal("6.00");
        BigDecimal scaled = value.setScale(2, RoundingMode.HALF_UP);
        if (scaled.compareTo(min) < 0) {
            return min;
        }
        if (scaled.compareTo(max) > 0) {
            return max;
        }
        return scaled;
    }

    private static String proficiencyForPct(int percentile) {
        if (percentile >= 82) {
            return "advanced";
        }
        if (percentile >= 50) {
            return "proficient";
        }
        if (percentile >= 28) {
            return "partially_proficient";
        }
        return "not_proficient";
    }

    private static String normalizeSupportedLang(String raw) {
        if (raw == null || raw.isBlank()) {
            return "en";
        }
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        if (lower.startsWith("es")) {
            return "es";
        }
        if (lower.startsWith("ar")) {
            return "ar";
        }
        if (lower.startsWith("bn")) {
            return "bn";
        }
        return "en";
    }

    private static String encryptEnvelope(
            String kekLabel,
            String kekVersion,
            String purpose,
            String districtSlug,
            String aadContext,
            String plaintext) {
        String slug = districtSlug.trim().toLowerCase(Locale.ROOT);
        byte[] kekKey = sha256Bytes(kekLabel + ":" + kekVersion);
        byte[] dekBytes = new byte[32];
        byte[] dekIdBytes = new byte[8];
        try {
            SEED_CRYPTO_RANDOM.nextBytes(dekBytes);
            SEED_CRYPTO_RANDOM.nextBytes(dekIdBytes);
            String dekId = HexFormat.of().formatHex(dekIdBytes);

            byte[] wrapHeader = new byte[] {ENVELOPE_FORMAT_V2};
            byte[] wrapAad = concatBytes(
                    wrapHeader,
                    ("hydrogen-dr/dek-wrap/v2:" + slug + ":" + kekVersion + ":" + purpose + ":" + dekId)
                            .getBytes(StandardCharsets.UTF_8));
            byte[] wrappedBlob = aesGcmSeal(kekKey, wrapHeader, dekBytes, wrapAad);
            String encodedDek = "wdek2:" + slug + ":" + kekVersion + ":" + purpose + ":" + dekId + ":"
                    + Base64.getUrlEncoder().withoutPadding().encodeToString(wrappedBlob);

            byte[] dataHeader = new byte[1 + dekIdBytes.length];
            dataHeader[0] = ENVELOPE_FORMAT_V2;
            System.arraycopy(dekIdBytes, 0, dataHeader, 1, dekIdBytes.length);
            byte[] dataAad = concatBytes(
                    dataHeader,
                    ("hydrogen-dr/data/v2:" + slug + ":" + purpose + ":" + aadContext)
                            .getBytes(StandardCharsets.UTF_8));
            byte[] sealedData = aesGcmSeal(
                    dekBytes, dataHeader, plaintext.getBytes(StandardCharsets.UTF_8), dataAad);
            String encodedCt = Base64.getUrlEncoder().withoutPadding().encodeToString(sealedData);

            return "{\"v\":2,\"dek\":\"" + encodedDek + "\",\"ct\":\"" + encodedCt + "\"}";
        } finally {
            Arrays.fill(kekKey, (byte) 0);
            Arrays.fill(dekBytes, (byte) 0);
        }
    }

    private static byte[] aesGcmSeal(byte[] keyBytes, byte[] header, byte[] plaintext, byte[] aad) {
        byte[] nonce = new byte[GCM_NONCE_BYTES];
        SEED_CRYPTO_RANDOM.nextBytes(nonce);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(
                    Cipher.ENCRYPT_MODE,
                    new SecretKeySpec(keyBytes, "AES"),
                    new GCMParameterSpec(GCM_TAG_BITS, nonce));
            cipher.updateAAD(aad);
            byte[] sealed = cipher.doFinal(plaintext);
            byte[] out = new byte[header.length + GCM_NONCE_BYTES + sealed.length];
            System.arraycopy(header, 0, out, 0, header.length);
            System.arraycopy(nonce, 0, out, header.length, GCM_NONCE_BYTES);
            System.arraycopy(sealed, 0, out, header.length + GCM_NONCE_BYTES, sealed.length);
            return out;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-256-GCM encryption failed while seeding showcase records", e);
        }
    }

    private static byte[] concatBytes(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    private static byte[] sha256Bytes(String input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String sha256Hex(String input) {
        return HexFormat.of().formatHex(sha256Bytes(input));
    }

    private static String escapeJson(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\r", "\\r")
                .replace("\n", "\\n");
    }

    private static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static Object nullableLong(Long value) {
        return value == null ? new SqlParameterValue(Types.BIGINT, null) : value;
    }

    private static Object nullableInt(Integer value) {
        return value == null ? new SqlParameterValue(Types.INTEGER, null) : value;
    }

    private static Object nullableText(String value) {
        return value == null ? new SqlParameterValue(Types.NVARCHAR, null) : value;
    }

    private static Object nullableDate(LocalDate value) {
        return value == null ? new SqlParameterValue(Types.DATE, null) : Date.valueOf(value);
    }

    private static Object nullableTimestamp(LocalDateTime value) {
        return value == null ? new SqlParameterValue(Types.TIMESTAMP, null) : Timestamp.valueOf(value);
    }

    private static Long userId(JdbcClient db, String email) {
        return db.sql("SELECT TOP (1) id FROM dbo.users WHERE email = ?")
                .param(email).query(Long.class).optional().orElse(null);
    }

    private static long userIdOr(JdbcClient db, String email, long fallbackId) {
        Long id = userId(db, email);
        return id != null ? id : fallbackId;
    }

    private static Long schoolId(JdbcClient db, String name) {
        return db.sql("SELECT TOP (1) id FROM dbo.schools WHERE name = ?")
                .param(name).query(Long.class).optional().orElse(null);
    }
}
