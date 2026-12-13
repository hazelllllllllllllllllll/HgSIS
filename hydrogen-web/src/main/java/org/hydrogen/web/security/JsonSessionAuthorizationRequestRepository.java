package org.hydrogen.web.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import org.springframework.security.oauth2.client.web.AuthorizationRequestRepository;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.security.oauth2.core.endpoint.OAuth2ParameterNames;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Remembers an OIDC authorization request between the redirect to the identity provider and the callback, as a
 * JSON string in the HTTP session. Spring Security's own repository stores a Java-serialized object.
 *
 * <p>Only one request is kept: starting a new sign-in replaces an unfinished one. The callback is matched by its
 * {@code state}, and the request is removed when it is used.
 */
public final class JsonSessionAuthorizationRequestRepository implements AuthorizationRequestRepository<OAuth2AuthorizationRequest> {

    public static final String ATTRIBUTE = "hydrogen.oauth2.request";

    private final JsonMapper json = JsonMapper.builder().build();

    @Override
    public OAuth2AuthorizationRequest loadAuthorizationRequest(HttpServletRequest request) {
        String state = request.getParameter(OAuth2ParameterNames.STATE);
        HttpSession session = request.getSession(false);
        if (state == null || session == null || !(session.getAttribute(ATTRIBUTE) instanceof String stored)) {
            return null;
        }
        OAuth2AuthorizationRequest authorizationRequest = read(stored);
        return state.equals(authorizationRequest.getState()) ? authorizationRequest : null;
    }

    @Override
    public void saveAuthorizationRequest(OAuth2AuthorizationRequest authorizationRequest, HttpServletRequest request,
            HttpServletResponse response) {
        if (authorizationRequest == null) {
            HttpSession session = request.getSession(false);
            if (session != null) {
                session.removeAttribute(ATTRIBUTE);
            }
            return;
        }
        request.getSession(true).setAttribute(ATTRIBUTE, write(authorizationRequest));
    }

    @Override
    public OAuth2AuthorizationRequest removeAuthorizationRequest(HttpServletRequest request, HttpServletResponse response) {
        OAuth2AuthorizationRequest found = loadAuthorizationRequest(request);
        if (found != null) {
            request.getSession().removeAttribute(ATTRIBUTE);
        }
        return found;
    }

    String write(OAuth2AuthorizationRequest r) {
        ObjectNode node = json.createObjectNode();
        node.put("authorizationUri", r.getAuthorizationUri());
        node.put("clientId", r.getClientId());
        node.put("redirectUri", r.getRedirectUri());
        node.put("state", r.getState());
        node.put("authorizationRequestUri", r.getAuthorizationRequestUri());
        node.set("scopes", json.valueToTree(r.getScopes()));
        node.set("additionalParameters", json.valueToTree(stringsOnly(r.getAdditionalParameters())));
        node.set("attributes", json.valueToTree(stringsOnly(r.getAttributes())));
        return json.writeValueAsString(node);
    }

    OAuth2AuthorizationRequest read(String stored) {
        JsonNode node = json.readTree(stored);
        Set<String> scopes = new LinkedHashSet<>();
        node.get("scopes").forEach(s -> scopes.add(s.asString()));
        return OAuth2AuthorizationRequest.authorizationCode()
                .authorizationUri(node.get("authorizationUri").asString())
                .clientId(node.get("clientId").asString())
                .redirectUri(text(node, "redirectUri"))
                .state(text(node, "state"))
                .scopes(scopes)
                .additionalParameters(map(node.get("additionalParameters")))
                .attributes(map(node.get("attributes")))
                .authorizationRequestUri(node.get("authorizationRequestUri").asString())
                .build();
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asString();
    }

    private static Map<String, Object> map(JsonNode node) {
        Map<String, Object> map = new LinkedHashMap<>();
        if (node != null) {
            node.properties().forEach(e -> map.put(e.getKey(), e.getValue().asString()));
        }
        return map;
    }

    /** Every value Spring Security puts here (registration id, nonce, PKCE verifier) is a string. */
    private static Map<String, String> stringsOnly(Map<String, Object> values) {
        Map<String, String> strings = new LinkedHashMap<>();
        values.forEach((k, v) -> {
            if (v != null) {
                strings.put(k, String.valueOf(v));
            }
        });
        return strings;
    }
}
