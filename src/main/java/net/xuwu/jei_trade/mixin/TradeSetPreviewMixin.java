package net.xuwu.jei_trade.mixin;

import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.world.entity.npc.villager.AbstractVillager;
import net.minecraft.world.item.trading.VillagerTrade;
import net.xuwu.jei_trade.TradePreview;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArgs;
import org.spongepowered.asm.mixin.injection.invoke.arg.Args;

@Mixin(AbstractVillager.class)
abstract class TradeSetPreviewMixin {
    // The invocation arguments already contain changes made to TradeSet#getTrades by other mods.
    @ModifyArgs(method = "addOffersFromTradeSet", at = {
            @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/npc/villager/AbstractVillager;addOffersFromItemListings(Lnet/minecraft/world/level/storage/loot/LootContext;Lnet/minecraft/world/item/trading/MerchantOffers;Lnet/minecraft/core/HolderSet;I)V"),
            @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/npc/villager/AbstractVillager;addOffersFromItemListingsWithoutDuplicates(Lnet/minecraft/world/level/storage/loot/LootContext;Lnet/minecraft/world/item/trading/MerchantOffers;Lnet/minecraft/core/HolderSet;I)V")
    })
    private void jeiTrade$captureCandidates(Args args) {
        if (!TradePreview.isSampling()) return;
        HolderSet<VillagerTrade> trades = args.get(2);
        if ((int) args.get(3) > 0 && TradePreview.capture((AbstractVillager) (Object) this,
                () -> trades.stream().map(Holder::value).iterator())) {
            args.set(3, 0);
        }
    }
}
