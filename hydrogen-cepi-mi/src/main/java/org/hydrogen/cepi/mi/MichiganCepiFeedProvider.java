package org.hydrogen.cepi.mi;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import org.hydrogen.cepi.mi.cteis.CteisSubmission;
import org.hydrogen.cepi.mi.earlyroster.EarlyRosterSubmission;
import org.hydrogen.cepi.mi.eem.EemEntity;
import org.hydrogen.cepi.mi.eem.EemValidator;
import org.hydrogen.cepi.mi.gad.GadSubmission;
import org.hydrogen.cepi.mi.msds.MsdsSubmission;
import org.hydrogen.cepi.mi.rep.RepSubmission;
import org.hydrogen.cepi.mi.tsdl.TsdlSubmission;
import org.hydrogen.cepi.mi.validation.CepiSubmissionValidator;
import org.hydrogen.cepi.mi.validation.CepiValidationException;
import org.hydrogen.cepi.mi.validation.CepiValidationReport;
import org.hydrogen.spi.FeedExportProvider;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@link FeedExportProvider} SPI implementation for Michigan CEPI XML collections
 * ({@code msds}, {@code tsdl}, {@code rep}, {@code cteis}, {@code early_roster}, {@code gad},
 * and {@code request_for_uic}).
 *
 * <p>Fails closed on any validation, EEM, JSON parsing, XSD, or XXE/XML verification error.
 */
public final class MichiganCepiFeedProvider implements FeedExportProvider {

    public static final String FEED_ID = "mi-cepi-xml";
    public static final String MEDIA_TYPE = "application/xml";

    public static final String PARAM_COLLECTION = "collection";
    public static final String PARAM_PAYLOAD = "payload";
    public static final String PARAM_EEM_ENTITIES = "eemEntities";
    public static final String PARAM_FILE_NAME = "fileName";

    private static final Pattern SAFE_FILENAME = Pattern.compile("[A-Za-z0-9._-]{1,128}");
    private static final JsonMapper JSON_MAPPER = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    private final CepiSubmissionValidator validator = new CepiSubmissionValidator();

    @Override
    public String feedId() {
        return FEED_ID;
    }

    @Override
    public ExportedFeed export(Map<String, String> parameters) {
        Objects.requireNonNull(parameters, "parameters");

        CepiCollectionFamily family = CepiCollectionFamily.fromWireName(parameters.get(PARAM_COLLECTION));
        String payload = parameters.get(PARAM_PAYLOAD);
        if (payload == null || payload.isBlank()) {
            throw new IllegalArgumentException("Parameter '" + PARAM_PAYLOAD + "' is required.");
        }

        EemValidator eemValidator = parseOptionalEem(parameters.get(PARAM_EEM_ENTITIES));
        String overrideFileName = sanitizeOptionalFileName(parameters.get(PARAM_FILE_NAME));

        return switch (family) {
            case MSDS -> {
                MsdsSubmission submission = readJson(payload, MsdsSubmission.class, "MSDS payload");
                byte[] xmlBytes = validator.validateAndGenerateMsds(submission, eemValidator);
                String name = overrideFileName != null
                        ? overrideFileName
                        : defaultFileName("msds", submission.submittingEntityCode(), submission.schoolYear());
                yield new ExportedFeed(name, MEDIA_TYPE, xmlBytes);
            }
            case TSDL -> {
                TsdlSubmission submission = readJson(payload, TsdlSubmission.class, "TSDL payload");
                byte[] xmlBytes = validator.validateAndGenerateTsdl(submission, eemValidator);
                String name = overrideFileName != null
                        ? overrideFileName
                        : defaultFileName("tsdl", submission.submittingEntityCode(), submission.schoolYear());
                yield new ExportedFeed(name, MEDIA_TYPE, xmlBytes);
            }
            case REP -> {
                RepSubmission submission = readJson(payload, RepSubmission.class, "REP payload");
                byte[] xmlBytes = validator.validateAndGenerateRep(submission, eemValidator);
                String name = overrideFileName != null
                        ? overrideFileName
                        : defaultFileName("rep", submission.submittingEntityCode(), submission.schoolYear());
                yield new ExportedFeed(name, MEDIA_TYPE, xmlBytes);
            }
            case CTEIS -> {
                CteisSubmission submission = readJson(payload, CteisSubmission.class, "CTEIS payload");
                byte[] xmlBytes = validator.validateAndGenerateCteis(submission, eemValidator);
                String name = overrideFileName != null
                        ? overrideFileName
                        : defaultFileName("cteis", submission.submittingEntityCode(), submission.schoolYear());
                yield new ExportedFeed(name, MEDIA_TYPE, xmlBytes);
            }
            case EARLY_ROSTER -> {
                EarlyRosterSubmission submission = readJson(
                        payload, EarlyRosterSubmission.class, "Early Roster payload");
                byte[] xmlBytes = validator.validateAndGenerateEarlyRoster(submission, eemValidator);
                String name = overrideFileName != null
                        ? overrideFileName
                        : defaultFileName("early_roster", submission.districtCode(), submission.schoolYear());
                yield new ExportedFeed(name, MEDIA_TYPE, xmlBytes);
            }
            case GAD -> {
                GadSubmission submission = readJson(payload, GadSubmission.class, "GAD payload");
                byte[] xmlBytes = validator.validateAndGenerateGad(submission, eemValidator);
                String name = overrideFileName != null
                        ? overrideFileName
                        : defaultFileName("gad", submission.districtCode(), submission.schoolYear());
                yield new ExportedFeed(name, MEDIA_TYPE, xmlBytes);
            }
            case REQUEST_FOR_UIC -> {
                byte[] xmlBytes = payload.getBytes(StandardCharsets.UTF_8);
                CepiValidationReport xmlReport = validator.verifyXml(xmlBytes, CepiCollectionFamily.REQUEST_FOR_UIC);
                if (!xmlReport.valid()) {
                    throw new CepiValidationException(xmlReport);
                }
                String name = overrideFileName != null
                        ? overrideFileName
                        : "mi-cepi-request_for_uic-2026-2027.xml";
                yield new ExportedFeed(name, MEDIA_TYPE, xmlBytes);
            }
        };
    }

    private static EemValidator parseOptionalEem(String eemJson) {
        if (eemJson == null || eemJson.isBlank()) {
            return null;
        }
        try {
            List<EemEntity> entities = JSON_MAPPER.readValue(eemJson, new TypeReference<>() {});
            return new EemValidator(entities);
        } catch (JacksonException e) {
            throw new IllegalArgumentException("Invalid JSON in '" + PARAM_EEM_ENTITIES + "'.");
        }
    }

    private static <T> T readJson(String json, Class<T> type, String label) {
        try {
            T parsed = JSON_MAPPER.readValue(json, type);
            if (parsed == null) {
                throw new IllegalArgumentException(label + " deserialized to null.");
            }
            return parsed;
        } catch (JacksonException e) {
            throw new IllegalArgumentException("Invalid JSON in " + label + ".");
        }
    }

    private static String sanitizeOptionalFileName(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.strip();
        if (!SAFE_FILENAME.matcher(trimmed).matches() || trimmed.contains("..")) {
            throw new IllegalArgumentException(
                    "Unsafe fileName parameter. Only [A-Za-z0-9._-] without '..' is allowed.");
        }
        return trimmed;
    }

    private static String defaultFileName(String collection, String entityCode, String schoolYear) {
        String safeEntity = entityCode == null ? "unknown" : entityCode.replaceAll("[^A-Za-z0-9_-]", "");
        String safeYear = schoolYear == null ? "unknown" : schoolYear.replaceAll("[^A-Za-z0-9_-]", "");
        return "mi-cepi-" + collection + "-" + safeEntity + "-" + safeYear + ".xml";
    }
}
