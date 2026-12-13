package org.hydrogen.web.security;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.WeakHashMap;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.session.FindByIndexNameSessionRepository;
import org.springframework.session.Session;
import org.springframework.session.jdbc.JdbcIndexedSessionRepository;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Spring Session's JDBC repository, made district-aware.
 *
 * <ul>
 *   <li>A session is created only inside a district and remembers it in the attribute
 *       {@link HydrogenSessionConfig#DISTRICT_ATTRIBUTE}.
 *   <li>A session is only found on its own district's hosts. On any other district it does not exist, so a cookie
 *       carried to another district's host is simply anonymous there.
 *   <li>The session row and every attribute row carry {@code district_slug}, so leaving a district can purge its
 *       sessions from a shared ops database. The first save of a new session stamps the session row and the
 *       attributes written with it; attributes added later copy the slug from the session row as they are inserted
 *       (see {@link HydrogenSessionConfig#CREATE_ATTRIBUTE_QUERY}).
 * </ul>
 */
@SuppressWarnings({"rawtypes", "unchecked"})
public final class DistrictSessionRepository implements FindByIndexNameSessionRepository<Session>, AutoCloseable {

    private static final String STAMP_NEW_SESSION = """
            UPDATE dbo.spring_session SET district_slug = ? WHERE session_id = ? AND district_slug IS NULL;
            UPDATE a SET district_slug = s.district_slug
              FROM dbo.spring_session_attributes a
              JOIN dbo.spring_session s ON s.primary_id = a.session_primary_id
             WHERE s.session_id = ? AND a.district_slug IS NULL;
            """;

    private final JdbcIndexedSessionRepository jdbc;
    private final FindByIndexNameSessionRepository delegate;
    private final DataSource ops;
    private final TransactionTemplate transactions;
    private final Set<Session> unstamped = Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

    /** @param ops the ops database the delegate writes to */
    public DistrictSessionRepository(JdbcIndexedSessionRepository delegate, DataSource ops) {
        this.jdbc = Objects.requireNonNull(delegate, "delegate");
        this.delegate = delegate;
        this.ops = Objects.requireNonNull(ops, "ops");
        this.transactions = new TransactionTemplate(new DataSourceTransactionManager(ops));
    }

    @Override
    public Session createSession() {
        TenantDescriptor tenant = TenantContext.current().orElseThrow(
                () -> new IllegalStateException("An HTTP session can only be created for a district host"));
        Session session = (Session) delegate.createSession();
        session.setAttribute(HydrogenSessionConfig.DISTRICT_ATTRIBUTE, tenant.slug());
        unstamped.add(session);
        return session;
    }

    @Override
    public void save(Session session) {
        if (unstamped.contains(session)) {
            String slug = (String) session.getAttribute(HydrogenSessionConfig.DISTRICT_ATTRIBUTE);
            transactions.executeWithoutResult(status -> {
                delegate.save(session);
                JdbcClient.create(ops).sql(STAMP_NEW_SESSION).params(slug, session.getId(), session.getId()).update();
            });
            unstamped.remove(session);
        } else {
            delegate.save(session);
        }
    }

    @Override
    public Session findById(String id) {
        Session session = (Session) delegate.findById(id);
        return session != null && belongsToCurrentDistrict(session) ? session : null;
    }

    @Override
    public void deleteById(String id) {
        if (findById(id) != null) {
            delegate.deleteById(id);
        }
    }

    @Override
    public Map<String, Session> findByIndexNameAndIndexValue(String indexName, String indexValue) {
        Map<String, Session> found = new LinkedHashMap<>();
        ((Map<String, Session>) delegate.findByIndexNameAndIndexValue(indexName, indexValue)).forEach((id, session) -> {
            if (belongsToCurrentDistrict(session)) {
                found.put(id, session);
            }
        });
        return found;
    }

    /** Stops the JDBC repository's expired-session cleanup. */
    @Override
    public void close() {
        jdbc.destroy();
    }

    private static boolean belongsToCurrentDistrict(Session session) {
        Optional<TenantDescriptor> tenant = TenantContext.current();
        return tenant.isPresent() && tenant.get().slug().equals(session.getAttribute(HydrogenSessionConfig.DISTRICT_ATTRIBUTE));
    }
}
