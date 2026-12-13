package org.hydrogen.cli;

import java.util.regex.Pattern;

/**
 * Writes the IIS side of a Hydrogen install: a {@code web.config} that makes IIS (with the URL Rewrite and
 * Application Request Routing add-ons) a reverse proxy in front of the Hydrogen process, and the
 * PowerShell that sets the parts of IIS a {@code web.config} is not allowed to set.
 *
 * <p>The one rule that matters for safety: IIS delivers every request to Hydrogen from loopback, and
 * Hydrogen believes {@code X-Forwarded-Host} from a trusted peer to choose the district. So the generated
 * rule <em>overwrites</em> that header with the real {@code Host} on every request. A client that sends its
 * own {@code X-Forwarded-Host} has it replaced, and cannot pick another district's database.
 *
 * <p>What IIS allows where, from Microsoft's URL Rewrite reference: a site-level rule may set a server
 * variable (here {@code HTTP_X_FORWARDED_HOST}) only after the server administrator lists it in
 * {@code allowedServerVariables}, which lives in {@code applicationHost.config}. That step is in
 * {@link #generateServerSettingsScript()}, not in the {@code web.config}, and the rule fails at run time
 * until it has been run.
 *
 * <p>Everything interpolated is validated by a strict pattern first, so no value ever needs escaping.
 *
 * <p><b>Not yet loaded by a real IIS.</b> The tests prove the document is well-formed and carries the
 * header, buffering and WebSocket settings; they cannot prove IIS accepts it. Microsoft documents
 * {@code <webSocket>} as configurable at site and application level, but its documentation does not say
 * whether ARR's {@code <proxy>} section may appear in a site {@code web.config}. If a server locks it, IIS
 * answers 500.19; the server-wide equivalents in {@link #generateServerSettingsScript()} then carry the
 * settings, and the two {@code <proxy>} elements here should be removed. Try it on a Windows Server with
 * URL Rewrite and ARR installed before an installer ships it.
 */
public final class IisConfigGenerator {

    static final String DEFAULT_BACKEND_HOST = "127.0.0.1";
    static final String FORWARDED_HOST_VARIABLE = "HTTP_X_FORWARDED_HOST";

    /** Paths that stream: server-sent events and AI replies. ARR must pass bytes through as they arrive. */
    private static final String[] STREAMING_PATHS = {"events", "ai"};

    private static final Pattern HOST_NAME = Pattern.compile("[A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?");
    private static final Pattern IPV6 = Pattern.compile("(?=(?:[^:]*:){2,})[0-9A-Fa-f:]{2,39}");
    private static final Pattern POOL_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9 ._-]{0,63}");

    private IisConfigGenerator() {}

    /**
     * The {@code web.config} for the IIS site that fronts Hydrogen.
     *
     * @param backendPort where Hydrogen listens, 1 to 65535
     * @param backendHost where Hydrogen listens; blank means {@value #DEFAULT_BACKEND_HOST}. A host name,
     *     an IPv4 address or an IPv6 address
     * @throws IllegalArgumentException for a port out of range or a host that is not a plain address
     */
    public static String generateWebConfig(int backendPort, String backendHost) {
        if (backendPort < 1 || backendPort > 65535) {
            throw new IllegalArgumentException("The backend port must be a number from 1 to 65535, but was " + backendPort + ".");
        }
        String target = urlHost(backendHost) + ":" + backendPort;

        StringBuilder xml = new StringBuilder(2048);
        xml.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        xml.append("<!--\n");
        xml.append("  Reverse proxy from IIS to Hydrogen SIS.\n");
        xml.append("  Needs the IIS URL Rewrite and Application Request Routing add-ons, and the WebSocket Protocol\n");
        xml.append("  feature. Run the companion PowerShell once as an administrator: IIS only lets a site's\n");
        xml.append("  web.config set the forwarded-host header after the server allows it.\n");
        xml.append("-->\n");
        xml.append("<configuration>\n");
        // Streams must reach the browser as they are written, so ARR may not hold them in a buffer.
        for (String path : STREAMING_PATHS) {
            xml.append("  <location path=\"").append(path).append("\">\n");
            xml.append("    <system.webServer>\n");
            xml.append("      <proxy responseBufferLimit=\"0\" />\n");
            xml.append("    </system.webServer>\n");
            xml.append("  </location>\n");
        }
        xml.append("  <system.webServer>\n");
        xml.append("    <webSocket enabled=\"true\" />\n");
        // The real Host header goes through to Hydrogen, redirects are left untouched, and a 10m timeout
        // covers long-running setup migrations and streaming responses.
        xml.append("    <proxy enabled=\"true\" preserveHostHeader=\"true\" reverseRewriteHostInResponseHeaders=\"false\" timeout=\"00:10:00\" />\n");
        xml.append("    <rewrite>\n");
        xml.append("      <rules>\n");
        xml.append("        <rule name=\"Hydrogen reverse proxy\" stopProcessing=\"true\">\n");
        xml.append("          <match url=\"(.*)\" />\n");
        xml.append("          <serverVariables>\n");
        // replace=true: whatever X-Forwarded-Host the client sent is overwritten, never appended to.
        xml.append("            <set name=\"").append(FORWARDED_HOST_VARIABLE)
                .append("\" value=\"{HTTP_HOST}\" replace=\"true\" />\n");
        xml.append("          </serverVariables>\n");
        xml.append("          <action type=\"Rewrite\" url=\"http://").append(target).append("/{R:1}\" />\n");
        xml.append("        </rule>\n");
        xml.append("      </rules>\n");
        xml.append("    </rewrite>\n");
        xml.append("  </system.webServer>\n");
        xml.append("</configuration>\n");
        return xml.toString();
    }

    /**
     * PowerShell that keeps the Hydrogen application pool alive for long-lived connections: no idle
     * time-out and no timed recycle, either of which would drop every open event stream and WebSocket.
     *
     * @throws IllegalArgumentException for a blank name or one with characters outside letters, digits,
     *     spaces, dots, hyphens and underscores
     */
    public static String generateAppPoolScript(String appPoolName) {
        if (appPoolName == null || !POOL_NAME.matcher(appPoolName).matches()) {
            throw new IllegalArgumentException(
                    "The application pool name must be 1 to 64 letters, digits, spaces, dots, hyphens or underscores.");
        }
        return """
                # Keep the Hydrogen application pool alive for long-lived event streams and WebSockets.
                Import-Module WebAdministration
                $appPool = '%s'
                $poolPath = "IIS:\\AppPools\\$appPool"
                Set-ItemProperty $poolPath -Name processModel.idleTimeout -Value ([TimeSpan]::Zero)
                Set-ItemProperty $poolPath -Name recycling.periodicRestart.time -Value ([TimeSpan]::Zero)
                """.formatted(appPoolName);
    }

    /**
     * PowerShell for the server-wide settings a site {@code web.config} cannot make: allow the rewrite rule
     * to set the forwarded-host header, keep the real Host header, and do not buffer ARR responses.
     */
    public static String generateServerSettingsScript() {
        return """
                # Server-wide IIS settings for the Hydrogen reverse proxy. Run once, as an administrator.
                # Note: system.webServer/proxy settings below apply server-wide to all ARR-proxied sites on this IIS host.
                Import-Module WebAdministration
                $server = 'MACHINE/WEBROOT/APPHOST'

                # A site's rewrite rule may only set a server variable the server has allowed.
                $allowed = Get-WebConfiguration -PSPath $server `
                    -Filter "system.webServer/rewrite/allowedServerVariables/add[@name='%1$s']"
                if (-not $allowed) {
                    Add-WebConfigurationProperty -PSPath $server -Filter 'system.webServer/rewrite/allowedServerVariables' `
                        -Name '.' -Value @{ name = '%1$s' }
                }

                # Proxy on, the real Host header passed to Hydrogen, redirects left as Hydrogen wrote them,
                # and a 10-minute proxy timeout so /setup migrations and streaming responses are not cut off at 30s.
                Set-WebConfigurationProperty -PSPath $server -Filter 'system.webServer/proxy' -Name 'enabled' -Value $true
                Set-WebConfigurationProperty -PSPath $server -Filter 'system.webServer/proxy' -Name 'preserveHostHeader' -Value $true
                Set-WebConfigurationProperty -PSPath $server -Filter 'system.webServer/proxy' -Name 'reverseRewriteHostInResponseHeaders' -Value $false
                Set-WebConfigurationProperty -PSPath $server -Filter 'system.webServer/proxy' -Name 'timeout' -Value '00:10:00'
                # 0 means ARR passes response bytes through as they arrive. The site web.config also sets this
                # for /events and /ai; setting it here as well covers a site that ignores its own web.config.
                Set-WebConfigurationProperty -PSPath $server -Filter 'system.webServer/proxy' -Name 'responseBufferLimit' -Value 0
                """.formatted(FORWARDED_HOST_VARIABLE);
    }

    /** The host as it goes after {@code http://}: IPv6 in brackets, nothing else that could change the URL. */
    private static String urlHost(String backendHost) {
        String host = backendHost == null || backendHost.isBlank() ? DEFAULT_BACKEND_HOST : backendHost.strip();
        if (IPV6.matcher(host).matches()) {
            return "[" + host + "]";
        }
        if (HOST_NAME.matcher(host).matches()) {
            return host;
        }
        throw new IllegalArgumentException(
                "The backend host must be a host name, an IPv4 address or an IPv6 address, with no port, path or punctuation.");
    }
}
