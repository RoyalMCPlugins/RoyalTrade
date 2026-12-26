package com.mystipixel.royaltrade.data;

import org.bukkit.inventory.ItemStack;

import java.util.logging.Logger;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

/** Item stacks without a running server: a name and an amount, kept in the file as {@code name*amount}. */
public final class FakeItems {

    private FakeItems() {
    }

    public static ItemStack stack(String name, int amount) {
        ItemStack stack = mock(ItemStack.class, withSettings().name(name).stubOnly());
        int[] now = {amount};
        when(stack.getAmount()).thenAnswer(call -> now[0]);
        doAnswer(call -> now[0] = call.getArgument(0)).when(stack).setAmount(anyInt());
        when(stack.isSimilar(any())).thenAnswer(call -> name.equals(String.valueOf(call.getArgument(0, Object.class))));
        when(stack.clone()).thenAnswer(call -> stack(name, now[0]));
        return stack;
    }

    static final Escrow.Codec CODEC = new Escrow.Codec() {
        @Override
        public Object write(ItemStack stack) {
            return stack + "*" + stack.getAmount();
        }

        @Override
        public ItemStack read(Object stored) {
            String[] parts = String.valueOf(stored).split("\\*");
            return parts.length == 2 ? stack(parts[0], Integer.parseInt(parts[1])) : null;
        }
    };

    /** An escrow on a disk that the test controls. */
    public static Escrow escrow(java.nio.file.Path folder, SavedNotes notes, FakeDisk disk) {
        return escrow(folder, notes, disk, System::currentTimeMillis);
    }

    public static Escrow escrow(java.nio.file.Path folder, SavedNotes notes, FakeDisk disk,
                                java.util.function.LongSupplier clock) {
        return new Escrow(folder.toFile(), Logger.getLogger("test"), Runnable::run, notes, CODEC, disk, clock);
    }

    /** Lands writes when told to, or when someone waits for them. */
    public static final class FakeDisk implements Escrow.Disk {
        public final java.util.List<String> snapshots = new java.util.ArrayList<>();
        private final java.util.TreeMap<Long, java.util.List<Runnable>> waiting = new java.util.TreeMap<>();
        private long durable;

        public void land(long upTo) {
            durable = Math.max(durable, Math.min(upTo, snapshots.size()));
            while (!waiting.isEmpty() && waiting.firstKey() <= durable) {
                waiting.pollFirstEntry().getValue().forEach(Runnable::run);
            }
        }

        @Override
        public long submit(String snapshot) {
            snapshots.add(snapshot);
            return snapshots.size();
        }

        @Override
        public long requested() {
            return snapshots.size();
        }

        @Override
        public long durable() {
            return durable;
        }

        @Override
        public void whenDurable(long seq, Runnable task) {
            if (durable >= seq) {
                task.run();
            } else {
                waiting.computeIfAbsent(seq, k -> new java.util.ArrayList<>()).add(task);
            }
        }

        @Override
        public void await(long seq, long timeoutMillis) {
            land(seq);
        }

        @Override
        public void close(long timeoutMillis) {
            land(snapshots.size());
        }
    }
}
