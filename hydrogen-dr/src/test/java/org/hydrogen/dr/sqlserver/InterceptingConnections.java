package org.hydrogen.dr.sqlserver;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Test-only {@link ConnectionFactory} wrapper that runs a callback just before or just after the service
 * executes a statement whose SQL contains a marker. It lets a test act as a concurrent DBA or job at an exact
 * point in the rehearsal (create a database between the existence check and the RESTORE, take a nightly
 * backup mid-rehearsal, make {@code xp_delete_files} fail) without any hook in production code.
 */
final class InterceptingConnections implements ConnectionFactory {

    enum When { BEFORE, AFTER }

    @FunctionalInterface
    interface Action {
        /** @param sql the statement the service is executing */
        void run(String sql) throws Exception;
    }

    private record Rule(String marker, When when, Action action, boolean once) {}

    private static final Set<String> EXECUTE_METHODS = Set.of("execute", "executeQuery", "executeUpdate");

    private final ConnectionFactory delegate;
    private final List<Rule> rules = new ArrayList<>();
    private final List<Rule> fired = new ArrayList<>();
    private final List<Connection> opened = new ArrayList<>();

    InterceptingConnections(ConnectionFactory delegate) {
        this.delegate = delegate;
    }

    InterceptingConnections before(String marker, Action action) {
        rules.add(new Rule(marker, When.BEFORE, action, true));
        return this;
    }

    InterceptingConnections after(String marker, Action action) {
        rules.add(new Rule(marker, When.AFTER, action, true));
        return this;
    }

    /** The real connections handed out so far, in order; the first is the service's server connection. */
    List<Connection> opened() {
        return opened;
    }

    boolean fired(String marker) {
        return fired.stream().anyMatch(r -> r.marker().equals(marker));
    }

    @Override
    public Connection open(String database) throws SQLException {
        Connection real = delegate.open(database);
        opened.add(real);
        return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Connection.class},
                (proxy, method, args) -> {
                    Object result = invoke(real, method, args);
                    if (method.getName().equals("prepareStatement") && args != null && args[0] instanceof String sql) {
                        return wrap((PreparedStatement) result, PreparedStatement.class, sql);
                    }
                    if (method.getName().equals("createStatement")) {
                        return wrap((Statement) result, Statement.class, null);
                    }
                    return result;
                });
    }

    private <T extends Statement> T wrap(T real, Class<T> type, String preparedSql) {
        InvocationHandler handler = (proxy, method, args) -> {
            String sql = preparedSql;
            if (sql == null && args != null && args.length > 0 && args[0] instanceof String s) {
                sql = s;
            }
            boolean executes = EXECUTE_METHODS.contains(method.getName()) && sql != null;
            if (executes) {
                fire(sql, When.BEFORE);
            }
            Object result = invoke(real, method, args);
            if (executes) {
                fire(sql, When.AFTER);
            }
            return result;
        };
        return type.cast(Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {type}, handler));
    }

    private void fire(String sql, When when) throws Exception {
        for (Rule rule : List.copyOf(rules)) {
            if (rule.when() == when && sql.contains(rule.marker())) {
                if (rule.once()) {
                    rules.remove(rule);
                }
                fired.add(rule);
                rule.action().run(sql);
            }
        }
    }

    private static Object invoke(Object target, java.lang.reflect.Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }
}
