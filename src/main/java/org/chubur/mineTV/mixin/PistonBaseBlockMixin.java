package org.chubur.mineTV.mixin;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.piston.PistonBaseBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.chubur.mineTV.platform.fabric.server.ScreenProtection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Pistons treat screen blocks as immovable (plugin: piston extend / retract events). */
@Mixin(PistonBaseBlock.class)
public abstract class PistonBaseBlockMixin {

    @Inject(method = "isPushable", at = @At("HEAD"), cancellable = true)
    private static void minetv$screensImmovable(BlockState state, Level level, BlockPos pos, Direction direction,
                                                boolean allowDestroyable, Direction connectionDirection,
                                                CallbackInfoReturnable<Boolean> cir) {
        if (ScreenProtection.isProtected(level, pos)) {
            cir.setReturnValue(false);
        }
    }
}
