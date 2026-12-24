package com.mystipixel.royaltrade.hooks;

import com.mystipixel.royalcommon.hooks.VaultEconomy;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EconomyHookTest {

    final VaultEconomy vault = mock(VaultEconomy.class);
    final EconomyHook economy = new EconomyHook(vault);
    final Player player = mock(Player.class);

    @Test
    void withoutAnEconomyCoinsAreRefusedAndNoCoinsAreFine() {
        assertFalse(economy.has(player, 5));
        assertFalse(economy.withdraw(player, 5));
        assertFalse(economy.deposit(player, 5));
        assertTrue(economy.has(player, 0));
        assertTrue(economy.withdraw(player, 0));
        verify(vault, never()).deposit(any(), anyDouble());
    }

    @Test
    void aRefundStillReachesAnEconomyThatHasGone() {
        when(vault.isReady()).thenReturn(true, false);
        when(vault.withdraw(player, 5)).thenReturn(true);
        when(vault.deposit(player, 5)).thenReturn(true);
        assertTrue(economy.withdraw(player, 5));
        assertTrue(economy.deposit(player, 5));
    }
}
