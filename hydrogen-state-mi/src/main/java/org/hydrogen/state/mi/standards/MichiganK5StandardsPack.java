package org.hydrogen.state.mi.standards;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.hydrogen.spi.standards.StandardsCatalogPack;

/**
 * Pure-JVM Michigan K-5 starter standards catalog aligned to the Michigan Academic Standards (ELA, Math,
 * Michigan Science Standards, K-12 Social Studies, Arts, Physical Education) plus a shared Learner &amp; Work
 * Habits domain. Grades {@code K}..{@code 5} carry the four core domains; {@link #ALL_K5} carries the shared
 * Specials (Art, Music, PE) and Learner &amp; Work Habits. Everything is fully editable per district after a
 * one-click import.
 */
public final class MichiganK5StandardsPack implements StandardsCatalogPack {

    public static final String PACK_CODE = "mi-mde-k5-2026";

    private static final List<String> GRADES = List.of("K", "1", "2", "3", "4", "5", ALL_K5);

    private static final String[] SCIENCE_REFS = {
        "K-PS2|K-LS1|K-ESS2", "1-PS4|1-LS1|1-ESS1", "2-PS1|2-LS2|2-ESS1",
        "3-PS2|3-LS1|3-ESS2", "4-PS3|4-LS1|4-ESS1", "5-PS1|5-LS1|5-ESS1"
    };

    @Override
    public String packCode() {
        return PACK_CODE;
    }

    @Override
    public String displayName() {
        return "Michigan K-5 Academic Standards (MDE) starter pack";
    }

    @Override
    public List<String> supportedGrades() {
        return GRADES;
    }

    @Override
    public List<StandardDomainSpec> domainsForGrade(String gradeLevel) {
        String g = gradeLevel == null ? "" : gradeLevel.trim().toUpperCase();
        if (ALL_K5.equals(g)) {
            return sharedDomains();
        }
        int idx = GRADES.indexOf(g);
        if (idx < 0 || idx >= 6) {
            return List.of();
        }
        List<StandardDomainSpec> out = new ArrayList<>();
        out.add(new StandardDomainSpec("ELA", "English Language Arts",
                names("Artes del lenguaje en ingl\u00e9s", "\u0627\u0644\u0644\u063a\u0629 \u0627\u0644\u0625\u0646\u062c\u0644\u064a\u0632\u064a\u0629 \u0648\u0641\u0646\u0648\u0646 \u0627\u0644\u0644\u063a\u0629",
                        "\u0987\u0982\u09b0\u09c7\u099c\u09bf \u09ad\u09be\u09b7\u09be \u0993 \u09b8\u09be\u09b9\u09bf\u09a4\u09cd\u09af"),
                "core", 10, ela(g)));
        out.add(new StandardDomainSpec("MATH", "Mathematics",
                names("Matem\u00e1ticas", "\u0627\u0644\u0631\u064a\u0627\u0636\u064a\u0627\u062a", "\u0997\u09a3\u09bf\u09a4"),
                "core", 20, math(g)));
        out.add(new StandardDomainSpec("SCI", "Science",
                names("Ciencias", "\u0627\u0644\u0639\u0644\u0648\u0645", "\u09ac\u09bf\u099c\u09cd\u099e\u09be\u09a8"),
                "core", 30, science(g, idx)));
        out.add(new StandardDomainSpec("SS", "Social Studies",
                names("Estudios sociales", "\u0627\u0644\u062f\u0631\u0627\u0633\u0627\u062a \u0627\u0644\u0627\u062c\u062a\u0645\u0627\u0639\u064a\u0629",
                        "\u09b8\u09ae\u09be\u099c \u09ac\u09bf\u099c\u09cd\u099e\u09be\u09a8"),
                "core", 40, socialStudies(g)));
        return List.copyOf(out);
    }

    @Override
    public List<ProficiencyScaleSpec> defaultScales() {
        return List.of(
                new ProficiencyScaleSpec("academic", "K-5 Academic Mastery (4-Point)", List.of(
                        level("4", "4.00", true, "Exceeds", "Exceeds Standard",
                                "Supera el est\u00e1ndar", "\u064a\u0641\u0648\u0642 \u0627\u0644\u0645\u0639\u064a\u0627\u0631", "\u09ae\u09be\u09a8 \u0985\u09a4\u09bf\u0995\u09cd\u09b0\u09ae \u0995\u09b0\u09c7"),
                        level("3", "3.00", true, "Meets", "Meets Standard",
                                "Cumple el est\u00e1ndar", "\u064a\u062d\u0642\u0642 \u0627\u0644\u0645\u0639\u064a\u0627\u0631", "\u09ae\u09be\u09a8 \u09aa\u09c2\u09b0\u09a3 \u0995\u09b0\u09c7"),
                        level("2", "2.00", true, "Progressing", "Progressing Toward Standard",
                                "Progresa hacia el est\u00e1ndar", "\u064a\u062a\u0642\u062f\u0645 \u0646\u062d\u0648 \u0627\u0644\u0645\u0639\u064a\u0627\u0631",
                                "\u09ae\u09be\u09a8\u09c7\u09b0 \u09a6\u09bf\u0995\u09c7 \u0985\u0997\u09cd\u09b0\u09b8\u09b0 \u09b9\u099a\u09cd\u099b\u09c7"),
                        level("1", "1.00", true, "Concern", "Area of Concern",
                                "\u00c1rea de preocupaci\u00f3n", "\u0645\u062c\u0627\u0644 \u0642\u0644\u0642", "\u0989\u09a6\u09cd\u09ac\u09c7\u0997\u09c7\u09b0 \u0995\u09cd\u09b7\u09c7\u09a4\u09cd\u09b0"),
                        level("NA", "0.00", false, "Not assessed", "Not Assessed This Term",
                                "No evaluado este per\u00edodo", "\u0644\u0645 \u064a\u064f\u0642\u064a\u064e\u0651\u0645 \u0647\u0630\u0627 \u0627\u0644\u0641\u0635\u0644",
                                "\u098f\u0987 \u09ae\u09c7\u09af\u09bc\u09be\u09a6\u09c7 \u09ae\u09c2\u09b2\u09cd\u09af\u09be\u09af\u09bc\u09bf\u09a4 \u09b9\u09af\u09bc\u09a8\u09bf"))),
                new ProficiencyScaleSpec("habits", "Learner & Work Habits (3-Point)", List.of(
                        level("C", "3.00", true, "Consistently", "Consistently",
                                "Siempre", "\u0628\u0627\u0633\u062a\u0645\u0631\u0627\u0631", "\u09b8\u09ac\u09b8\u09ae\u09af\u09bc"),
                        level("S", "2.00", true, "Sometimes", "Sometimes",
                                "A veces", "\u0623\u062d\u064a\u0627\u0646\u064b\u0627", "\u09ae\u09be\u099d\u09c7 \u09ae\u09be\u099d\u09c7"),
                        level("R", "1.00", true, "Rarely", "Rarely / Needs Support",
                                "Rara vez o necesita apoyo", "\u0646\u0627\u062f\u0631\u064b\u0627 \u0623\u0648 \u064a\u062d\u062a\u0627\u062c \u0625\u0644\u0649 \u062f\u0639\u0645",
                                "\u0995\u09a6\u09be\u099a\u09bf\u09ce \u09ac\u09be \u09b8\u09b9\u09be\u09af\u09bc\u09a4\u09be \u09aa\u09cd\u09b0\u09af\u09bc\u09cb\u099c\u09a8"),
                        level("NA", "0.00", false, "Not observed", "Not Observed",
                                "No observado", "\u0644\u0645 \u064a\u064f\u0644\u0627\u062d\u064e\u0638", "\u09aa\u09b0\u09cd\u09af\u09ac\u09c7\u0995\u09cd\u09b7\u09a3 \u0995\u09b0\u09be \u09b9\u09af\u09bc\u09a8\u09bf"))));
    }

    /** Standards CSV (see {@link StandardsCatalogPack#CSV_HEADER}) for the whole pack. */
    public String exportCsv() {
        return StandardsCatalogPack.writeCsv(toCsvRows());
    }

    /** Fail-closed parse of a district standards CSV. */
    public CsvParseResult importCsv(String csv) {
        return StandardsCatalogPack.parseCsv(csv);
    }

    // ---- Shared ALL_K5 domains ---------------------------------------------------------------------------

    private static List<StandardDomainSpec> sharedDomains() {
        return List.of(
                new StandardDomainSpec("ART", "Art",
                        names("Arte", "\u0627\u0644\u0641\u0646\u0648\u0646", "\u09b6\u09bf\u09b2\u09cd\u09aa\u0995\u09b2\u09be"), "specials", 50, List.of(
                        std("ART.CR", "VA:Cr", "Creates and explores artistic ideas and work", "Crea y explora ideas y obras art\u00edsticas", 1),
                        std("ART.PR", "VA:Pr", "Presents and shares artwork", "Presenta y comparte obras de arte", 2),
                        std("ART.RE", "VA:Re", "Responds to and interprets art", "Responde a e interpreta el arte", 3))),
                new StandardDomainSpec("MUSIC", "Music",
                        names("M\u00fasica", "\u0627\u0644\u0645\u0648\u0633\u064a\u0642\u0649", "\u09b8\u0982\u0997\u09c0\u09a4"), "specials", 60, List.of(
                        std("MUS.CR", "MU:Cr", "Creates and improvises musical ideas", "Crea e improvisa ideas musicales", 1),
                        std("MUS.PR", "MU:Pr", "Performs music with accuracy and expression", "Interpreta m\u00fasica con precisi\u00f3n y expresi\u00f3n", 2),
                        std("MUS.RE", "MU:Re", "Responds to and describes music", "Responde a la m\u00fasica y la describe", 3))),
                new StandardDomainSpec("PE", "Physical Education",
                        names("Educaci\u00f3n f\u00edsica", "\u0627\u0644\u062a\u0631\u0628\u064a\u0629 \u0627\u0644\u0628\u062f\u0646\u064a\u0629", "\u09b6\u09be\u09b0\u09c0\u09b0\u09bf\u0995 \u09b6\u09bf\u0995\u09cd\u09b7\u09be"), "specials", 70, List.of(
                        std("PE.S1", "PE.S1", "Demonstrates motor skills and movement patterns", "Demuestra destrezas motrices y patrones de movimiento", 1),
                        std("PE.S2", "PE.S2", "Applies movement concepts and strategies", "Aplica conceptos y estrategias de movimiento", 2),
                        std("PE.S3", "PE.S3", "Participates in activity and shows good sportsmanship", "Participa en la actividad y muestra buen esp\u00edritu deportivo", 3))),
                new StandardDomainSpec("HABITS", "Learner & Work Habits",
                        names("H\u00e1bitos de aprendizaje y trabajo", "\u0639\u0627\u062f\u0627\u062a \u0627\u0644\u062a\u0639\u0644\u0645 \u0648\u0627\u0644\u0639\u0645\u0644",
                                "\u09b6\u09c7\u0996\u09be\u09b0 \u0993 \u0995\u09be\u099c\u09c7\u09b0 \u0985\u09ad\u09cd\u09af\u09be\u09b8"),
                        "learner_habits", 80, List.of(
                        std("HAB.RESP", "MI-LWH.1", "Takes responsibility and follows directions", "Asume responsabilidad y sigue instrucciones", 1),
                        std("HAB.COOP", "MI-LWH.2", "Works cooperatively and respectfully with others", "Trabaja con otros de forma cooperativa y respetuosa", 2),
                        std("HAB.EFFORT", "MI-LWH.3", "Shows effort and perseveres with challenging tasks", "Se esfuerza y persevera en tareas dif\u00edciles", 3),
                        std("HAB.ORG", "MI-LWH.4", "Organizes materials and manages time", "Organiza los materiales y administra el tiempo", 4))));
    }

    // ---- Grade-level core domains ------------------------------------------------------------------------

    private static List<ReportingStandardSpec> ela(String g) {
        return List.of(
                std("ELA.RL", g + ".RL.1", "Reading literature: key ideas, retelling and details", "Lectura de literatura: ideas clave, recuento y detalles", 1),
                std("ELA.RI", g + ".RI.1", "Reading informational text: key ideas and details", "Lectura de textos informativos: ideas clave y detalles", 2),
                std("ELA.RF", g + ".RF.3", "Foundational skills: phonics, word recognition and fluency", "Destrezas fundamentales: fon\u00e9tica, reconocimiento de palabras y fluidez", 3),
                std("ELA.W", g + ".W.2", "Writing: opinion, informative and narrative", "Escritura: opini\u00f3n, informativa y narrativa", 4),
                std("ELA.SL", g + ".SL.1", "Speaking and listening: collaboration and presentation", "Expresi\u00f3n oral y comprensi\u00f3n auditiva: colaboraci\u00f3n y presentaci\u00f3n", 5),
                std("ELA.L", g + ".L.1", "Language: conventions, vocabulary and word use", "Lenguaje: convenciones, vocabulario y uso de palabras", 6));
    }

    private static List<ReportingStandardSpec> math(String g) {
        List<ReportingStandardSpec> out = new ArrayList<>();
        int sort = 1;
        if ("K".equals(g)) {
            out.add(std("MATH.CC", "K.CC", "Counting and cardinality", "Conteo y cardinalidad", sort++));
        }
        out.add(std("MATH.OA", g + ".OA", "Operations and algebraic thinking", "Operaciones y pensamiento algebraico", sort++));
        out.add(std("MATH.NBT", g + ".NBT", "Number and operations in base ten", "N\u00famero y operaciones en base diez", sort++));
        if (List.of("3", "4", "5").contains(g)) {
            out.add(std("MATH.NF", g + ".NF", "Number and operations: fractions", "N\u00famero y operaciones: fracciones", sort++));
        }
        out.add(std("MATH.MD", g + ".MD", "Measurement and data", "Medici\u00f3n y datos", sort++));
        out.add(std("MATH.G", g + ".G", "Geometry", "Geometr\u00eda", sort));
        return out;
    }

    private static List<ReportingStandardSpec> science(String g, int idx) {
        String[] refs = SCIENCE_REFS[idx].split("\\|");
        return List.of(
                std("SCI.PS", refs[0], "Physical science: matter, motion and energy", "Ciencias f\u00edsicas: materia, movimiento y energ\u00eda", 1),
                std("SCI.LS", refs[1], "Life science: organisms and their environments", "Ciencias de la vida: organismos y su entorno", 2),
                std("SCI.ESS", refs[2], "Earth and space science: Earth systems and patterns", "Ciencias de la Tierra y el espacio: sistemas y patrones", 3));
    }

    private static List<ReportingStandardSpec> socialStudies(String g) {
        return List.of(
                std("SS.H", g + "-H", "History: people, events and change over time", "Historia: personas, sucesos y cambios a lo largo del tiempo", 1),
                std("SS.G", g + "-G", "Geography: places, maps and human-environment interaction", "Geograf\u00eda: lugares, mapas e interacci\u00f3n con el entorno", 2),
                std("SS.C", g + "-C", "Civics and government: rights, rules and responsibilities", "C\u00edvica y gobierno: derechos, reglas y responsabilidades", 3),
                std("SS.E", g + "-E", "Economics: needs, wants, goods and services", "Econom\u00eda: necesidades, deseos, bienes y servicios", 4));
    }

    // ---- Builders ----------------------------------------------------------------------------------------

    private static ReportingStandardSpec std(String code, String ref, String en, String es, int sort) {
        return new ReportingStandardSpec(code, ref, en, Map.of("es", es), sort);
    }

    private static Map<String, String> names(String es, String ar, String bn) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("es", es);
        m.put("ar", ar);
        m.put("bn", bn);
        return m;
    }

    private static ScaleLevelSpec level(
            String code, String rank, boolean assessed, String shortEn, String descEn, String es, String ar, String bn) {
        return new ScaleLevelSpec(code, rank, assessed, shortEn, descEn, names(es, ar, bn));
    }
}
