package org.chubur.mineTV.mixin;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.chubur.mineTV.platform.fabric.server.ScreenProtection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Screen blocks made of sand, gravel, concrete powder, ... do not fall (plugin: {@code EntityChangeBlockEvent}
 * of the falling block). Cancelled before the falling entity is spawned, so nothing is duplicated.
 */
@Mixin(FallingBlock.class)
public abstract class FallingBlockMixin {

    @Inject(method = "tick", at = @At("HEAD"), cancellable = true)
    private void minetv$screensDoNotFall(BlockState state, ServerLevel level, BlockPos pos, RandomSource random,
                                         CallbackInfo ci) {
        if (ScreenProtection.isProtected(level, pos)) {
            ci.cancel();
        }
    }
}
