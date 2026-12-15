package com.dclip.addon.commands;

import com.dclip.addon.modules.dclip;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import meteordevelopment.meteorclient.commands.Command;
import meteordevelopment.meteorclient.systems.modules.Modules;
import net.minecraft.client.multiplayer.ClientSuggestionProvider;

public class uclipcommand extends Command {
    public uclipcommand() {
        super("uclip", "vclips you up through the ceiling until you reach a cave or open space above.");
    }

    @Override
    public void build(LiteralArgumentBuilder<ClientSuggestionProvider> builder) {
        builder.executes(context -> {
            dclip module = Modules.get().get(dclip.class);
            if (module != null) module.queue(true);

            return SINGLE_SUCCESS;
        });
    }
}
