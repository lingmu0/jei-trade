package net.xuwu.jei_trade.mixin;

import net.minecraft.world.entity.npc.Villager;
import net.minecraft.world.entity.npc.VillagerTrades.ItemListing;
import net.xuwu.jei_trade.TradePreview;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

import java.util.Arrays;

// Read the candidate array after other mixins have changed its assignment.
@Mixin(value = Villager.class, priority = 900)
abstract class VillagerPreviewMixin {
    @ModifyVariable(method = "updateTrades", at = @At(value = "LOAD", ordinal = 0), ordinal = 0, require = 0)
    private ItemListing[] jeiTrade$capturePool0(ItemListing[] candidates) {
        if (candidates != null && TradePreview.isSampling()) {
            TradePreview.capture((Villager) (Object) this, Arrays.asList(candidates));
        }
        return candidates;
    }
}
