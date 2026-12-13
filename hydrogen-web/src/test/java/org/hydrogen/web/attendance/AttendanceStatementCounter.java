package org.hydrogen.web.attendance;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.springframework.jdbc.datasource.DelegatingDataSource;

/**
 * An {@link AttendanceWeb} whose district pool counts the SQL statements prepared through it, so a test can pin how
 * many round trips one attendance request makes.
 */
final class AttendanceStatementCounter extends AttendanceWeb {

    private static final Set<String> STATEMENT_FACTORIES = Set.of("prepareStatement", "prepareCall", "createStatement");

    private final AtomicInteger statements = new AtomicInteger();
    private final Map<DataSource, DataSource> wrapped = new ConcurrentHashMap<>();

    AttendanceStatementCounter(TenantPoolManager pools) {
        super(pools);
    }

    int statements() {
        return statements.get();
    }

    void reset() {
        statements.set(0);
    }

    @Override
    DataSource ds() {
        // One wrapper per pool, so a transaction manager and the code inside it see the same DataSource object.
        return wrapped.computeIfAbsent(super.ds(), target -> new DelegatingDataSource(target) {
            @Override
            public Connection getConnection() throws SQLException {
                return counting(super.getConnection());
            }

            @Override
            public Connection getConnection(String username, String password) throws SQLException {
                return counting(super.getConnection(username, password));
            }
        });
    }

    private Connection counting(Connection connection) {
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[] {Connection.class},
                (proxy, method, args) -> {
                    if (STATEMENT_FACTORIES.contains(method.getName())) {
                        statements.incrementAndGet();
                    }
                    try {
                        return method.invoke(connection, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }
}
