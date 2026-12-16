package com.dclip.addon.commands;

import com.dclip.addon.modules.dclip;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import meteordevelopment.meteorclient.commands.Command;
import meteordevelopment.meteorclient.systems.modules.Modules;
import net.minecraft.client.multiplayer.ClientSuggestionProvider;

public class dclipcommand extends Command {
    public dclipcommand() {
        super("dclip", "vclips you down through the floor until you reach a cave or open space below.");
    }

    @Override
    public void build(LiteralArgumentBuilder<ClientSuggestionProvider> builder) {
        builder.executes(context -> {
            dclip module = Modules.get().get(dclip.class);
            if (module != null) module.queue(false);

            return SINGLE_SUCCESS;
        });
    }
}
