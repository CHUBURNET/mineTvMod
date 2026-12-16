package org.chubur.mineTV.mixin;

import com.mojang.brigadier.ParseResults;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import org.chubur.mineTV.platform.fabric.server.ScreenProtection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Commands ({@code /setblock}, {@code /fill}, ...) may change screen blocks, as on Paper. */
@Mixin(Commands.class)
public abstract class CommandsMixin {

    @Inject(method = "performCommand", at = @At("HEAD"))
    private void minetv$enter(ParseResults<CommandSourceStack> command, String commandString, CallbackInfo ci) {
        ScreenProtection.enterCommand();
    }

    @Inject(method = "performCommand", at = @At("RETURN"))
    private void minetv$exit(ParseResults<CommandSourceStack> command, String commandString, CallbackInfo ci) {
        ScreenProtection.exitCommand();
    }
}
