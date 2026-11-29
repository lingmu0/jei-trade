package net.xuwu.jei_trade;

import net.minecraft.world.entity.npc.villager.AbstractVillager;
import net.minecraft.world.item.trading.VillagerTrade;

import java.util.function.Consumer;
import java.util.function.Supplier;

/** Scopes the preview hooks to one temporary merchant, on the sampling thread. */
public final class TradePreview {
    private static final ThreadLocal<Probe> ACTIVE = new ThreadLocal<>();

    private TradePreview() {}

    static <T> T sample(AbstractVillager merchant, Consumer<VillagerTrade> candidates, Supplier<T> action) {
        Probe previous = ACTIVE.get();
        ACTIVE.set(new Probe(merchant, candidates));
        try {
            return action.get();
        } finally {
            if (previous == null) ACTIVE.remove();
            else ACTIVE.set(previous);
        }
    }

    public static boolean isSampling() {
        return ACTIVE.get() != null;
    }

    public static boolean capture(AbstractVillager merchant, Iterable<VillagerTrade> candidates) {
        Probe probe = ACTIVE.get();
        if (probe == null || probe.merchant != merchant || probe.candidates == null) return false;
        for (VillagerTrade candidate : candidates) {
            if (candidate != null) probe.candidates.accept(candidate);
        }
        return true;
    }

    private record Probe(AbstractVillager merchant, Consumer<VillagerTrade> candidates) {}
}
