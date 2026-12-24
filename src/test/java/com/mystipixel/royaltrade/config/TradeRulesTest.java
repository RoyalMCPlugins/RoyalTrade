package com.mystipixel.royaltrade.config;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.io.File;

import static org.junit.jupiter.api.Assertions.*;

class TradeRulesTest {
    @Test void everythingIsOffInTheShippedConfig() {
        var shipped = YamlConfiguration.loadConfiguration(new File("src/main/resources/config.yml"));
        assertTrue(shipped.contains("coin-tax-percent"));
        assertEquals(new TradeRules(0, 0, 0, false, false, false), TradeRules.from(shipped));
    }
    @Test void valuesOutOfRangeAreMadeSafe() {
        var config = new YamlConfiguration();
        config.set("max-coins-per-trade", -5);
        config.set("max-coins-young-account", Double.NaN);
        config.set("coin-tax-percent", 250);
        assertEquals(new TradeRules(0, 0, 100, false, false, false), TradeRules.from(config));
    }
    @Test void theYoungAccountLimitOnlyEverLowersTheLimit() {
        assertEquals(100, new TradeRules(100, 10, 0, false, false, false).coinLimit(false));
        assertEquals(10, new TradeRules(100, 10, 0, false, false, false).coinLimit(true));
        assertEquals(100, new TradeRules(100, 500, 0, false, false, false).coinLimit(true));
        assertEquals(10, new TradeRules(0, 10, 0, false, false, false).coinLimit(true));
        assertEquals(100, new TradeRules(100, 0, 0, false, false, false).coinLimit(true));
    }
}
