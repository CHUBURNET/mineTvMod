package org.chubur.mineTV.mixin;

import net.minecraft.world.entity.monster.EnderMan;
import net.minecraft.world.level.block.state.BlockState;
import org.chubur.mineTV.platform.fabric.server.ScreenProtection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Endermen cannot pick up screen blocks. The take-block goal removes the block and then puts it into the
 * enderman's hands without checking whether the removal worked. {@code LevelMixin} refuses the removal and
 * remembers it; this mixin then refuses the matching pickup, so the block is not duplicated. It hooks the
 * public {@link EnderMan#setCarriedBlock}, not the goal, whose internal class name changes between versions.
 */
@Mixin(EnderMan.class)
public abstract class EnderManMixin {

    @Inject(method = "setCarriedBlock", at = @At("HEAD"), cancellable = true)
    private void minetv$noScreenBlocks(BlockState state, CallbackInfo ci) {
        EnderMan self = (EnderMan) (Object) this;
        if (state != null && ScreenProtection.pickupOfRefusedBlock(self.level(), self.blockPosition(),
                state.getBlock())) {
            ci.cancel();
        }
    }
}
