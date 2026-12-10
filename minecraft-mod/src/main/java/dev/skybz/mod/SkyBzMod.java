package dev.skybz.mod;

import dev.skybz.shared.BuildInfo;
import net.fabricmc.api.ClientModInitializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Fabric entry point. Everything that does not need Minecraft lives in mod-core. */
public final class SkyBzMod implements ClientModInitializer {
    private static final Logger LOG = LoggerFactory.getLogger("SkyBz");

    @Override
    public void onInitializeClient() {
        LOG.info("SkyBz {} (protocol {}) loaded", BuildInfo.VERSION, BuildInfo.PROTOCOL_VERSION);
    }
}
