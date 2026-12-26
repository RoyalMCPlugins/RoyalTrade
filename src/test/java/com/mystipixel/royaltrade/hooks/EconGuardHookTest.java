package com.mystipixel.royaltrade.hooks;

import com.mystipixel.royalcommon.hooks.EconGuardReporter;
import com.mystipixel.royaltrade.data.TradeLog;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EconGuardHookTest {

    final EconGuardReporter guard = mock(EconGuardReporter.class);
    final EconGuardHook hook = new EconGuardHook(guard);
    final Player a = player("a");
    final Player b = player("b");
    static final UUID PROFILE = UUID.randomUUID();
    final List<ItemStack> diamond = List.of(mock(ItemStack.class));
    MockedStatic<TradeLog> texts;         // describing a real item needs a server

    private static Player player(String name) {
        Player player = mock(Player.class);
        when(player.getUniqueId()).thenReturn(UUID.randomUUID());
        when(player.getName()).thenReturn(name);
        return player;
    }

    @BeforeEach
    void present() {
        when(guard.isPresent()).thenReturn(true);
        texts = mockStatic(TradeLog.class);
        texts.when(() -> TradeLog.describe(List.of())).thenReturn("nothing");
        texts.when(() -> TradeLog.describe(diamond)).thenReturn("1x DIAMOND");
    }

    @AfterEach
    void close() {
        texts.close();
    }

    @Test
    void anEconGuardThatValuesItemsGetsOneReport() {
        when(guard.recordTrade(any(), any(), any(), any(), any(), anyDouble(), anyDouble(), any(), any(), any(), any(),
                any(), any(), any())).thenReturn(true);
        hook.trade(a, PROFILE, b, null, 5, 0, 0, 0, List.of(), diamond);
        verify(guard).recordTrade(a.getUniqueId(), "a", b.getUniqueId(), "b", "trade", 5, 0, List.of(), null,
                diamond, "1x DIAMOND", null, PROFILE.toString(), null);
        verify(guard, never()).recordItems(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(guard, never()).record(any(), any(), any(), any(), anyDouble(), anyBoolean(), anyDouble(), any(), any(),
                any(), any(), any(), any());
    }

    @Test
    void anEconGuardWithItemTransfersGetsItemsAndCoinsApart() {
        when(guard.recordItems(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(true);
        hook.trade(a, PROFILE, b, null, 5, 0, 0, 0, List.of(), diamond);
        verify(guard).recordItems(b.getUniqueId(), "b", a.getUniqueId(), "a", "trade", diamond, "1x DIAMOND", null, null,
                PROFILE.toString());
        verify(guard).record(eq(a.getUniqueId()), any(), any(), any(), eq(5.0), eq(false), anyDouble(), any(), any(),
                isNull(), any(), any(), any());
        verify(guard).record(eq(b.getUniqueId()), any(), any(), any(), eq(5.0), eq(true), anyDouble(), any(), any(),
                isNull(), any(), any(), any());
    }

    @Test
    void anOlderEconGuardGetsTheItemsInTheMoneyRow() {
        hook.trade(a, PROFILE, b, null, 0, 0, 0, 0, List.of(), diamond);
        verify(guard).record(eq(a.getUniqueId()), any(), any(), any(), eq(0.0), eq(true), anyDouble(), any(), any(),
                contains("got 1x DIAMOND"), any(), any(), any());
        verify(guard).record(eq(b.getUniqueId()), any(), any(), any(), eq(0.0), eq(true), anyDouble(), any(), any(),
                contains("gave 1x DIAMOND"), any(), any(), any());
    }

    @Test
    void theTaxIsMoneyPaidToTheServer() {
        when(guard.recordTrade(any(), any(), any(), any(), any(), anyDouble(), anyDouble(), any(), any(), any(), any(),
                any(), any(), any())).thenReturn(true);
        hook.trade(a, PROFILE, b, null, 95, 0, 5, 0, List.of(), diamond);
        verify(guard).recordTrade(any(), any(), any(), any(), any(), eq(95.0), eq(0.0), any(), any(), any(), any(), any(),
                any(), any());
        verify(guard).record(a.getUniqueId(), "a", "trade", "trade-tax", 5, false, Double.NaN, null, null, null, null,
                PROFILE.toString(), null);
        verify(guard, never()).record(eq(b.getUniqueId()), any(), any(), any(), anyDouble(), anyBoolean(), anyDouble(),
                any(), any(), any(), any(), any(), any());
    }
}
