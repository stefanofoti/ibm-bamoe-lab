package signal.reproducer;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import javax.sql.DataSource;

import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.stereotype.Component;

/**
 * Measures every database query executed by the current thread while monitoring is active
 * ({@link #start()} / {@link #stop()}): rows returned, bytes read from the result set and elapsed time.
 * <p>
 * Elapsed time runs from executeQuery until the result set is closed, so it includes the transfer
 * of the rows from the database. Bytes are the sizes of the values read with getBytes/getString
 * (for the process instance queries this is the bytea payload).
 */
@Component
public class QueryMonitor implements BeanPostProcessor {

    /** One executed query. */
    public record QueryStats(String sql, Map<Integer, String> params, long rows, long bytes, long ms) {
    }

    private static final ThreadLocal<List<QueryStats>> CURRENT = new ThreadLocal<>();

    public static void start() {
        CURRENT.set(new ArrayList<>());
    }

    public static List<QueryStats> stop() {
        List<QueryStats> stats = CURRENT.get();
        CURRENT.remove();
        return stats == null ? List.of() : stats;
    }

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) {
        if (bean instanceof DataSource ds && !(bean instanceof DelegatingDataSource)) {
            return new MonitoringDataSource(ds);
        }
        return bean;
    }

    static final class MonitoringDataSource extends DelegatingDataSource {
        MonitoringDataSource(DataSource target) {
            super(target);
        }

        @Override
        public Connection getConnection() throws SQLException {
            return wrapConnection(super.getConnection());
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return wrapConnection(super.getConnection(username, password));
        }
    }

    private static Connection wrapConnection(Connection connection) {
        return proxy(Connection.class, connection, (target, method, args) -> {
            Object result = invoke(target, method, args);
            if (result instanceof PreparedStatement ps && method.getName().equals("prepareStatement")
                    && args != null && args.length > 0 && args[0] instanceof String sql) {
                return wrapStatement(ps, sql);
            }
            return result;
        });
    }

    private static PreparedStatement wrapStatement(PreparedStatement statement, String sql) {
        Map<Integer, String> params = new TreeMap<>();
        return proxy(PreparedStatement.class, statement, (target, method, args) -> {
            if (method.getName().equals("setString") && args.length == 2 && args[0] instanceof Integer i) {
                params.put(i, String.valueOf(args[1]));
            }
            if (method.getName().equals("executeQuery") && (args == null || args.length == 0)) {
                List<QueryStats> sink = CURRENT.get();
                long t0 = System.nanoTime();
                ResultSet rs = (ResultSet) invoke(target, method, args);
                return sink == null ? rs : wrapResultSet(rs, sql, new TreeMap<>(params), t0, sink);
            }
            return invoke(target, method, args);
        });
    }

    private static ResultSet wrapResultSet(ResultSet resultSet, String sql, Map<Integer, String> params, long t0,
            List<QueryStats> sink) {
        long[] rowsAndBytes = new long[2];
        boolean[] recorded = new boolean[1];
        return proxy(ResultSet.class, resultSet, (target, method, args) -> {
            Object result = invoke(target, method, args);
            switch (method.getName()) {
                case "next" -> {
                    if (Boolean.TRUE.equals(result)) {
                        rowsAndBytes[0]++;
                    }
                }
                case "getBytes" -> rowsAndBytes[1] += result == null ? 0 : ((byte[]) result).length;
                case "getString" -> rowsAndBytes[1] += result == null ? 0 : ((String) result).length();
                case "close" -> {
                    if (!recorded[0]) {
                        recorded[0] = true;
                        sink.add(new QueryStats(sql.replaceAll("\\s+", " ").trim(), params, rowsAndBytes[0],
                                rowsAndBytes[1], (System.nanoTime() - t0) / 1_000_000));
                    }
                }
                default -> {
                }
            }
            return result;
        });
    }

    @FunctionalInterface
    private interface Handler {
        Object handle(Object target, Method method, Object[] args) throws Throwable;
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, T target, Handler handler) {
        InvocationHandler ih = (p, method, args) -> handler.handle(target, method, args);
        return (T) Proxy.newProxyInstance(QueryMonitor.class.getClassLoader(), new Class<?>[] { type }, ih);
    }

    private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }
}
