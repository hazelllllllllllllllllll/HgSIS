package org.hydrogen.loadtest;

/**
 * How each request is routed to its district.
 */
public enum HostRoutingMode {
    /**
     * Sets the {@code Host} header to the district hostname while connecting to {@code baseUri}.
     * The JDK client only allows this when the JVM starts with
     * {@code -Djdk.httpclient.allowRestrictedHeaders=host}; {@link LoadTestCli#main} sets it.
     */
    HOST_HEADER,
    /**
     * Sends {@code X-Forwarded-Host: <district hostname>} against {@code baseUri}. Hydrogen only honours
     * it when the harness's address is in its trusted-proxy list; otherwise it routes by {@code Host}.
     */
    X_FORWARDED_HOST,
    /** Rewrites the request URI host to the district hostname (needs DNS for each hostname). */
    SUBDOMAIN_URI
}
