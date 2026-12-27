package com.mystipixel.royaltrade.trade;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Logger;

/** A database in memory that can refuse connections, or commit and report an error all the same. */
final class FlakyDatabase implements DataSource {

    private final Connection real;
    private final ReentrantLock lock = new ReentrantLock();
    // how many more transactions go wrong, and whether they are done all the same
    private volatile int failing;
    private volatile boolean afterwards;
    private volatile int sent;

    FlakyDatabase() {
        try {
            real = DriverManager.getConnection("jdbc:sqlite::memory:");
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    void trouble(int transactions, boolean doneAllTheSame) {
        failing = transactions;
        afterwards = doneAllTheSame;
    }

    /** How many items have been put in. */
    int sent() {
        return sent;
    }

    @Override public String toString() {
        return failing + (afterwards ? " done" : " not done");
    }

    @Override public Connection getConnection() throws SQLException {
        if (failing > 0 && !afterwards) {
            failing--;
            throw new SQLException("no connection");
        }
        lock.lock();
        return proxy(Connection.class, (self, method, arguments) -> {
            if (method.getName().equals("close")) {
                lock.unlock();
                return null;
            }
            if (method.getName().equals("prepareStatement") && ((String) arguments[0]).startsWith("INSERT INTO royaltrade_owed ")) {
                sent++;
            }
            Object result = call(real, method, arguments);
            return result instanceof Statement statement && !(result instanceof PreparedStatement) ? watched(statement) : result;
        });
    }

    private Statement watched(Statement statement) {
        return proxy(Statement.class, (self, method, arguments) -> {
            Object result = call(statement, method, arguments);
            if (failing > 0 && arguments != null && "COMMIT".equals(arguments[0])) {
                failing--;
                throw new SQLException("connection lost, outcome unknown");
            }
            return result;
        });
    }

    private static Object call(Object target, java.lang.reflect.Method method, Object[] arguments) throws Throwable {
        try {
            return method.invoke(target, arguments);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(FlakyDatabase.class.getClassLoader(), new Class<?>[]{type}, handler));
    }

    void close() throws SQLException {
        real.close();
    }

    @Override public Connection getConnection(String user, String password) throws SQLException {
        return getConnection();
    }

    @Override public PrintWriter getLogWriter() {
        return null;
    }

    @Override public void setLogWriter(PrintWriter out) {
    }

    @Override public void setLoginTimeout(int seconds) {
    }

    @Override public int getLoginTimeout() {
        return 0;
    }

    @Override public Logger getParentLogger() {
        return Logger.getLogger("test");
    }

    @Override public <T> T unwrap(Class<T> type) throws SQLException {
        throw new SQLException("nothing to unwrap");
    }

    @Override public boolean isWrapperFor(Class<?> type) {
        return false;
    }
}
