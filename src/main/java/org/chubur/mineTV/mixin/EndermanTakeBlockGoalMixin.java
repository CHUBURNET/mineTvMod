package org.chubur.mineTV.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.monster.EnderMan;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import org.chubur.mineTV.platform.fabric.server.ScreenProtection;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Endermen cannot pick up screen blocks. The goal ignores the result of {@code removeBlock} and would
 * duplicate the block into the enderman's hands, so the "holdable" check itself answers {@code false}.
 */
@Mixin(targets = "net.minecraft.world.entity.monster.EnderMan$EndermanTakeBlockGoal")
public abstract class EndermanTakeBlockGoalMixin {

    @Shadow
    @Final
    private EnderMan enderman;

    @WrapOperation(method = "tick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/block/state/BlockState;is(Lnet/minecraft/tags/TagKey;)Z"))
    private boolean minetv$notScreens(BlockState state, TagKey<Block> tag, Operation<Boolean> original,
                                      @Local BlockPos pos) {
        if (ScreenProtection.isProtected(enderman.level(), pos)) {
            return false;
        }
        return original.call(state, tag);
    }
}
