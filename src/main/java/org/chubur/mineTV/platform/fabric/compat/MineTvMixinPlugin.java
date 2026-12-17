package org.chubur.mineTV.platform.fabric.compat;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

/**
 * Config plugin of {@code minetv.mixins.json}: applies every mixin and reports to {@link ProtectionHooks}
 * which of them really hooked into their target. It lives outside the mixin package, which Mixin reserves
 * for mixin classes.
 */
public final class MineTvMixinPlugin implements IMixinConfigPlugin {

    @Override
    public void onLoad(String mixinPackage) {
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        return true;
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {
    }

    @Override
    public List<String> getMixins() {
        return null;
    }

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
    }

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName,
                          IMixinInfo mixinInfo) {
        Set<String> handlers = new HashSet<>();
        for (MethodNode m : mixinInfo.getClassNode(0).methods) {
            if (m.name.startsWith(ProtectionHooks.HANDLER_PREFIX)) {
                handlers.add(m.name);
            }
        }
        Set<String> called = new HashSet<>();
        for (MethodNode m : targetClass.methods) {
            for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn instanceof MethodInsnNode call && call.owner.equals(targetClass.name)) {
                    called.add(call.name);
                }
            }
        }
        ProtectionHooks.applied(mixinInfo.getName(), handlers, called);
    }
}
