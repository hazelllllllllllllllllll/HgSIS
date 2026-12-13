package org.hydrogen.web.security;

import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.time.Duration;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.domain.auth.AuthUser;
import org.hydrogen.domain.auth.PendingSignIn;
import org.hydrogen.web.session.JsonSessionAttributeCodec;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.convert.ConversionService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.session.config.annotation.web.http.EnableSpringHttpSession;
import org.springframework.session.jdbc.JdbcIndexedSessionRepository;
import org.springframework.session.web.http.CookieSerializer;
import org.springframework.session.web.http.DefaultCookieSerializer;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * HTTP sessions in SQL Server ({@code dbo.spring_session} in the ops database), through Spring Session JDBC.
 *
 * <ul>
 *   <li><b>JSON only.</b> Attributes are written by {@link JsonSessionAttributeCodec} (the bean
 *       {@code springSessionConversionService}), so {@code attribute_bytes} is UTF-8 JSON and never Java
 *       serialization. Only the allow-listed types can be stored: strings, numbers, booleans, UUIDs, instants,
 *       {@link AuthUser} and {@link PendingSignIn}. Storing anything else fails loudly at save.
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
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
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
        return new JsonSessionAttributeCodec(AuthUser.class, PendingSignIn.class).asConversionService();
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
