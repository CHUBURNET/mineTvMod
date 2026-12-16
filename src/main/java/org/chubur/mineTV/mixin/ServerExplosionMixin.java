package org.chubur.mineTV.mixin;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ServerExplosion;
import org.chubur.mineTV.platform.fabric.server.ScreenProtection;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

/** Explosions skip screen blocks (plugin: {@code EntityExplodeEvent} / {@code BlockExplodeEvent}). */
@Mixin(ServerExplosion.class)
public abstract class ServerExplosionMixin {

    @Shadow
    @Final
    private ServerLevel level;

    @ModifyReturnValue(method = "calculateExplodedPositions", at = @At("RETURN"))
    private List<BlockPos> minetv$skipScreens(List<BlockPos> positions) {
        List<BlockPos> kept = null;
        for (int i = 0; i < positions.size(); i++) {
            BlockPos pos = positions.get(i);
            if (ScreenProtection.isProtected(level, pos)) {
                if (kept == null) {
                    kept = new ArrayList<>(positions.subList(0, i));
                }
            } else if (kept != null) {
                kept.add(pos);
            }
        }
        return kept == null ? positions : kept;
    }
}
