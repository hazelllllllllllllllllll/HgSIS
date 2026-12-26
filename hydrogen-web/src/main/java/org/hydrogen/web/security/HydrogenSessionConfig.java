package org.hydrogen.web.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.time.Duration;
import java.util.Arrays;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.domain.auth.AuthUser;
import org.hydrogen.domain.auth.ImpersonationState;
import org.hydrogen.domain.auth.PendingSignIn;
import org.hydrogen.web.dataworkspace.ConditionalOnDataWorkspaceRole;
import org.hydrogen.web.session.JsonSessionAttributeCodec;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.core.convert.ConversionService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.session.config.annotation.web.http.EnableSpringHttpSession;
import org.springframework.session.jdbc.JdbcIndexedSessionRepository;
import org.springframework.session.web.http.CookieSerializer;
import org.springframework.session.web.http.DefaultCookieSerializer;
import org.springframework.session.web.http.SessionRepositoryFilter;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * HTTP sessions in SQL Server ({@code dbo.spring_session} in the ops database), through Spring Session JDBC.
 *
 * <ul>
 *   <li><b>JSON only.</b> Attributes are written by {@link JsonSessionAttributeCodec} (the bean
 *       {@code springSessionConversionService}), so {@code attribute_bytes} is UTF-8 JSON and never Java
 *       serialization. Only the allow-listed types can be stored: strings, numbers, booleans, UUIDs, instants,
 *       {@link AuthUser}, {@link PendingSignIn} and {@link SubPassSession}. Storing anything else fails loudly at save.
 *   <li><b>Per district.</b> {@link DistrictSessionRepository} ties each session to the district it was created in
 *       and fills {@code district_slug} on every row.
 *   <li><b>Sliding idle timeout.</b> {@code hydrogen.auth.session.idle-timeout} (default 30 minutes, for staff):
 *       every request moves the expiry forward, and a session idle for longer is gone. Expired rows are deleted
 *       every minute ({@code hydrogen.auth.session.cleanup-cron}).
 *   <li><b>Cookie.</b> {@code HYDROGEN_SESSION}: HttpOnly, SameSite=Lax, host-only, and Secure unless
 *       {@code hydrogen.auth.session.secure-cookie=false} (local plain-HTTP testing only).
 * </ul>
 *
 * <p>The ops pool is looked up on every use, because in single mode it is the district's pool and can be replaced.
 *
 * <p>Runs on a {@code web} node and on a dedicated {@code reporting} node (so the Data Workspace signs people in
 * and keeps their sessions exactly as the web role does); see {@link ConditionalOnDataWorkspaceRole}.
 *
 * <p><b>Static files never touch the session.</b> A request that carries the session cookie loads that session
 * and writes it back when it finishes (the sliding idle timeout moves the expiry), and the JDBC repository's write
 * also sets {@code SESSION_ID} to the id the request started with. When sign-in changes the session id, a style
 * sheet or font the sign-in page was still fetching under the old id could therefore finish after the sign-in and
 * put the old id back, and the browser's new cookie then named no session: the next page bounced to {@code /sign-in}.
 * {@link StaticFilesWithoutSessionFilter} hides the cookie from {@code /css}, {@code /js}, {@code /img},
 * {@code /branding} and {@code /favicon.ico} so those requests cannot race a sign-in (and cost no session reads or
 * writes).
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnDataWorkspaceRole
@EnableSpringHttpSession
public class HydrogenSessionConfig {

    /** Session attribute naming the district a session belongs to. */
    public static final String DISTRICT_ATTRIBUTE = "hydrogen.district";

    public static final String COOKIE_NAME = "HYDROGEN_SESSION";

    /** Attribute inserts copy {@code district_slug} from their session row. */
    static final String CREATE_ATTRIBUTE_QUERY = """
            INSERT INTO %TABLE_NAME%_ATTRIBUTES (SESSION_PRIMARY_ID, ATTRIBUTE_NAME, ATTRIBUTE_BYTES, DISTRICT_SLUG)
            SELECT v.session_primary_id, v.attribute_name, v.attribute_bytes, s.DISTRICT_SLUG
              FROM (VALUES (?, ?, ?)) AS v (session_primary_id, attribute_name, attribute_bytes)
              LEFT JOIN %TABLE_NAME% s ON s.PRIMARY_ID = v.session_primary_id
            """;

    @Bean
    @Qualifier("springSessionConversionService")
    ConversionService springSessionConversionService() {
        return new JsonSessionAttributeCodec(
                        AuthUser.class, PendingSignIn.class, SubPassSession.class, ImpersonationState.class)
                .asConversionService();
    }

    /**
     * The only {@code SessionRepository} bean, so Spring Session's filter uses it. The JDBC repository inside it is
     * not a bean of its own; closing this one stops its cleanup schedule.
     */
    @Bean(destroyMethod = "close")
    DistrictSessionRepository sessionRepository(
            OpsDataSourceProvider ops,
            @Qualifier("springSessionConversionService") ConversionService springSessionConversionService,
            @Value("${hydrogen.auth.session.idle-timeout:30m}") Duration idleTimeout,
            @Value("${hydrogen.auth.session.cleanup-cron:0 * * * * *}") String cleanupCron) {
        if (idleTimeout.isNegative() || idleTimeout.isZero()) {
            throw new IllegalArgumentException("hydrogen.auth.session.idle-timeout must be positive");
        }
        // One DataSource instance for both, so the transaction manager and the JdbcTemplate share its connection.
        DataSource dataSource = new OpsDataSource(ops);
        JdbcIndexedSessionRepository jdbc = new JdbcIndexedSessionRepository(
                new JdbcTemplate(dataSource), new TransactionTemplate(new DataSourceTransactionManager(dataSource)));
        jdbc.setTableName("dbo.spring_session");
        jdbc.setCreateSessionAttributeQuery(CREATE_ATTRIBUTE_QUERY);
        jdbc.setConversionService(springSessionConversionService);
        jdbc.setDefaultMaxInactiveInterval(idleTimeout);
        jdbc.setCleanupCron(cleanupCron);
        jdbc.afterPropertiesSet();
        return new DistrictSessionRepository(jdbc, dataSource);
    }

    @Bean
    StaticFilesWithoutSessionFilter staticFilesWithoutSessionFilter() {
        return new StaticFilesWithoutSessionFilter();
    }

    /**
     * Runs just ahead of Spring Session's filter and, for static files only, takes the session cookie out of the
     * request it passes on, so no session is loaded or saved for them.
     */
    @Order(SessionRepositoryFilter.DEFAULT_ORDER - 10)
    static final class StaticFilesWithoutSessionFilter extends OncePerRequestFilter {

        @Override
        protected boolean shouldNotFilter(HttpServletRequest request) {
            String path = request.getRequestURI();
            return !(path.startsWith("/css/")
                    || path.startsWith("/js/")
                    || path.startsWith("/img/")
                    || path.startsWith("/branding/")
                    || path.equals("/favicon.ico"));
        }

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            chain.doFilter(new HttpServletRequestWrapper(request) {
                @Override
                public Cookie[] getCookies() {
                    Cookie[] cookies = super.getCookies();
                    return cookies == null
                            ? null
                            : Arrays.stream(cookies).filter(c -> !COOKIE_NAME.equals(c.getName())).toArray(Cookie[]::new);
                }
            }, response);
        }
    }

    @Bean
    CookieSerializer cookieSerializer(@Value("${hydrogen.auth.session.secure-cookie:true}") boolean secure) {
        DefaultCookieSerializer cookies = new DefaultCookieSerializer();
        cookies.setCookieName(COOKIE_NAME);
        cookies.setUseHttpOnlyCookie(true);
        cookies.setSameSite("Lax");
        cookies.setUseSecureCookie(secure);
        cookies.setCookiePath("/");
        return cookies;
    }

    /** Asks {@link OpsDataSourceProvider} for the pool on every connection, never keeping one. */
    static final class OpsDataSource implements DataSource {

        private final OpsDataSourceProvider ops;

        OpsDataSource(OpsDataSourceProvider ops) {
            this.ops = ops;
        }

        @Override
        public Connection getConnection() throws SQLException {
            return ops.opsDataSource().getConnection();
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return ops.opsDataSource().getConnection(username, password);
        }

        @Override
        public PrintWriter getLogWriter() throws SQLException {
            return ops.opsDataSource().getLogWriter();
        }

        @Override
        public void setLogWriter(PrintWriter out) throws SQLException {
            ops.opsDataSource().setLogWriter(out);
        }

        @Override
        public void setLoginTimeout(int seconds) throws SQLException {
            ops.opsDataSource().setLoginTimeout(seconds);
        }

        @Override
        public int getLoginTimeout() throws SQLException {
            return ops.opsDataSource().getLoginTimeout();
        }

        @Override
        public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            throw new SQLFeatureNotSupportedException();
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            if (iface.isInstance(this)) {
                return iface.cast(this);
            }
            return ops.opsDataSource().unwrap(iface);
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) throws SQLException {
            return iface.isInstance(this) || ops.opsDataSource().isWrapperFor(iface);
        }
    }
}
