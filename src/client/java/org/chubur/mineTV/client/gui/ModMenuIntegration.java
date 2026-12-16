package org.chubur.mineTV.client.gui;

import com.terraformersmc.modmenu.api.ConfigScreenFactory;
import com.terraformersmc.modmenu.api.ModMenuApi;

/**
 * Optional ModMenu integration (MOD_PROMPT §7): the "Configure" button opens {@link MineTvOptionsScreen}. Loaded
 * only through ModMenu's {@code modmenu} entrypoint, so MineTV runs without ModMenu installed.
 */
public final class ModMenuIntegration implements ModMenuApi {

    @Override
    public ConfigScreenFactory<?> getModConfigScreenFactory() {
        return MineTvOptionsScreen::new;
    }
}
