package org.hydrogen;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A cookie-keeping HTTP client for the full-application boot tests: one instance is one browser on one district
 * host (named with {@code X-Forwarded-Host}, as the Playwright suite does). Redirects are never followed, so a test
 * sees every {@code 302}.
 */
final class BootTestBrowser {

    private final int port;
    private final String host;
    private final HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
    private final Map<String, String> cookies = new LinkedHashMap<>();

    BootTestBrowser(int port, String host) {
        this.port = port;
        this.host = host;
    }

    /** Signs in through the conformance quick sign-in (the same POST the one-click buttons on /sign-in send). */
    void quickSignIn(String email) throws Exception {
        HttpResponse<String> page = get("/sign-in");
        assertThat(page.statusCode()).as("GET /sign-in on %s", host).isEqualTo(200);
        HttpResponse<String> posted = post("/_conformance/dev-sign-in", Map.of("_csrf", csrf(page.body()), "email", email));
        assertThat(posted.statusCode()).as("quick sign-in of %s", email).isEqualTo(302);
        assertThat(posted.headers().firstValue("Location").orElse(""))
                .as("quick sign-in of %s must not bounce back to /sign-in", email)
                .doesNotContain("/sign-in");
    }

    HttpResponse<String> get(String path) throws Exception {
        return send(builder(path).header("Accept", "text/html").GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    HttpResponse<byte[]> getBytes(String path) throws Exception {
        return send(builder(path).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    HttpResponse<String> getWithCookieHeader(String path, String cookieHeader) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", host)
                .header("Cookie", cookieHeader)
                .GET()
                .build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    HttpResponse<String> post(String path, Map<String, String> form) throws Exception {
        StringBuilder body = new StringBuilder();
        for (var entry : form.entrySet()) {
            if (!body.isEmpty()) {
                body.append('&');
            }
            body.append(URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8))
                    .append('=')
                    .append(URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8));
        }
        HttpRequest request = builder(path)
                .header("Accept", "text/html")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                .build();
        return send(request, HttpResponse.BodyHandlers.ofString());
    }

    /** A POST that carries the CSRF token of the page it is given (a page this browser just fetched). */
    HttpResponse<String> postWithTokenFrom(String pagePath, String path, Map<String, String> form) throws Exception {
        HttpResponse<String> page = get(pagePath);
        assertThat(page.statusCode()).as("GET %s", pagePath).isEqualTo(200);
        Map<String, String> withToken = new LinkedHashMap<>(form);
        withToken.put("_csrf", csrf(page.body()));
        return post(path, withToken);
    }

    /** The cookies this browser holds, as a {@code Cookie} header value. */
    String cookieHeader() {
        StringBuilder header = new StringBuilder();
        for (var entry : cookies.entrySet()) {
            if (!header.isEmpty()) {
                header.append("; ");
            }
            header.append(entry.getKey()).append('=').append(entry.getValue());
        }
        return header.toString();
    }

    static String csrf(String html) {
        Matcher m = Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"").matcher(html);
        assertThat(m.find()).as("hidden _csrf input").isTrue();
        return m.group(1);
    }

    private HttpRequest.Builder builder(String path) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", host);
        if (!cookies.isEmpty()) {
            request.header("Cookie", cookieHeader());
        }
        return request;
    }

    private <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler) throws Exception {
        HttpResponse<T> response = client.send(request, handler);
        for (String setCookie : response.headers().allValues("Set-Cookie")) {
            String pair = setCookie.split(";", 2)[0];
            int eq = pair.indexOf('=');
            if (eq > 0) {
                String name = pair.substring(0, eq).trim();
                String value = pair.substring(eq + 1).trim();
                if (value.isEmpty() || setCookie.contains("Max-Age=0")) {
                    cookies.remove(name);
                } else {
                    cookies.put(name, value);
                }
            }
        }
        return response;
    }
}
