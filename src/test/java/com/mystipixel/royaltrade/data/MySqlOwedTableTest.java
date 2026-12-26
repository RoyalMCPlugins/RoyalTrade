package com.mystipixel.royaltrade.data;

import com.mystipixel.royalcommon.storage.TxRunner;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.util.List;
import java.util.Set;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The same on MySQL, when ROYALTRADE_TEST_MYSQL_URL points to an empty database (user root, no password). */
class MySqlOwedTableTest extends OwedTableTest {

    @Override
    protected HikariDataSource open() {
        String url = System.getenv("ROYALTRADE_TEST_MYSQL_URL");
        Assumptions.assumeTrue(url != null, "no MySQL to test on");
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername("root");
        config.setPassword("");
        config.setMaximumPoolSize(4);
        return new HikariDataSource(config);
    }

    // between looking for the item and claiming it, another server moves it to another owner
    @Test
    void aClaimGoesToTheOwnerTheItemHasByThen() throws Exception {
        first.send(new OwedTable.Row("x", ann, apple, new byte[]{1}, 5));
        first.settle(List.of("x"));
        boolean[] done = {false};
        DataSource slow = proxy(DataSource.class, source, (result, name, arguments) ->
                !(result instanceof Connection connection) ? result : proxy(Connection.class, connection, (made, called, sql) -> {
                    if (called.equals("prepareStatement") && !done[0] && sql[0].toString().contains("= 'claimed', server")) {
                        done[0] = true;
                        first.move(new Escrow.Move("m", 10, ann, apple, bob, lime));
                    }
                    return made;
                }));
        OwedTable by = new OwedTable(new TxRunner(slow), "two", Logger.getLogger("OwedTableTest"));
        OwedTable.Row claimed = by.claim(List.of(new OwedTable.Wanted(ann, apple)), Set.of(), 100).claimed().getFirst();
        assertTrue(done[0]);
        assertEquals(bob, claimed.player());
        assertEquals(lime, claimed.profile());
    }

    private interface After {
        Object call(Object result, String method, Object[] arguments) throws Throwable;
    }

    private static <T> T proxy(Class<T> type, T real, After after) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (self, method, arguments) -> {
            try {
                return after.call(method.invoke(real, arguments), method.getName(), arguments);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        }));
    }
}
