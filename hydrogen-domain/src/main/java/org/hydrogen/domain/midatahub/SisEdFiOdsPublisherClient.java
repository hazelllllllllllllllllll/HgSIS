package org.hydrogen.domain.midatahub;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.InetAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;
import org.hydrogen.domain.midatahub.MiDataHubSisModels.ConnectionTestResult;
import org.hydrogen.domain.midatahub.MiDataHubSisModels.MiDataHubSisException;
import org.hydrogen.domain.midatahub.MiDataHubSisModels.SnackPackCourseRecord;
import org.hydrogen.domain.midatahub.MiDataHubSisModels.SnackPackProfile;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Outbound HTTP client for Michigan Data Hub (MiDataHub) Ed-Fi ODS/API v7.x publishing and
 * Michigan Snack-Pack transfer mobility intake, plus a deterministic built-in Sandbox simulator.
 *
 * <p>Security invariants:
 * <ul>
 *   <li>Strict SSRF guard: HTTPS required in production ({@code allowLoopbackForTest = false});
 *       rejects cloud metadata ({@code 169.254.0.0/16}), RFC 1918 private networks, CGNAT, multicast,
 *       IPv6 ULA/link-local, IPv4-mapped IPv6, and loopback addresses (unless {@code allowLoopbackForTest = true});</li>
 *   <li>Automatic HTTP redirect following is disabled ({@link HttpClient.Redirect#NEVER}) to prevent
 *       redirect-based SSRF bypasses;</li>
 *   <li>Michigan Snack-Pack lookups strictly return boolean program indicators only (never clinical IEP notes).</li>
 * </ul>
 */
@Component
public class SisEdFiOdsPublisherClient {

    private static final int MAX_URL_LENGTH = 500;
    private static final int MAX_ERROR_BODY_CHARS = 300;
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(20);
    private static final Pattern UIC_PATTERN = Pattern.compile("^[0-9]{10}$");
    private static final Pattern NUMERIC_LABEL = Pattern.compile("^(\\d+|0[xX][0-9a-fA-F]+)$");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private enum IpCategory { PUBLIC, LOOPBACK, BLOCKED }

    private record Cidr(long network, long mask) {
        static Cidr of(String spec) {
            String[] parts = spec.split("/");
            String[] octets = parts[0].split("\\.");
            long ip = 0L;
            for (String octet : octets) {
                ip = (ip << 8) | Integer.parseInt(octet);
            }
            int bits = Integer.parseInt(parts[1]);
            long mask = bits == 0 ? 0L : (0xFFFFFFFFL << (32 - bits)) & 0xFFFFFFFFL;
            return new Cidr(ip & mask, mask);
        }

        boolean contains(long ip) {
            return (ip & mask) == network;
        }
    }

    private static final Cidr LOOPBACK_V4 = Cidr.of("127.0.0.0/8");

    private static final List<Cidr> BLOCKED_V4 = List.of(
            Cidr.of("0.0.0.0/8"),        // "this network"
            Cidr.of("10.0.0.0/8"),       // RFC 1918 private
            Cidr.of("100.64.0.0/10"),    // CGNAT RFC 6598
            Cidr.of("169.254.0.0/16"),   // link-local & cloud metadata
            Cidr.of("172.16.0.0/12"),    // RFC 1918 private
            Cidr.of("192.0.0.0/24"),     // IETF protocol assignments
            Cidr.of("192.0.2.0/24"),     // TEST-NET-1
            Cidr.of("192.88.99.0/24"),   // 6to4 relay anycast
            Cidr.of("192.168.0.0/16"),   // RFC 1918 private
            Cidr.of("198.18.0.0/15"),    // benchmarking
            Cidr.of("198.51.100.0/24"),  // TEST-NET-2
            Cidr.of("203.0.113.0/24"),   // TEST-NET-3
            Cidr.of("224.0.0.0/4"),      // multicast
            Cidr.of("240.0.0.0/4"));     // reserved

    private final HttpClient httpClient;
    private final boolean allowLoopbackForTest;
    private final Clock clock;

    /** Production constructor: enforces HTTPS and blocks loopback, private, and metadata IPs. */
    @Autowired
    public SisEdFiOdsPublisherClient() {
        this(false);
    }

    /** Constructor allowing explicit loopback opt-in for local JDK HttpServer integration tests. */
    public SisEdFiOdsPublisherClient(boolean allowLoopbackForTest) {
        this(defaultHttpClient(), allowLoopbackForTest, Clock.systemUTC());
    }

    public SisEdFiOdsPublisherClient(HttpClient httpClient, boolean allowLoopbackForTest, Clock clock) {
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
        this.allowLoopbackForTest = allowLoopbackForTest;
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    private static HttpClient defaultHttpClient() {
        return HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    public boolean isAllowLoopbackForTest() {
        return allowLoopbackForTest;
    }

    // ---- SSRF & URL Validation -------------------------------------------------------------------------

    /**
     * Validates URL syntax, scheme, and literal IP/hostname rules without requiring external DNS.
     * Suitable for settings-save validation in airgapped or test environments.
     */
    public URI validateUrlForConfig(String rawUrl) {
        URI uri = parseAndCheckSyntax(rawUrl);
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        String host = normalizeHost(uri.getHost());

        boolean hostIsLoopbackName = isLoopbackHostname(host);
        if (isInternalHostname(host)) {
            throw new MiDataHubSisException("Blocked outbound MiDataHub URL: internal/metadata host is not permitted.");
        }

        if ("http".equals(scheme)) {
            if (!allowLoopbackForTest || !hostIsLoopbackName) {
                throw new MiDataHubSisException(
                        "MiDataHub endpoint URLs must use https:// (plain HTTP is rejected outside loopback tests).");
            }
        } else if (!"https".equals(scheme)) {
            throw new MiDataHubSisException("MiDataHub endpoint URL must use https://.");
        }

        if (hostIsLoopbackName && !allowLoopbackForTest) {
            throw new MiDataHubSisException("Blocked outbound MiDataHub URL: loopback host is not permitted.");
        }

        if (looksLikeIpLiteral(host)) {
            InetAddress literal = resolveLiteralIpOrThrow(host);
            assertAddressAllowed(literal, host);
        }

        return uri;
    }

    /**
     * Full outbound SSRF guard: validates syntax/scheme/hostname AND resolves DNS, rejecting any
     * address that maps to private, link-local/metadata, reserved, or (in production) loopback ranges.
     */
    public URI validateOutboundUrl(String rawUrl) {
        URI uri = validateUrlForConfig(rawUrl);
        String host = normalizeHost(uri.getHost());
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);

        InetAddress[] addresses;
        try {
            addresses = InetAddress.getAllByName(host);
        } catch (UnknownHostException ex) {
            throw new MiDataHubSisException("Unable to resolve MiDataHub host: " + host, ex);
        }
        if (addresses == null || addresses.length == 0) {
            throw new MiDataHubSisException("MiDataHub host resolved to no addresses: " + host);
        }

        boolean allLoopback = true;
        for (InetAddress addr : addresses) {
            IpCategory category = classifyAddress(addr);
            if (category == IpCategory.BLOCKED) {
                throw new MiDataHubSisException(
                        "Blocked outbound MiDataHub URL: resolved address is in a private, link-local, or reserved range.");
            }
            if (category == IpCategory.LOOPBACK) {
                if (!allowLoopbackForTest) {
                    throw new MiDataHubSisException(
                            "Blocked outbound MiDataHub URL: loopback target is not permitted in production.");
                }
            } else {
                allLoopback = false;
            }
        }
        if ("http".equals(scheme) && !allLoopback) {
            throw new MiDataHubSisException("Plain HTTP is only permitted for loopback targets in tests.");
        }
        return uri;
    }

    // ---- Ed-Fi ODS/API v7.x Discovery & OAuth2 ---------------------------------------------------------

    /**
     * Tests connectivity to MiDataHub:
     * <ul>
     *   <li>In {@code sandbox} mode, immediately verifies the built-in Michigan Sandbox simulator;</li>
     *   <li>In {@code edfi_v7} mode, performs {@code GET {apiBaseUrl}} root discovery and verifies
     *       an OAuth2 {@code client_credentials} token exchange.</li>
     * </ul>
     */
    public ConnectionTestResult testConnection(
            String apiMode,
            String apiBaseUrl,
            String oauthTokenUrl,
            String clientId,
            String clientSecret) {
        long startNanos = System.nanoTime();
        String mode = normalizeApiMode(apiMode);
        if (MiDataHubSisModels.API_MODE_SANDBOX.equals(mode)) {
            long elapsed = elapsedMs(startNanos);
            return new ConnectionTestResult(
                    true,
                    mode,
                    "7.2.0-sandbox",
                    List.of("Ed-Fi 5.1.0", "MiDataHub-Michigan 7.2"),
                    "MiDataHub Sandbox simulator is ready (deterministic publish & Snack-Pack preview active).",
                    elapsed);
        }

        if (apiBaseUrl == null || apiBaseUrl.isBlank()) {
            throw new MiDataHubSisException("MiDataHub API base URL is required for edfi_v7 mode.");
        }
        if (clientId == null || clientId.isBlank() || clientSecret == null || clientSecret.isBlank()) {
            throw new MiDataHubSisException("MiDataHub OAuth2 client ID and client secret are required.");
        }

        // Enforce SSRF guard before any outbound call.
        String cleanBase = stripTrailingSlashes(apiBaseUrl.trim());
        URI discoveryUri = validateOutboundUrl(cleanBase);
        if (oauthTokenUrl != null && !oauthTokenUrl.isBlank()) {
            validateOutboundUrl(stripTrailingSlashes(oauthTokenUrl.trim()));
        }

        DiscoveryMetadata discovery = fetchRootDiscovery(discoveryUri);
        String effectiveTokenUrl = resolveTokenUrl(cleanBase, oauthTokenUrl, discovery.oauthUrl());
        String token = requestOAuthToken(effectiveTokenUrl, clientId.trim(), clientSecret);
        if (token == null || token.isBlank()) {
            throw new MiDataHubSisException("MiDataHub OAuth2 token endpoint returned an empty access_token.");
        }

        long elapsed = elapsedMs(startNanos);
        String version = discovery.version() != null && !discovery.version().isBlank()
                ? discovery.version()
                : "7.x";
        return new ConnectionTestResult(
                true,
                mode,
                version,
                discovery.dataModels(),
                "Connected to MiDataHub Ed-Fi ODS/API " + version + " and verified OAuth2 token exchange.",
                elapsed);
    }

    /**
     * Exchanges {@code client_id}/{@code client_secret} for an OAuth2 bearer token using Basic Auth
     * ({@code grant_type=client_credentials}). Discovers the token URL from {@code GET {apiBaseUrl}}
     * when {@code oauthTokenUrl} is blank.
     */
    public String obtainAccessToken(
            String apiBaseUrl,
            String oauthTokenUrl,
            String clientId,
            String clientSecret) {
        if (apiBaseUrl == null || apiBaseUrl.isBlank()) {
            throw new MiDataHubSisException("MiDataHub API base URL is required.");
        }
        if (clientId == null || clientId.isBlank() || clientSecret == null || clientSecret.isBlank()) {
            throw new MiDataHubSisException("MiDataHub OAuth2 client ID and client secret are required.");
        }
        String cleanBase = stripTrailingSlashes(apiBaseUrl.trim());
        URI baseUri = validateOutboundUrl(cleanBase);

        String discoveredOauth = null;
        if (oauthTokenUrl == null || oauthTokenUrl.isBlank()) {
            DiscoveryMetadata meta = fetchRootDiscovery(baseUri);
            discoveredOauth = meta.oauthUrl();
        }
        String effectiveTokenUrl = resolveTokenUrl(cleanBase, oauthTokenUrl, discoveredOauth);
        return requestOAuthToken(effectiveTokenUrl, clientId.trim(), clientSecret);
    }

    // ---- Ed-Fi ODS/API v7.x Resource Publishing --------------------------------------------------------

    /**
     * Upserts a single Ed-Fi v7.x resource via {@code POST {dataBase}/ed-fi/{resourceName}}.
     * Accepts HTTP {@code 200}, {@code 201}, or {@code 204}.
     */
    public void postEdFiResource(
            String apiBaseUrl,
            String bearerToken,
            String resourceName,
            ObjectNode payload) {
        Objects.requireNonNull(payload, "payload");
        if (resourceName == null || resourceName.isBlank()) {
            throw new IllegalArgumentException("resourceName is required.");
        }
        String dataBase = resolveDataManagementBase(apiBaseUrl);
        URI targetUri = validateOutboundUrl(dataBase + "/ed-fi/" + resourceName.trim());

        String body = JSON.writeValueAsString(payload);
        HttpRequest req = HttpRequest.newBuilder(targetUri)
                .timeout(REQUEST_TIMEOUT)
                .header("Authorization", "Bearer " + bearerToken)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> resp = send(req, "POST /ed-fi/" + resourceName);
        int status = resp.statusCode();
        if (status < 200 || status >= 300) {
            throw new MiDataHubSisException(
                    "MiDataHub POST /ed-fi/" + resourceName + " failed with HTTP " + status
                            + ": " + summarizeBody(resp.body()));
        }
    }

    // ---- Michigan Snack-Pack Transfer Intake -----------------------------------------------------------

    /**
     * Retrieves a Michigan transfer mobility summary ("Snack-Pack") for a 10-digit Michigan UIC
     * from either the live Ed-Fi ODS/API v7.x endpoint or the built-in Sandbox simulator.
     *
     * <p>Strictly returns boolean program indicators only ({@code hasIepIndicator},
     * {@code hasElIndicator}, {@code hasStabilityIndicator}) — never raw clinical IEP notes.
     */
    public SnackPackProfile lookupSnackPack(
            String apiMode,
            String apiBaseUrl,
            String oauthTokenUrl,
            String clientId,
            String clientSecret,
            String uic) {
        String cleanUic = validateMichiganUic(uic);
        String mode = normalizeApiMode(apiMode);
        if (MiDataHubSisModels.API_MODE_SANDBOX.equals(mode)) {
            return buildSandboxSnackPack(cleanUic);
        }

        String token = obtainAccessToken(apiBaseUrl, oauthTokenUrl, clientId, clientSecret);
        String dataBase = resolveDataManagementBase(apiBaseUrl);
        String encodedUic = URLEncoder.encode(cleanUic, StandardCharsets.UTF_8);

        JsonNode studentsArr = getJsonRequired(
                dataBase + "/ed-fi/students?studentUniqueId=" + encodedUic, token, "students");
        if (!studentsArr.isArray() || studentsArr.isEmpty()) {
            throw new MiDataHubSisException("No MiDataHub Snack-Pack student record found for UIC " + cleanUic + ".");
        }
        JsonNode student = studentsArr.get(0);
        String firstName = textOrNull(student, "firstName");
        String lastName = textOrNull(student, "lastSurname");
        LocalDate birthDate = parseLocalDate(textOrNull(student, "birthDate"));

        // School association (grade level + sending LEA/building).
        String gradeLevel = null;
        String sourceLeaCode = null;
        String sourceDistrictName = null;
        String sourceSchoolName = null;

        JsonNode schoolAssocs = getJsonOptional(
                dataBase + "/ed-fi/studentSchoolAssociations?studentUniqueId=" + encodedUic, token);
        if (schoolAssocs != null && schoolAssocs.isArray() && !schoolAssocs.isEmpty()) {
            JsonNode assoc = schoolAssocs.get(0);
            gradeLevel = normalizeGradeDescriptor(textOrNull(assoc, "entryGradeLevelDescriptor"));
            JsonNode schoolRef = assoc.path("schoolReference");
            String schoolId = textOrNumberString(schoolRef.path("schoolId"));
            sourceSchoolName = firstNonBlank(
                    textOrNull(assoc, "schoolName"),
                    textOrNull(schoolRef, "nameOfInstitution"));
            sourceDistrictName = firstNonBlank(
                    textOrNull(assoc, "districtName"),
                    textOrNull(schoolRef, "districtName"));
            sourceLeaCode = firstNonBlank(
                    textOrNull(assoc, "localEducationAgencyId"),
                    textOrNumberString(assoc.path("localEducationAgencyReference").path("localEducationAgencyId")),
                    textOrNumberString(schoolRef.path("localEducationAgencyId")));

            if ((sourceSchoolName == null || sourceLeaCode == null) && schoolId != null && !schoolId.isBlank()) {
                JsonNode schoolsArr = getJsonOptional(
                        dataBase + "/ed-fi/schools?schoolId=" + URLEncoder.encode(schoolId, StandardCharsets.UTF_8),
                        token);
                if (schoolsArr != null && schoolsArr.isArray() && !schoolsArr.isEmpty()) {
                    JsonNode sch = schoolsArr.get(0);
                    if (sourceSchoolName == null) {
                        sourceSchoolName = textOrNull(sch, "nameOfInstitution");
                    }
                    if (sourceLeaCode == null) {
                        sourceLeaCode = textOrNumberString(
                                sch.path("localEducationAgencyReference").path("localEducationAgencyId"));
                    }
                    if (sourceDistrictName == null) {
                        sourceDistrictName = textOrNull(sch, "localEducationAgencyName");
                    }
                }
            }
        }

        // Attendance summary -> exact BigDecimal percentage.
        BigDecimal attendanceRatePct = null;
        JsonNode attendanceArr = getJsonOptional(
                dataBase + "/ed-fi/studentSchoolAttendanceEvents?studentUniqueId=" + encodedUic, token);
        if (attendanceArr != null && attendanceArr.isArray() && !attendanceArr.isEmpty()) {
            int total = 0;
            int present = 0;
            for (JsonNode ev : attendanceArr) {
                if (!ev.isObject()) {
                    continue;
                }
                total++;
                String descriptor = descriptorLabel(textOrNull(ev, "attendanceEventCategoryDescriptor"));
                String lower = descriptor == null ? "" : descriptor.toLowerCase(Locale.ROOT);
                if (lower.contains("in attendance") || lower.contains("present") || lower.contains("tardy")) {
                    present++;
                }
            }
            if (total > 0) {
                attendanceRatePct = BigDecimal.valueOf(present)
                        .multiply(BigDecimal.valueOf(100))
                        .divide(BigDecimal.valueOf(total), 2, RoundingMode.HALF_UP);
            }
        }

        // Course transcript summaries.
        List<SnackPackCourseRecord> courses = new ArrayList<>();
        JsonNode transcriptsArr = getJsonOptional(
                dataBase + "/ed-fi/studentCourseTranscripts?studentUniqueId=" + encodedUic, token);
        if (transcriptsArr != null && transcriptsArr.isArray()) {
            for (JsonNode tr : transcriptsArr) {
                if (!tr.isObject()) {
                    continue;
                }
                String courseCode = firstNonBlank(
                        textOrNull(tr.path("courseReference"), "courseCode"),
                        textOrNull(tr, "courseCode"));
                String courseTitle = firstNonBlank(
                        textOrNull(tr, "courseTitle"),
                        courseCode);
                String termName = firstNonBlank(
                        descriptorLabel(textOrNull(tr.path("studentAcademicRecordReference"), "termDescriptor")),
                        textOrNull(tr, "termName"));
                String letterGrade = firstNonBlank(
                        textOrNull(tr, "finalLetterGradeEarned"),
                        textOrNull(tr, "letterGrade"));
                BigDecimal creditsEarned = parseDecimal(tr.path("earnedCredits"));
                if (courseCode != null || courseTitle != null) {
                    courses.add(new SnackPackCourseRecord(
                            courseCode != null ? courseCode : "",
                            courseTitle != null ? courseTitle : "",
                            termName != null ? termName : "",
                            letterGrade != null ? letterGrade : "",
                            creditsEarned != null ? creditsEarned : BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP)));
                }
            }
        }

        // FERPA Tier-3 boundary: boolean program indicators ONLY (never clinical notes or evaluations).
        boolean hasIep = hasAnyArrayElement(getJsonOptional(
                dataBase + "/ed-fi/studentSpecialEducationProgramAssociations?studentUniqueId=" + encodedUic, token));
        boolean hasEl = hasAnyArrayElement(getJsonOptional(
                dataBase + "/ed-fi/studentLanguageInstructionProgramAssociations?studentUniqueId=" + encodedUic, token));
        boolean hasStability = hasAnyArrayElement(getJsonOptional(
                dataBase + "/ed-fi/studentHomelessProgramAssociations?studentUniqueId=" + encodedUic, token));

        return new SnackPackProfile(
                cleanUic,
                firstName != null ? firstName : "",
                lastName != null ? lastName : "",
                birthDate,
                gradeLevel,
                sourceLeaCode,
                sourceDistrictName,
                sourceSchoolName,
                attendanceRatePct,
                hasIep,
                hasEl,
                hasStability,
                courses,
                mode,
                clock.instant());
    }

    /** Builds a deterministic Michigan Snack-Pack preview profile in Sandbox mode. */
    SnackPackProfile buildSandboxSnackPack(String uic) {
        long seed = Math.abs(Long.parseLong(uic));
        int districtIdx = (int) (seed % 5);
        String[][] michiganDistricts = {
                {"81010", "Ann Arbor Public Schools", "Pioneer High School"},
                {"33020", "Lansing Public School District", "Eastern High School"},
                {"41010", "Grand Rapids Public Schools", "Ottawa Hills High School"},
                {"28010", "Traverse City Area Public Schools", "Traverse City Central High School"},
                {"39010", "Kalamazoo Public Schools", "Kalamazoo Central High School"}
        };
        String[] firstNames = {"Jordan", "Maya", "Devon", "Elena", "Caleb", "Nadia", "Liam", "Tessa"};
        String[] lastNames = {"Miller", "Patel", "Kowalski", "Nguyen", "Brooks", "Ramirez", "Okafor", "Bennett"};
        String[] grades = {"09", "10", "11", "12"};

        String[] dist = michiganDistricts[districtIdx];
        String firstName = firstNames[(int) ((seed / 7) % firstNames.length)];
        String lastName = lastNames[(int) ((seed / 13) % lastNames.length)];
        String gradeLevel = grades[(int) ((seed / 17) % grades.length)];
        int birthYear = 2012 - Integer.parseInt(gradeLevel) + 8;
        int birthMonth = (int) ((seed % 12) + 1);
        int birthDay = (int) (((seed / 3) % 27) + 1);
        LocalDate birthDate = LocalDate.of(birthYear, birthMonth, birthDay);

        // Exact BigDecimal attendance rate between 88.50 and 98.50.
        int tenths = (int) (885 + (seed % 101));
        BigDecimal attendanceRate = BigDecimal.valueOf(tenths).divide(BigDecimal.TEN, 2, RoundingMode.HALF_UP);

        boolean hasIep = (seed % 4) == 0;
        boolean hasEl = (seed % 5) == 0;
        boolean hasStability = (seed % 7) == 0;

        List<SnackPackCourseRecord> courses = List.of(
                new SnackPackCourseRecord("ENG201", "English Language Arts 10", "Semester 1", "A-", new BigDecimal("0.50")),
                new SnackPackCourseRecord("MTH202", "Geometry", "Semester 1", "B+", new BigDecimal("0.50")),
                new SnackPackCourseRecord("SCI201", "Biology", "Semester 1", "A", new BigDecimal("0.50")),
                new SnackPackCourseRecord("HIS201", "U.S. History & Geography", "Semester 1", "B", new BigDecimal("0.50")));

        return new SnackPackProfile(
                uic,
                firstName,
                lastName,
                birthDate,
                gradeLevel,
                dist[0],
                dist[1],
                dist[2],
                attendanceRate,
                hasIep,
                hasEl,
                hasStability,
                courses,
                MiDataHubSisModels.API_MODE_SANDBOX,
                clock.instant());
    }

    // ---- Internal HTTP Helpers -------------------------------------------------------------------------

    private record DiscoveryMetadata(String version, List<String> dataModels, String oauthUrl) {}

    private DiscoveryMetadata fetchRootDiscovery(URI discoveryUri) {
        HttpRequest req = HttpRequest.newBuilder(discoveryUri)
                .timeout(REQUEST_TIMEOUT)
                .header("Accept", "application/json")
                .GET()
                .build();
        HttpResponse<String> resp = send(req, "GET discovery root");
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new MiDataHubSisException(
                    "MiDataHub discovery endpoint returned HTTP " + resp.statusCode()
                            + ": " + summarizeBody(resp.body()));
        }
        JsonNode root = parseJson(resp.body(), "discovery root");
        String version = textOrNull(root, "version");
        List<String> models = new ArrayList<>();
        JsonNode dmNode = root.path("dataModels");
        if (dmNode.isArray()) {
            for (JsonNode dm : dmNode) {
                if (dm.isObject()) {
                    String name = textOrNull(dm, "name");
                    String ver = textOrNull(dm, "version");
                    if (name != null) {
                        models.add(ver != null ? name + " " + ver : name);
                    }
                } else if (dm.isString()) {
                    models.add(dm.asString());
                }
            }
        }
        String oauthUrl = textOrNull(root.path("urls"), "oauth");
        return new DiscoveryMetadata(version, models, oauthUrl);
    }

    private String requestOAuthToken(String tokenUrl, String clientId, String clientSecret) {
        URI tokenUri = validateOutboundUrl(tokenUrl);
        String basicCreds = Base64.getEncoder()
                .encodeToString((clientId + ":" + clientSecret).getBytes(StandardCharsets.UTF_8));
        HttpRequest req = HttpRequest.newBuilder(tokenUri)
                .timeout(REQUEST_TIMEOUT)
                .header("Authorization", "Basic " + basicCreds)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("grant_type=client_credentials", StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> resp = send(req, "POST OAuth2 token");
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new MiDataHubSisException(
                    "MiDataHub OAuth2 token exchange failed with HTTP " + resp.statusCode()
                            + ": " + summarizeBody(resp.body()));
        }
        JsonNode root = parseJson(resp.body(), "OAuth2 token response");
        String token = textOrNull(root, "access_token");
        if (token == null || token.isBlank()) {
            throw new MiDataHubSisException("MiDataHub OAuth2 token response did not include access_token.");
        }
        return token;
    }

    private JsonNode getJsonRequired(String url, String bearerToken, String label) {
        URI uri = validateOutboundUrl(url);
        HttpRequest req = HttpRequest.newBuilder(uri)
                .timeout(REQUEST_TIMEOUT)
                .header("Authorization", "Bearer " + bearerToken)
                .header("Accept", "application/json")
                .GET()
                .build();
        HttpResponse<String> resp = send(req, "GET " + label);
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new MiDataHubSisException(
                    "MiDataHub GET " + label + " failed with HTTP " + resp.statusCode()
                            + ": " + summarizeBody(resp.body()));
        }
        return parseJson(resp.body(), label);
    }

    private JsonNode getJsonOptional(String url, String bearerToken) {
        URI uri = validateOutboundUrl(url);
        HttpRequest req = HttpRequest.newBuilder(uri)
                .timeout(REQUEST_TIMEOUT)
                .header("Authorization", "Bearer " + bearerToken)
                .header("Accept", "application/json")
                .GET()
                .build();
        HttpResponse<String> resp = send(req, "GET optional resource");
        if (resp.statusCode() == 404 || resp.statusCode() == 204) {
            return null;
        }
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            return null;
        }
        if (resp.body() == null || resp.body().isBlank()) {
            return null;
        }
        try {
            return JSON.readTree(resp.body());
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private HttpResponse<String> send(HttpRequest req, String operation) {
        try {
            return httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new MiDataHubSisException("Interrupted during MiDataHub " + operation + ".", ex);
        } catch (IOException ex) {
            throw new MiDataHubSisException("Network error during MiDataHub " + operation + ": " + ex.getMessage(), ex);
        }
    }

    // ---- IP Classification & Parsing Helpers -----------------------------------------------------------

    private static URI parseAndCheckSyntax(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new MiDataHubSisException("MiDataHub URL must not be blank.");
        }
        String trimmed = rawUrl.trim();
        if (trimmed.length() > MAX_URL_LENGTH) {
            throw new MiDataHubSisException("MiDataHub URL must be at most " + MAX_URL_LENGTH + " characters.");
        }
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException ex) {
            throw new MiDataHubSisException("Invalid MiDataHub URL syntax.", ex);
        }
        if (uri.getScheme() == null || uri.getHost() == null || uri.getHost().isBlank()) {
            throw new MiDataHubSisException("MiDataHub URL must include scheme and host.");
        }
        if (uri.getRawUserInfo() != null) {
            throw new MiDataHubSisException("MiDataHub URL must not contain embedded credentials.");
        }
        if (uri.getRawFragment() != null) {
            throw new MiDataHubSisException("MiDataHub URL must not contain a fragment.");
        }
        return uri;
    }

    private void assertAddressAllowed(InetAddress address, String host) {
        IpCategory category = classifyAddress(address);
        if (category == IpCategory.BLOCKED) {
            throw new MiDataHubSisException(
                    "Blocked outbound MiDataHub URL (" + host + "): private, link-local, or reserved IP is forbidden.");
        }
        if (category == IpCategory.LOOPBACK && !allowLoopbackForTest) {
            throw new MiDataHubSisException(
                    "Blocked outbound MiDataHub URL (" + host + "): loopback IP is forbidden in production.");
        }
    }

    private static IpCategory classifyAddress(InetAddress address) {
        byte[] b = address.getAddress();
        if (b.length == 4) {
            return classifyV4(b, 0);
        }
        if (b.length == 16) {
            return classifyV6(b);
        }
        return IpCategory.BLOCKED;
    }

    private static IpCategory classifyV4(byte[] b, int offset) {
        long ip = ((b[offset] & 0xFFL) << 24)
                | ((b[offset + 1] & 0xFFL) << 16)
                | ((b[offset + 2] & 0xFFL) << 8)
                | (b[offset + 3] & 0xFFL);
        if (LOOPBACK_V4.contains(ip)) {
            return IpCategory.LOOPBACK;
        }
        for (Cidr blocked : BLOCKED_V4) {
            if (blocked.contains(ip)) {
                return IpCategory.BLOCKED;
            }
        }
        return IpCategory.PUBLIC;
    }

    private static IpCategory classifyV6(byte[] b) {
        // ::ffff:a.b.c.d (IPv4-mapped IPv6)
        if (allZero(b, 0, 10) && (b[10] & 0xFF) == 0xFF && (b[11] & 0xFF) == 0xFF) {
            return classifyV4(b, 12);
        }
        // :: and ::1
        if (allZero(b, 0, 15)) {
            return b[15] == 1 ? IpCategory.LOOPBACK : IpCategory.BLOCKED;
        }
        // ::/96 deprecated IPv4-compatible
        if (allZero(b, 0, 12)) {
            return IpCategory.BLOCKED;
        }
        // 64:ff9b::/96 NAT64
        if (b[0] == 0x00 && b[1] == 0x64 && (b[2] & 0xFF) == 0xFF && (b[3] & 0xFF) == 0x9B && allZero(b, 4, 12)) {
            return classifyV4(b, 12);
        }
        // Outside global unicast 2000::/3 (blocks fc00::/7 ULA, fe80::/10 link-local, ff00::/8 multicast, etc.)
        if ((b[0] & 0xE0) != 0x20) {
            return IpCategory.BLOCKED;
        }
        return IpCategory.PUBLIC;
    }

    private static boolean allZero(byte[] b, int from, int to) {
        for (int i = from; i < to; i++) {
            if (b[i] != 0) {
                return false;
            }
        }
        return true;
    }

    private static String normalizeHost(String rawHost) {
        String h = rawHost.trim().toLowerCase(Locale.ROOT);
        if (h.startsWith("[") && h.endsWith("]")) {
            h = h.substring(1, h.length() - 1);
        }
        while (h.endsWith(".")) {
            h = h.substring(0, h.length() - 1);
        }
        return h;
    }

    private static boolean isLoopbackHostname(String host) {
        return "localhost".equals(host)
                || host.endsWith(".localhost")
                || "127.0.0.1".equals(host)
                || "::1".equals(host);
    }

    private static boolean isInternalHostname(String host) {
        return "metadata.google.internal".equals(host)
                || "metadata".equals(host)
                || host.endsWith(".internal")
                || host.endsWith(".local");
    }

    private static boolean looksLikeIpLiteral(String host) {
        if (host.contains(":")) {
            return true;
        }
        String[] labels = host.split("\\.");
        if (labels.length == 0) {
            return false;
        }
        for (String label : labels) {
            if (!NUMERIC_LABEL.matcher(label).matches()) {
                return false;
            }
        }
        return true;
    }

    private static InetAddress resolveLiteralIpOrThrow(String host) {
        try {
            return InetAddress.getByName(host);
        } catch (UnknownHostException ex) {
            throw new MiDataHubSisException("Invalid IP literal in MiDataHub URL: " + host, ex);
        }
    }

    public static String validateMichiganUic(String rawUic) {
        if (rawUic == null || rawUic.isBlank()) {
            throw new IllegalArgumentException("Michigan UIC is required (10 numeric digits).");
        }
        String trimmed = rawUic.trim();
        if (!UIC_PATTERN.matcher(trimmed).matches()) {
            throw new IllegalArgumentException("Michigan UIC must be exactly 10 numeric digits.");
        }
        return trimmed;
    }

    private static String normalizeApiMode(String apiMode) {
        if (apiMode == null || apiMode.isBlank()) {
            return MiDataHubSisModels.API_MODE_EDFI_V7;
        }
        String norm = apiMode.trim().toLowerCase(Locale.ROOT);
        if (!MiDataHubSisModels.VALID_API_MODES.contains(norm)) {
            throw new IllegalArgumentException("Unsupported MiDataHub apiMode: " + apiMode);
        }
        return norm;
    }

    private static String resolveTokenUrl(String cleanBase, String configuredTokenUrl, String discoveredOauthUrl) {
        if (configuredTokenUrl != null && !configuredTokenUrl.isBlank()) {
            return stripTrailingSlashes(configuredTokenUrl.trim());
        }
        if (discoveredOauthUrl != null && !discoveredOauthUrl.isBlank()) {
            return stripTrailingSlashes(discoveredOauthUrl.trim());
        }
        return cleanBase + "/oauth/token";
    }

    private static String resolveDataManagementBase(String apiBaseUrl) {
        String clean = stripTrailingSlashes(apiBaseUrl.trim());
        if (clean.endsWith("/data/v3")) {
            return clean;
        }
        return clean + "/data/v3";
    }

    private static JsonNode parseJson(String body, String context) {
        if (body == null || body.isBlank()) {
            throw new MiDataHubSisException("MiDataHub " + context + " returned an empty JSON body.");
        }
        try {
            return JSON.readTree(body);
        } catch (RuntimeException ex) {
            throw new MiDataHubSisException("MiDataHub " + context + " returned malformed JSON.", ex);
        }
    }

    private static boolean hasAnyArrayElement(JsonNode node) {
        return node != null && node.isArray() && !node.isEmpty();
    }

    private static String textOrNull(JsonNode node, String field) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        JsonNode child = node.path(field);
        return textOrNumberString(child);
    }

    private static String textOrNumberString(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (node.isString()) {
            String s = node.asString().trim();
            return s.isEmpty() ? null : s;
        }
        if (node.isNumber()) {
            return node.decimalValue().stripTrailingZeros().toPlainString();
        }
        return null;
    }

    private static BigDecimal parseDecimal(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        try {
            if (node.isNumber()) {
                return node.decimalValue().setScale(2, RoundingMode.HALF_UP);
            }
            if (node.isString()) {
                String s = node.asString().trim();
                if (s.isEmpty()) {
                    return null;
                }
                return new BigDecimal(s).setScale(2, RoundingMode.HALF_UP);
            }
            return null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static LocalDate parseLocalDate(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(raw.length() >= 10 ? raw.substring(0, 10) : raw);
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }

    private static String descriptorLabel(String descriptor) {
        if (descriptor == null || descriptor.isBlank()) {
            return null;
        }
        int hash = descriptor.lastIndexOf('#');
        String label = hash >= 0 && hash + 1 < descriptor.length()
                ? descriptor.substring(hash + 1)
                : descriptor;
        return label.trim();
    }

    private static String normalizeGradeDescriptor(String descriptor) {
        String label = descriptorLabel(descriptor);
        if (label == null || label.isBlank()) {
            return null;
        }
        String lower = label.toLowerCase(Locale.ROOT);
        return switch (lower) {
            case "kindergarten", "k" -> "KG";
            case "first grade", "1", "01" -> "01";
            case "second grade", "2", "02" -> "02";
            case "third grade", "3", "03" -> "03";
            case "fourth grade", "4", "04" -> "04";
            case "fifth grade", "5", "05" -> "05";
            case "sixth grade", "6", "06" -> "06";
            case "seventh grade", "7", "07" -> "07";
            case "eighth grade", "8", "08" -> "08";
            case "ninth grade", "9", "09" -> "09";
            case "tenth grade", "10" -> "10";
            case "eleventh grade", "11" -> "11";
            case "twelfth grade", "12" -> "12";
            default -> label;
        };
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return null;
    }

    private static String summarizeBody(String body) {
        if (body == null || body.isBlank()) {
            return "(empty body)";
        }
        String collapsed = body.replaceAll("\\s+", " ").trim();
        return collapsed.length() > MAX_ERROR_BODY_CHARS
                ? collapsed.substring(0, MAX_ERROR_BODY_CHARS) + "..."
                : collapsed;
    }

    private static String stripTrailingSlashes(String value) {
        int end = value.length();
        while (end > 0 && value.charAt(end - 1) == '/') {
            end--;
        }
        return value.substring(0, end);
    }

    private static long elapsedMs(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }
}
