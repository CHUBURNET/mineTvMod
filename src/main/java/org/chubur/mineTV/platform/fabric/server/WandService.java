package org.chubur.mineTV.platform.fabric.server;

import java.util.List;
import java.util.function.Supplier;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.component.ItemLore;
import org.chubur.mineTV.server.config.ServerConfig;

/**
 * Creates and recognises the selection wand. The plugin's PersistentDataContainer tag {@code minetv:wand}
 * becomes the byte {@code minetv:wand} in the item's {@code minecraft:custom_data}; the name and lore are
 * the same lang texts, stored as {@code custom_name} / {@code lore} like Paper's item meta.
 */
public final class WandService {

    /** Custom-data key of the wand tag. */
    public static final String TAG = "minetv:wand";

    private final Supplier<ServerConfig> config;
    private final Supplier<Localization> messages;

    /**
     * @param config   config supplier
     * @param messages messages supplier
     */
    public WandService(Supplier<ServerConfig> config, Supplier<Localization> messages) {
        this.config = config;
        this.messages = messages;
    }

    private Item material() {
        return BuiltInRegistries.ITEM.getValue(Identifier.parse(config.get().wandMaterial()));
    }

    /**
     * @param player the player who gets it: name and lore are in their client language
     * @return a new tagged wand
     */
    public ItemStack create(ServerPlayer player) {
        ItemStack item = new ItemStack(material());
        Messages m = messages.get().of(player);
        item.set(DataComponents.CUSTOM_NAME, m.get("wand.name"));
        item.set(DataComponents.LORE, new ItemLore(List.of(m.get("wand.lore1"), m.get("wand.lore2"),
                m.get("wand.lore3"))));
        CompoundTag tag = item.getOrDefault(DataComponents.CUSTOM_DATA, CustomData.EMPTY).copyTag();
        tag.putByte(TAG, (byte) 1);
        item.set(DataComponents.CUSTOM_DATA, CustomData.of(tag));
        return item;
    }

    /** @return whether the item acts as the wand under the current config */
    public boolean isWand(ItemStack item) {
        if (item == null || item.isEmpty() || item.getItem() != material()) {
            return false;
        }
        if (!config.get().wandRequireTag()) {
            return true;
        }
        return item.getOrDefault(DataComponents.CUSTOM_DATA, CustomData.EMPTY).copyTag().contains(TAG);
    }
}
