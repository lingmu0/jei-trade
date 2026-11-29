package net.xuwu.jei_trade.mixin;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.xuwu.jei_trade.TradePreview;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ServerLevel.class)
abstract class TradePreviewMapMixin {
    @Inject(method = "findNearestMapStructure", at = @At("HEAD"), cancellable = true)
    private void jeiTrade$skipStructureSearch(TagKey<Structure> tag, BlockPos origin, int radius,
                                              boolean createReference, CallbackInfoReturnable<BlockPos> callback) {
        if (TradePreview.isSampling()) callback.setReturnValue(null);
    }
}
