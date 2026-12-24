package com.dclip.addon.commands;

import com.dclip.addon.modules.dclip;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import meteordevelopment.meteorclient.commands.Command;
import meteordevelopment.meteorclient.systems.modules.Modules;

public class dclipcommand extends Command {
    public dclipcommand() {
        super("dclip", "vclips you down through the floor until you reach a cave or open space below.");
    }

    // Raw on purpose: 26.3 uses ClientSuggestionProvider while 26.4 uses SuggestionContext.
    // The erased signature is the same, so this one class works on both versions.
    @Override
    @SuppressWarnings({"rawtypes", "unchecked"})
    public void build(LiteralArgumentBuilder builder) {
        builder.executes(context -> {
            dclip module = Modules.get().get(dclip.class);
            if (module != null) module.queue(false);

            return SINGLE_SUCCESS;
        });
    }
}
