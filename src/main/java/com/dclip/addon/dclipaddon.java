package com.dclip.addon;

import com.dclip.addon.commands.dclipcommand;
import com.dclip.addon.commands.uclipcommand;
import com.dclip.addon.modules.dclip;
import com.mojang.logging.LogUtils;
import meteordevelopment.meteorclient.addons.MeteorAddon;
import meteordevelopment.meteorclient.commands.Commands;
import meteordevelopment.meteorclient.systems.modules.Modules;
import org.slf4j.Logger;

public class dclipaddon extends MeteorAddon {
    public static final Logger LOG = LogUtils.getLogger();

    @Override
    public void onInitialize() {
        LOG.info("initializing dclip");

        // module
        Modules.get().add(new dclip());

        // commands
        Commands.add(new dclipcommand());
        Commands.add(new uclipcommand());
    }

    @Override
    public String getPackage() {
        return "com.dclip.addon";
    }
}
