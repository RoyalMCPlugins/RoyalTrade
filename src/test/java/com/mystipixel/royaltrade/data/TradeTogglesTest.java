package com.mystipixel.royaltrade.data;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;
import static org.junit.jupiter.api.Assertions.*;

class TradeTogglesTest {
    @TempDir Path folder;

    @Test void togglesSurviveARestartAndLeaveNoTempFiles() throws Exception {
        UUID player = UUID.randomUUID();
        TradeToggles toggles = new TradeToggles(folder.toFile(), Logger.getLogger("test"));
        assertTrue(toggles.toggle(player));
        assertFalse(toggles.toggle(player));
        assertTrue(toggles.toggle(player));
        toggles.close();
        assertTrue(new TradeToggles(folder.toFile(), Logger.getLogger("test")).isBlocking(player));
        try (var files = Files.list(folder)) {
            assertEquals(1, files.count());
        }
    }
    @Test void aChoiceTheDatabaseHasNotHeardIsToldAfterARestart() {
        UUID ann = UUID.randomUUID();
        TradeToggles toggles = new TradeToggles(folder.toFile(), Logger.getLogger("test"));
        toggles.share();
        toggles.toggle(ann);
        toggles.close();
        toggles = new TradeToggles(folder.toFile(), Logger.getLogger("test"));
        assertEquals(Map.of(ann, true), toggles.changed());
        toggles.shared(toggles.changed(), Map.of(ann, true));
        toggles.close();
        assertEquals(Map.of(), new TradeToggles(folder.toFile(), Logger.getLogger("test")).changed());
    }
    @Test void aNewerChoiceMadeHereIsNotOverwrittenByTheSharedOne() {
        UUID ann = UUID.randomUUID(), bob = UUID.randomUUID();
        TradeToggles toggles = new TradeToggles(folder.toFile(), Logger.getLogger("test"));
        toggles.share();
        toggles.toggle(ann);
        Map<UUID, Boolean> told = toggles.changed();
        assertEquals(Map.of(ann, true), told);
        toggles.toggle(ann);                                  // while the database is being told
        toggles.shared(told, Map.of(ann, true, bob, true));
        assertFalse(toggles.isBlocking(ann));
        assertTrue(toggles.isBlocking(bob));
        told = toggles.changed();
        assertEquals(Map.of(ann, false), told);
        toggles.shared(told, Map.of(ann, false, bob, false));
        assertEquals(Map.of(), toggles.changed());
        assertFalse(toggles.isBlocking(bob));
        toggles.close();
    }
}
