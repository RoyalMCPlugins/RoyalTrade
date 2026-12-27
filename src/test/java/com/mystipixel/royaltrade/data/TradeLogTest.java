package com.mystipixel.royaltrade.data;

import org.bukkit.entity.Player;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.logging.Logger;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TradeLogTest {
    @TempDir Path folder;

    private static Player player(String name) {
        Player p = mock(Player.class);
        when(p.getUniqueId()).thenReturn(UUID.randomUUID());
        when(p.getName()).thenReturn(name);
        return p;
    }

    @Test void amountsUseAPointWhateverTheServerLocale() throws Exception {
        Locale previous = Locale.getDefault();
        Locale.setDefault(Locale.GERMANY);
        try {
            TradeLog log = new TradeLog(folder.toFile(), () -> false, Logger.getLogger("test"));
            log.record(UUID.randomUUID(), player("a"), null, player("b"), null, List.of(), List.of(), 1234.5, 0);
            log.close();
        } finally {
            Locale.setDefault(previous);
        }
        String line = Files.readString(folder.resolve("trades.log"));
        assertTrue(line.contains("gave [nothing] + 1234.50"), line);
        assertFalse(line.contains("1234,50"), line);
    }

    @Test void linesQueuedTogetherAreAllAppendedInOrder() throws Exception {
        TradeLog log = new TradeLog(folder.toFile(), () -> false, Logger.getLogger("test"));
        for (int i = 0; i < 50; i++) {
            log.record(UUID.randomUUID(), player("a" + i), null, player("b"), null, List.of(), List.of(), i, 0);
        }
        log.close();
        List<String> lines = Files.readAllLines(folder.resolve("trades.log"));
        assertEquals(50, lines.size());
        for (int i = 0; i < 50; i++) {
            assertTrue(lines.get(i).contains(" a" + i + "("), lines.get(i));
        }
    }

    @Test void theProfilesAreNamedWhereThereAreAny() throws Exception {
        TradeLog log = new TradeLog(folder.toFile(), () -> false, Logger.getLogger("test"));
        UUID profile = UUID.randomUUID();
        log.record(UUID.randomUUID(), player("a"), profile, player("b"), null, List.of(), List.of(), 0, 0);
        log.record(UUID.randomUUID(), player("a"), null, player("b"), null, List.of(), List.of(), 0, 0);
        log.close();
        List<String> lines = Files.readAllLines(folder.resolve("trades.log"));
        assertTrue(lines.get(0).endsWith("  profiles " + profile + " null"), lines.get(0));
        assertFalse(lines.get(1).contains("profiles"), lines.get(1));
    }

    @Test void aMonthlyLogHasTheMonthInItsName() throws Exception {
        TradeLog log = new TradeLog(folder.toFile(), () -> true, Logger.getLogger("test"));
        log.resolved(UUID.randomUUID(), "admin", "RETURN", "refunded by hand");
        log.close();
        try (var files = Files.list(folder)) {
            Path file = files.findFirst().orElseThrow();
            assertTrue(file.getFileName().toString().matches("trades-\\d{4}-\\d{2}\\.log"), file.toString());
            assertTrue(Files.readString(file).contains("resolved by admin: RETURN. refunded by hand"));
        }
    }
}
