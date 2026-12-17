package org.chubur.mineTV.mixin;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import org.chubur.mineTV.platform.fabric.server.ScreenProtection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Last line of protection: no world mechanic may replace a screen block with another block type (fire,
 * fading, mob griefing, ...) or destroy it (with drops). State changes of the same block are allowed.
 * Both methods report "nothing changed", which every vanilla caller handles without side effects.
 */
@Mixin(Level.class)
public abstract class LevelMixin {

    @Inject(method = "setBlock(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;II)Z",
            at = @At("HEAD"), cancellable = true)
    private void minetv$protectSetBlock(BlockPos pos, BlockState state, int flags, int limit,
                                       CallbackInfoReturnable<Boolean> cir) {
        Level self = (Level) (Object) this;
        if (ScreenProtection.isProtected(self, pos)) {
            BlockState current = self.getBlockState(pos);
            if (!current.is(state.getBlock())) {
                ScreenProtection.refused(self, pos, current.getBlock());
                cir.setReturnValue(false);
            }
        }
    }

    @Inject(method = "destroyBlock(Lnet/minecraft/core/BlockPos;ZLnet/minecraft/world/entity/Entity;I)Z",
            at = @At("HEAD"), cancellable = true)
    private void minetv$protectDestroy(BlockPos pos, boolean drop, Entity breaker, int limit,
                                       CallbackInfoReturnable<Boolean> cir) {
        if (ScreenProtection.isProtected((Level) (Object) this, pos)) {
            cir.setReturnValue(false);
        }
    }
}
