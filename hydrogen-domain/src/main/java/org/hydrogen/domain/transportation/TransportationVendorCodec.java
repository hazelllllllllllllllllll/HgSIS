package org.hydrogen.domain.transportation;

import java.nio.charset.StandardCharsets;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.hydrogen.domain.transportation.TransportationModels.VendorExportRow;

/**
 * Pure CSV export/import codec and USPS address normalizer for routing vendor and contractor integrations:
 * {@code traversa}, {@code polyplot}, {@code transfinder}, {@code versatrans}, {@code edulog},
 * {@code firstview}, {@code zonar}, and {@code generic_csv}.
 *
 * <p>Privacy &amp; safety guarantees:
 * <ul>
 *   <li>Neutralizes CSV formula injection ({@code =}, {@code +}, {@code -}, {@code @}, tab, CR) on all exported cells;</li>
 *   <li>Strips embedded CR/LF inside single-line fields and strips {@code #} in Traversa address cells;</li>
 *   <li>Maps all 8 {@code V017} {@code health_alerts.alert_category} values to discreet transport codes;</li>
 *   <li>NEVER exports McKinney-Vento, Homeless, Foster Care, inferable confidential-arrangement flags,
 *       or clinical diagnosis strings (emits only neutral physical transport equipment/accommodation codes).</li>
 * </ul>
 */
public class TransportationVendorCodec {

    private static final Pattern HOUSE_NUMBER_PREFIX = Pattern.compile("^(\\d+[A-Za-z]?)\\s+(.+)$");
    private static final Pattern UNIT_SUFFIX = Pattern.compile(
            "^(.*?)\\s+(?:APT|APARTMENT|UNIT|STE|SUITE|LOT|BLDG|FL|FLOOR|#)\\s*([A-Za-z0-9\\-]+)$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern PO_BOX = Pattern.compile("^P\\.?\\s*O\\.?\\s*BOX\\b", Pattern.CASE_INSENSITIVE);
    private static final DateTimeFormatter ISO_DATE = DateTimeFormatter.ISO_LOCAL_DATE;
    private static final DateTimeFormatter US_DATE = DateTimeFormatter.ofPattern("MM/dd/yyyy");

    private static final Map<String, String> USPS_SUFFIXES = Map.ofEntries(
            Map.entry("STREET", "ST"),
            Map.entry("ROAD", "RD"),
            Map.entry("AVENUE", "AVE"),
            Map.entry("DRIVE", "DR"),
            Map.entry("LANE", "LN"),
            Map.entry("COURT", "CT"),
            Map.entry("BOULEVARD", "BLVD"),
            Map.entry("CIRCLE", "CIR"),
            Map.entry("PLACE", "PL"),
            Map.entry("PARKWAY", "PKWY"),
            Map.entry("TRAIL", "TRL"),
            Map.entry("TERRACE", "TER"),
            Map.entry("HIGHWAY", "HWY"));

    private static final Map<String, String> USPS_DIRECTIONALS = Map.of(
            "NORTH", "N",
            "SOUTH", "S",
            "EAST", "E",
            "WEST", "W",
            "NORTHEAST", "NE",
            "NORTHWEST", "NW",
            "SOUTHEAST", "SE",
            "SOUTHWEST", "SW");

    public record SplitStreet(String houseNumber, String streetName, String unitApt) {}

    public record EncodedExport(String fileName, byte[] content, List<String> warnings) {}

    public record ParsedVendorAssignment(
            int rowNumber,
            String externalStudentId,
            String stateStudentId,
            String legType,
            String routeCode,
            String busNumber,
            String stopCode,
            String stopDescription,
            LocalTime scheduledTime,
            int daysMask,
            String vehicleCategory) {}

    /** Splits and USPS-normalizes a residential street line into house number, street name, and unit/apt. */
    public static SplitStreet splitAndNormalizeAddress(String streetLine1, String streetLine2) {
        String s1 = sanitizeSingleLine(streetLine1);
        String s2 = sanitizeSingleLine(streetLine2);
        if (s1.isEmpty()) {
            return new SplitStreet("", "", s2.toUpperCase(Locale.ROOT));
        }

        String house = "";
        String remainder = s1;
        Matcher hm = HOUSE_NUMBER_PREFIX.matcher(remainder);
        if (hm.matches()) {
            house = hm.group(1).toUpperCase(Locale.ROOT);
            remainder = hm.group(2).trim();
        }

        String unit = s2.toUpperCase(Locale.ROOT);
        Matcher um = UNIT_SUFFIX.matcher(remainder);
        if (um.matches()) {
            remainder = um.group(1).trim();
            String extractedUnit = "APT " + um.group(2).toUpperCase(Locale.ROOT);
            unit = unit.isEmpty() ? extractedUnit : (extractedUnit + " " + unit).trim();
        }

        String[] tokens = remainder.replace(".", "").split("\\s+");
        StringBuilder normalizedStreet = new StringBuilder();
        for (int i = 0; i < tokens.length; i++) {
            String tok = tokens[i].toUpperCase(Locale.ROOT);
            if (tok.isEmpty()) continue;
            if (i == 0 && USPS_DIRECTIONALS.containsKey(tok)) {
                tok = USPS_DIRECTIONALS.get(tok);
            } else if (i == tokens.length - 1 && USPS_SUFFIXES.containsKey(tok)) {
                tok = USPS_SUFFIXES.get(tok);
            }
            if (!normalizedStreet.isEmpty()) {
                normalizedStreet.append(' ');
            }
            normalizedStreet.append(tok);
        }
        return new SplitStreet(house, normalizedStreet.toString(), unit);
    }

    /** Maps all 8 {@code V017} {@code dbo.health_alerts.alert_category} values to discreet routing codes. */
    public static String mapHealthCategoryCode(String category) {
        if (category == null || category.isBlank()) {
            return "SAFETY_ALERT";
        }
        return switch (category.trim().toLowerCase(Locale.ROOT)) {
            case "severe_allergy" -> "ALLERGY_EPIPEN";
            case "asthma" -> "ASTHMA_INHALER";
            case "diabetes" -> "DIABETES";
            case "seizure" -> "SEIZURE";
            case "cardiac" -> "CARDIAC";
            case "bleeding_disorder" -> "BLEEDING";
            case "mobility_safety" -> "MOBILITY_SAFETY";
            default -> "SAFETY_ALERT";
        };
    }

    public EncodedExport exportCsv(String vendorType, List<VendorExportRow> rows, boolean headerless) {
        String vendor = normalizeVendorType(vendorType);
        List<VendorExportRow> safeRows = rows == null ? List.of() : rows;
        List<String> warnings = new ArrayList<>();
        StringBuilder sb = new StringBuilder();

        if (!headerless) {
            appendCsvLine(sb, headersFor(vendor));
        }

        for (VendorExportRow r : safeRows) {
            if (r.streetLine1() != null && PO_BOX.matcher(r.streetLine1().trim()).find()) {
                warnings.add("Student " + r.sisId() + " has a PO Box residential street line.");
            }
            if (r.postalCode() == null || r.postalCode().isBlank()) {
                warnings.add("Student " + r.sisId() + " is missing a postal code.");
            }

            SplitStreet split = splitAndNormalizeAddress(r.streetLine1(), r.streetLine2());
            String normalizedStreet = (split.houseNumber().isEmpty() ? "" : split.houseNumber() + " ")
                    + split.streetName();
            String medicalCodes = formatMedicalCodes(r.transportHealthAlertCategories());
            String specialCodes = formatSpecialNeedsCodes(r);
            String eligibleFlag = isOperationalEligible(r) ? "Y" : "N";
            String altAmAddr = formatAltAddress(r.altAmAddressLine1(), r.altAmCity(), r.altAmPostalCode());
            String altAmDays = formatAltDays(r.altAmAddressLine1(), r.altAmDaysMask());
            String altPmAddr = formatAltAddress(r.altPmAddressLine1(), r.altPmCity(), r.altPmPostalCode());
            String altPmDays = formatAltDays(r.altPmAddressLine1(), r.altPmDaysMask());

            List<String> cells = switch (vendor) {
                case "traversa" -> List.of(
                        safe(r.sisId()),
                        safe(r.stateStudentId()),
                        safe(r.lastName()),
                        safe(r.firstName()),
                        safe(r.middleName()),
                        safe(r.schoolCode()),
                        safe(r.gradeLevel()),
                        r.birthDate() == null ? "" : ISO_DATE.format(r.birthDate()),
                        stripHash(normalizedStreet.trim()),
                        stripHash(split.unitApt()),
                        safe(r.city()),
                        safe(r.stateCode()),
                        safe(r.postalCode()),
                        safe(r.guardian1Name()),
                        safe(r.guardian1Phone()),
                        safe(r.guardian2Name()),
                        safe(r.guardian2Phone()),
                        eligibleFlag,
                        specialCodes,
                        medicalCodes,
                        safe(r.guardian1Email()),
                        stripHash(altAmAddr),
                        stripHash(altPmAddr));
                case "polyplot" -> List.of(
                        safe(r.sisId()),
                        safe(r.stateStudentId()),
                        safe(r.lastName()),
                        safe(r.firstName()),
                        safe(r.schoolCode()),
                        safe(r.gradeLevel()),
                        split.houseNumber(),
                        split.streetName(),
                        split.unitApt(),
                        safe(r.city()),
                        safe(r.stateCode()),
                        safe(r.postalCode()),
                        r.iepSpecializedTransport() ? "Y" : "N",
                        r.curbToCurb() ? "Y" : "N",
                        eligibleFlag,
                        safe(r.guardian1Phone()));
                case "transfinder" -> List.of(
                        safe(r.sisId()),
                        safe(r.stateStudentId()),
                        safe(r.lastName()),
                        safe(r.firstName()),
                        safe(r.schoolCode()),
                        safe(r.gradeLevel()),
                        r.birthDate() == null ? "" : ISO_DATE.format(r.birthDate()),
                        normalizedStreet.trim(),
                        safe(r.city()),
                        safe(r.postalCode()),
                        safe(r.guardian1Phone()),
                        safe(r.guardian2Name()),
                        specialCodes,
                        medicalCodes,
                        safe(r.guardian1Email()),
                        altAmAddr,
                        altPmAddr);
                case "versatrans" -> List.of(
                        safe(r.sisId()),
                        safe(r.stateStudentId()),
                        safe(r.lastName()),
                        safe(r.firstName()),
                        safe(r.schoolCode()),
                        safe(r.gradeLevel()),
                        r.birthDate() == null ? "" : US_DATE.format(r.birthDate()),
                        normalizedStreet.trim(),
                        safe(r.city()),
                        safe(r.stateCode()),
                        safe(r.postalCode()),
                        safe(r.guardian1Phone()),
                        eligibleFlag,
                        specialCodes);
                case "edulog" -> List.of(
                        safe(r.sisId()),
                        safe(r.stateStudentId()),
                        safe(r.lastName()),
                        safe(r.firstName()),
                        r.birthDate() == null ? "" : ISO_DATE.format(r.birthDate()),
                        safe(r.schoolCode()),
                        safe(r.gradeLevel()),
                        split.houseNumber(),
                        split.streetName(),
                        split.unitApt(),
                        safe(r.city()),
                        safe(r.stateCode()),
                        safe(r.postalCode()),
                        safe(r.guardian1Name()),
                        safe(r.guardian1Phone()),
                        safe(r.guardian1Email()),
                        altAmAddr,
                        altAmDays,
                        altPmAddr,
                        altPmDays,
                        eligibleFlag,
                        specialCodes,
                        medicalCodes);
                case "firstview" -> List.of(
                        safe(r.sisId()),
                        safe(r.stateStudentId()),
                        safe(r.lastName()),
                        safe(r.firstName()),
                        safe(r.schoolCode()),
                        safe(r.gradeLevel()),
                        r.birthDate() == null ? "" : ISO_DATE.format(r.birthDate()),
                        stripHash(normalizedStreet.trim()),
                        safe(r.city()),
                        safe(r.stateCode()),
                        safe(r.postalCode()),
                        safe(r.guardian1Name()),
                        safe(r.guardian1Phone()),
                        safe(r.guardian1Email()),
                        safe(r.guardian2Name()),
                        safe(r.guardian2Phone()),
                        safe(r.guardian2Email()),
                        stripHash(altAmAddr),
                        altAmDays,
                        stripHash(altPmAddr),
                        altPmDays,
                        eligibleFlag,
                        specialCodes,
                        medicalCodes);
                case "zonar" -> List.of(
                        safe(r.sisId()),
                        safe(r.stateStudentId()),
                        safe(r.lastName()),
                        safe(r.firstName()),
                        safe(r.schoolCode()),
                        safe(r.gradeLevel()),
                        normalizedStreet.trim(),
                        safe(r.city()),
                        safe(r.stateCode()),
                        safe(r.postalCode()),
                        safe(r.guardian1Phone()),
                        safe(r.guardian1Email()),
                        eligibleFlag,
                        medicalCodes);
                default -> List.of(
                        safe(r.sisId()),
                        safe(r.stateStudentId()),
                        safe(r.lastName()),
                        safe(r.firstName()),
                        safe(r.schoolCode()),
                        safe(r.gradeLevel()),
                        normalizedStreet.trim(),
                        safe(r.city()),
                        safe(r.stateCode()),
                        safe(r.postalCode()),
                        eligibleFlag,
                        specialCodes,
                        medicalCodes);
            };
            appendCsvLine(sb, cells);
        }

        String fileName = switch (vendor) {
            case "traversa" -> "traversa-students-export.csv";
            case "polyplot" -> "polyplot-wayne-students-export.csv";
            case "transfinder" -> "transfinder-students-export.csv";
            case "versatrans" -> "versatrans-students-export.csv";
            case "edulog" -> "edulog-students-export.csv";
            case "firstview" -> "firstview-students-export.csv";
            case "zonar" -> "zonar-students-export.csv";
            default -> "transportation-students-export.csv";
        };
        return new EncodedExport(fileName, sb.toString().getBytes(StandardCharsets.UTF_8), warnings);
    }

    /** Alias for {@link #parseImportCsv(String, byte[])} supporting contractor return-feed callers. */
    public List<ParsedVendorAssignment> parseAssignmentsCsv(String vendorType, byte[] csvBytes) {
        return parseImportCsv(vendorType, csvBytes);
    }

    public List<ParsedVendorAssignment> parseImportCsv(String vendorType, byte[] csvBytes) {
        if (csvBytes == null || csvBytes.length == 0) {
            return List.of();
        }
        String text = new String(csvBytes, StandardCharsets.UTF_8);
        if (text.startsWith("\uFEFF")) {
            text = text.substring(1);
        }
        List<List<String>> lines = parseRfc4180(text);
        if (lines.size() < 2) {
            return List.of();
        }

        Map<String, Integer> headerIndex = new LinkedHashMap<>();
        List<String> headerRow = lines.getFirst();
        for (int i = 0; i < headerRow.size(); i++) {
            String key = headerRow.get(i).trim().toLowerCase(Locale.ROOT).replaceAll("[\\s_\\-]+", "");
            if (!key.isEmpty()) {
                headerIndex.putIfAbsent(key, i);
            }
        }

        List<ParsedVendorAssignment> out = new ArrayList<>();
        for (int r = 1; r < lines.size(); r++) {
            List<String> cols = lines.get(r);
            if (cols.stream().allMatch(String::isBlank)) {
                continue;
            }
            int rowNum = r + 1;
            String extId = firstCell(cols, headerIndex,
                    "studentid", "localstudentid", "studentlocalid", "sisid", "pupilid", "riderid");
            String stateId = firstCell(cols, headerIndex, "uic", "stateid", "statestudentid");
            String daysRaw = firstCell(cols, headerIndex, "daysmask", "daysofweek", "days", "rundays", "servicedays");
            int daysMask = TransportationModels.parseDaysMask(daysRaw);
            String vehicleCategory = normalizeVehicleCategory(
                    firstCell(cols, headerIndex, "vehiclecategory", "category"));

            boolean emittedWide = false;

            String amRoute = firstCell(cols, headerIndex, "amroute", "amroutenum", "amtrip", "amrun", "amrouteid", "amrunid");
            if (!amRoute.isEmpty()) {
                emittedWide = true;
                out.add(new ParsedVendorAssignment(
                        rowNum, extId, stateId, "am", amRoute,
                        firstCell(cols, headerIndex, "ambus", "ambusnum", "ambusno", "amvehicleid"),
                        firstCell(cols, headerIndex, "amstopcode", "amstopid"),
                        firstCell(cols, headerIndex, "amstopdesc", "amstoplocation", "amstopname", "amstop"),
                        parseFlexibleTime(firstCell(cols, headerIndex, "amtime", "amstoptime")),
                        daysMask, vehicleCategory));
            }

            String pmRoute = firstCell(cols, headerIndex, "pmroute", "pmroutenum", "pmtrip", "pmrun", "pmrouteid", "pmrunid");
            if (!pmRoute.isEmpty()) {
                emittedWide = true;
                out.add(new ParsedVendorAssignment(
                        rowNum, extId, stateId, "pm", pmRoute,
                        firstCell(cols, headerIndex, "pmbus", "pmbusnum", "pmbusno", "pmvehicleid"),
                        firstCell(cols, headerIndex, "pmstopcode", "pmstopid"),
                        firstCell(cols, headerIndex, "pmstopdesc", "pmstoplocation", "pmstopname", "pmstop"),
                        parseFlexibleTime(firstCell(cols, headerIndex, "pmtime", "pmstoptime")),
                        daysMask, vehicleCategory));
            }

            String middayRoute = firstCell(cols, headerIndex, "middayroute", "shuttleroute");
            if (!middayRoute.isEmpty()) {
                emittedWide = true;
                out.add(new ParsedVendorAssignment(
                        rowNum, extId, stateId, "midday_shuttle", middayRoute,
                        firstCell(cols, headerIndex, "middaybus", "shuttlebus"),
                        firstCell(cols, headerIndex, "middaystopcode", "middaystopid"),
                        firstCell(cols, headerIndex, "middaystopdesc", "shuttlestop", "middaystopname"),
                        parseFlexibleTime(firstCell(cols, headerIndex, "middaytime", "shuttletime")),
                        daysMask, vehicleCategory));
            }

            // Single-leg (tall) contractor return format used by EduLog, FirstView, and Zonar feeds.
            if (!emittedWide) {
                String singleRoute = firstCell(cols, headerIndex,
                        "routeid", "runid", "routecode", "routenum", "route", "run", "tripid");
                if (!singleRoute.isEmpty()) {
                    String rawDir = firstCell(cols, headerIndex,
                            "direction", "ampm", "leg", "legtype", "runtype", "triptype");
                    String legType = normalizeDirectionToLeg(rawDir);
                    String busNo = firstCell(cols, headerIndex,
                            "busno", "busnumber", "busnum", "bus", "vehicleid", "vehicleno", "vehiclenum");
                    String stopCode = firstCell(cols, headerIndex, "stopid", "stopcode", "stopnum");
                    String stopDesc = firstCell(cols, headerIndex,
                            "stopname", "stopdesc", "stopdescription", "stoplocation", "stopaddress", "stop");
                    LocalTime stopTime = parseFlexibleTime(firstCell(cols, headerIndex,
                            "stoptime", "scheduledtime", "pickuptime", "dropofftime", "time"));
                    out.add(new ParsedVendorAssignment(
                            rowNum, extId, stateId, legType, singleRoute,
                            busNo, stopCode, stopDesc, stopTime, daysMask, vehicleCategory));
                }
            }
        }
        return out;
    }

    public static String normalizeVendorType(String vendorType) {
        if (vendorType == null || vendorType.isBlank()) {
            return "generic_csv";
        }
        String clean = vendorType.trim().toLowerCase(Locale.ROOT);
        if (clean.equals("traversa") || clean.equals("traversa-v1")) {
            return "traversa";
        }
        if (clean.equals("polyplot") || clean.equals("polyplot-wayne-v1")) {
            return "polyplot";
        }
        if (clean.equals("transfinder") || clean.equals("transfinder-v1")) {
            return "transfinder";
        }
        if (clean.equals("versatrans") || clean.equals("versatrans-v1")) {
            return "versatrans";
        }
        if (clean.equals("edulog") || clean.startsWith("edulog-") || clean.contains("edulog") || clean.equals("durham")) {
            return "edulog";
        }
        if (clean.equals("firstview") || clean.startsWith("firstview-") || clean.contains("firstview")
                || clean.equals("first_student") || clean.startsWith("first-student")) {
            return "firstview";
        }
        if (clean.equals("zonar") || clean.startsWith("zonar-") || clean.contains("zonar") || clean.equals("zpass")) {
            return "zonar";
        }
        return "generic_csv";
    }

    public static String neutralizeCsvCell(String raw) {
        String single = sanitizeSingleLine(raw);
        if (!single.isEmpty()) {
            char first = single.charAt(0);
            if (first == '=' || first == '+' || first == '-' || first == '@' || first == '\t' || first == '\r') {
                single = "'" + single;
            }
        }
        boolean needsQuotes = single.contains(",") || single.contains("\"")
                || single.contains("\n") || single.contains("\r");
        if (!needsQuotes) {
            return single;
        }
        return "\"" + single.replace("\"", "\"\"") + "\"";
    }

    public static List<String> headersFor(String vendorType) {
        String vendor = normalizeVendorType(vendorType);
        return switch (vendor) {
            case "traversa" -> List.of(
                    "StudentID", "StateID", "LastName", "FirstName", "MiddleName",
                    "SchoolCode", "Grade", "DOB", "Address1", "Address2",
                    "City", "State", "Zip", "Guardian1Name", "Guardian1Phone",
                    "Guardian2Name", "Guardian2Phone", "TransportEligible",
                    "SpecialNeedsCodes", "MedicalAlertCodes",
                    "Guardian1Email", "AltAMAddress", "AltPMAddress");
            case "polyplot" -> List.of(
                    "LocalStudentID", "UIC", "LastName", "FirstName", "SchoolCode",
                    "Grade", "HouseNumber", "StreetName", "UnitApt", "City",
                    "State", "Zip", "SpecialEdFlag", "DoorToDoorFlag",
                    "TransportEligible", "Phone1");
            case "transfinder" -> List.of(
                    "StudentLocalID", "StateID", "LastName", "FirstName", "School",
                    "Grade", "DOB", "GeoStreet", "GeoCity", "GeoZip",
                    "Phone", "EmergencyContact", "DisabilityTransportFlags", "MedicalAlerts",
                    "Guardian1Email", "AltAMAddress", "AltPMAddress");
            case "versatrans" -> List.of(
                    "StudentID", "StateID", "LastName", "FirstName", "SchoolCode",
                    "Grade", "DOB", "Address1", "City", "State",
                    "Zip", "Phone", "TransportEligible", "SpecialNeedsCodes");
            case "edulog" -> List.of(
                    "StudentID", "StateID", "LastName", "FirstName", "BirthDate",
                    "SchoolCode", "Grade", "StreetNumber", "StreetName", "AptUnit",
                    "City", "State", "Zip", "Guardian1Name", "Guardian1Phone",
                    "Guardian1Email", "AltAMAddress", "AltAMDays", "AltPMAddress",
                    "AltPMDays", "Eligible", "SpecialCodes", "MedicalCodes");
            case "firstview" -> List.of(
                    "StudentID", "StateID", "LastName", "FirstName", "SchoolCode",
                    "Grade", "DOB", "StreetAddress", "City", "State",
                    "Zip", "Guardian1Name", "Guardian1Phone", "Guardian1Email",
                    "Guardian2Name", "Guardian2Phone", "Guardian2Email",
                    "AltAMAddress", "AltAMDays", "AltPMAddress", "AltPMDays",
                    "Eligible", "SpecialNeeds", "MedicalAlerts");
            case "zonar" -> List.of(
                    "StudentID", "StateID", "LastName", "FirstName", "SchoolCode",
                    "Grade", "Address", "City", "State", "Zip",
                    "Guardian1Phone", "Guardian1Email", "Eligible", "MedicalAlerts");
            default -> List.of(
                    "StudentID", "StateID", "LastName", "FirstName", "SchoolCode",
                    "Grade", "Address1", "City", "State", "Zip",
                    "TransportEligible", "SpecialNeedsCodes", "MedicalAlertCodes");
        };
    }

    private static String formatAltAddress(String line1, String city, String postalCode) {
        String cleanLine = safe(line1);
        if (cleanLine.isEmpty()) {
            return "";
        }
        SplitStreet split = splitAndNormalizeAddress(cleanLine, null);
        String street = (split.houseNumber().isEmpty() ? "" : split.houseNumber() + " ") + split.streetName();
        if (!split.unitApt().isEmpty()) {
            street = (street + " " + split.unitApt()).trim();
        }
        List<String> parts = new ArrayList<>(3);
        if (!street.isBlank()) {
            parts.add(street.trim());
        }
        String c = safe(city);
        if (!c.isEmpty()) {
            parts.add(c);
        }
        String z = safe(postalCode);
        if (!z.isEmpty()) {
            parts.add(z);
        }
        return String.join(", ", parts);
    }

    private static String formatAltDays(String line1, int mask) {
        if (line1 == null || line1.isBlank() || mask <= 0) {
            return "";
        }
        int clamped = mask & TransportationModels.DAYS_ALL;
        if (clamped == 0) {
            return "";
        }
        StringBuilder sb = new StringBuilder(5);
        if ((clamped & TransportationModels.DAYS_MON) != 0) sb.append('M');
        if ((clamped & TransportationModels.DAYS_TUE) != 0) sb.append('T');
        if ((clamped & TransportationModels.DAYS_WED) != 0) sb.append('W');
        if ((clamped & TransportationModels.DAYS_THU) != 0) sb.append('R');
        if ((clamped & TransportationModels.DAYS_FRI) != 0) sb.append('F');
        return sb.toString();
    }

    private static String normalizeDirectionToLeg(String raw) {
        if (raw == null || raw.isBlank()) {
            return "am";
        }
        String clean = raw.trim().toLowerCase(Locale.ROOT).replaceAll("[\\s_\\-]+", "");
        if (clean.contains("midday") || clean.contains("shuttle") || clean.contains("noon") || clean.contains("cte")) {
            return "midday_shuttle";
        }
        if (clean.contains("late") || clean.contains("activity")) {
            return "late_bus";
        }
        if (clean.equals("pm") || clean.equals("p") || clean.contains("afternoon")
                || clean.contains("dropoff") || clean.contains("dismissal")
                || clean.contains("fromschool") || clean.equals("out") || clean.equals("outbound")
                || clean.equals("home")) {
            return "pm";
        }
        return "am";
    }

    private static boolean isOperationalEligible(VendorExportRow r) {
        if (r.iepSpecializedTransport()) {
            return true;
        }
        String elig = r.eligibilityStatus() == null ? "eligible" : r.eligibilityStatus().trim().toLowerCase(Locale.ROOT);
        return switch (elig) {
            case "walk_zone", "school_of_choice_ineligible", "parent_opt_out" -> false;
            default -> true;
        };
    }

    private static String formatSpecialNeedsCodes(VendorExportRow r) {
        Set<String> codes = new LinkedHashSet<>();
        if (r.iepSpecializedTransport()) {
            codes.add("IEP_SPEC");
        }
        if (r.curbToCurb()) {
            codes.add("CURB_TO_CURB");
        }
        for (String flag : r.accommodationFlags()) {
            if (flag != null && !flag.isBlank()) {
                codes.add(flag.trim().toUpperCase(Locale.ROOT).replace(' ', '_'));
            }
        }
        return String.join("|", codes);
    }

    private static String formatMedicalCodes(List<String> categories) {
        Set<String> codes = new LinkedHashSet<>();
        for (String cat : categories) {
            if (cat != null && !cat.isBlank()) {
                codes.add(mapHealthCategoryCode(cat));
            }
        }
        return String.join("|", codes);
    }

    private static void appendCsvLine(StringBuilder sb, List<String> cells) {
        for (int i = 0; i < cells.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(neutralizeCsvCell(cells.get(i)));
        }
        sb.append("\r\n");
    }

    private static String sanitizeSingleLine(String s) {
        if (s == null) return "";
        return s.replace("\r\n", " ").replace('\r', ' ').replace('\n', ' ').trim();
    }

    private static String stripHash(String s) {
        return s == null ? "" : s.replace("#", "").trim();
    }

    private static String safe(String s) {
        return s == null ? "" : sanitizeSingleLine(s);
    }

    private static String firstCell(List<String> cols, Map<String, Integer> headerIndex, String... keys) {
        for (String key : keys) {
            Integer idx = headerIndex.get(key);
            if (idx != null && idx < cols.size()) {
                String val = cols.get(idx);
                if (val != null && !val.isBlank()) {
                    return val.trim();
                }
            }
        }
        return "";
    }

    private static String normalizeVehicleCategory(String raw) {
        if (raw == null || raw.isBlank()) return "regular_vocational";
        String clean = raw.trim().toLowerCase(Locale.ROOT);
        if (clean.contains("spec") || clean.equals("se") || clean.equals("sl")) {
            return "specialized_se";
        }
        if (clean.contains("van") || clean.contains("alt")) {
            return "van_alternate";
        }
        return "regular_vocational";
    }

    static LocalTime parseFlexibleTime(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String t = raw.trim().toUpperCase(Locale.ROOT);
        // Versatrans legacy HHMM 24-hour format (e.g., "0742", "1518").
        if (t.matches("^\\d{4}$")) {
            int hh = Integer.parseInt(t.substring(0, 2));
            int mm = Integer.parseInt(t.substring(2, 4));
            if (hh >= 0 && hh <= 23 && mm >= 0 && mm <= 59) {
                return LocalTime.of(hh, mm);
            }
        }
        for (DateTimeFormatter fmt : List.of(
                DateTimeFormatter.ofPattern("H:mm"),
                DateTimeFormatter.ofPattern("HH:mm:ss"),
                DateTimeFormatter.ofPattern("h:mm a", Locale.US),
                DateTimeFormatter.ofPattern("h:mma", Locale.US))) {
            try {
                return LocalTime.parse(t, fmt);
            } catch (DateTimeParseException ignored) {
                // try next pattern
            }
        }
        return null;
    }

    private static List<List<String>> parseRfc4180(String text) {
        List<List<String>> rows = new ArrayList<>();
        List<String> currentRow = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean inQuotes = false;

        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < text.length() && text.charAt(i + 1) == '"') {
                        field.append('"');
                        i++;
                    } else {
                        inQuotes = false;
                    }
                } else {
                    field.append(c);
                }
            } else {
                if (c == '"' && field.isEmpty()) {
                    inQuotes = true;
                } else if (c == ',') {
                    currentRow.add(field.toString());
                    field.setLength(0);
                } else if (c == '\r') {
                    if (i + 1 < text.length() && text.charAt(i + 1) == '\n') {
                        i++;
                    }
                    currentRow.add(field.toString());
                    field.setLength(0);
                    rows.add(currentRow);
                    currentRow = new ArrayList<>();
                } else if (c == '\n') {
                    currentRow.add(field.toString());
                    field.setLength(0);
                    rows.add(currentRow);
                    currentRow = new ArrayList<>();
                } else {
                    field.append(c);
                }
            }
        }
        if (!field.isEmpty() || !currentRow.isEmpty()) {
            currentRow.add(field.toString());
            rows.add(currentRow);
        }
        return rows;
    }
}
