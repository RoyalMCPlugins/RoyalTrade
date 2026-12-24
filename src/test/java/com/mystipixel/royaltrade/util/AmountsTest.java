package com.mystipixel.royaltrade.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class AmountsTest {
    @Test void readsPlainAndShortenedAmounts() {
        assertEquals(1500, Amounts.parse("1,500"));
        assertEquals(1500, Amounts.parse("$1.5K"));
        assertEquals(2_000_000, Amounts.parse(" 2m "));
        assertEquals(1e9, Amounts.parse("1b"));
        assertEquals(0, Amounts.parse("0"));
    }
    @Test void refusesWhatIsNotAnAmount() {
        for (String typed : new String[]{"", "k", "abc", "-5", "-1k", "NaN", "Infinity", "1e308b", "1kk"}) {
            assertTrue(Double.isNaN(Amounts.parse(typed)), typed);
        }
    }
}
