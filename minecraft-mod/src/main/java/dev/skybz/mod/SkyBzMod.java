package dev.skybz.mod;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import dev.skybz.client.ClientContext;
import dev.skybz.client.Commands;
import dev.skybz.client.ui.Hud;
import dev.skybz.client.ui.SkyBzUi;
import dev.skybz.shared.BuildInfo;
import java.util.List;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Fabric entry point: registration glue only; behaviour lives in mod-core.
 *
 * <p>This version only shows the backend's state and sends its commands (start, pause, stop, kill) to the backend
 * over HTTP. It sends nothing to the Minecraft server and never clicks in menus.
 */
public final class SkyBzMod implements ClientModInitializer {
    private static final Logger LOG = LoggerFactory.getLogger("SkyBz");
    private static final KeyMapping.Category CATEGORY = KeyMapping.Category.register(Identifier.fromNamespaceAndPath("skybz", "skybz"));

    private ClientContext ctx;
    private SkyBzUi ui;
    private Hud hud;
    private final McCanvas hudCanvas = new McCanvas();
    /** A page to open on the next tick (commands run while the chat screen is still closing). */
    private volatile String pendingPage;

    @Override
    public void onInitializeClient() {
        ctx = new ClientContext(FabricLoader.getInstance().getConfigDir().resolve("skybz"), McCompat::playerName);
        ui = new SkyBzUi(ctx);
        hud = new Hud(ctx);

        KeyMapping open = KeyMappingHelper.registerKeyMapping(
                new KeyMapping("key.skybz.open", InputConstants.Type.KEYBOARD, InputConstants.KEY_RCONTROL, CATEGORY));
        KeyMapping overlay = KeyMappingHelper.registerKeyMapping(
                new KeyMapping("key.skybz.overlay", InputConstants.Type.KEYBOARD, InputConstants.UNKNOWN.getValue(), CATEGORY));

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            long now = System.currentTimeMillis();
            ctx.tick(now);
            while (open.consumeClick()) {
                openScreen(null);
            }
            while (overlay.consumeClick()) {
                ctx.config.hudEnabled = !ctx.config.hudEnabled;
                ctx.save();
            }
            String line;
            while ((line = ctx.chat.poll()) != null) {
                if (client.player != null) {
                    client.player.sendSystemMessage(McCompat.chatMessage(line));
                }
            }
            if (pendingPage != null) {
                String page = pendingPage;
                pendingPage = null;
                openScreen(page.isEmpty() ? null : page);
            }
        });

        HudElementRegistry.attachElementAfter(VanillaHudElements.CHAT, Identifier.fromNamespaceAndPath("skybz", "overlay"),
                (graphics, deltaTracker) -> {
                    if (SkyBzScreen.isOpen()) {
                        return;
                    }
                    Minecraft mc = Minecraft.getInstance();
                    try {
                        hud.render(hudCanvas.begin(graphics, mc.font, graphics.guiWidth(), graphics.guiHeight()), System.currentTimeMillis());
                    } catch (RuntimeException e) {
                        LOG.debug("HUD render failed: {}", e.toString());
                    } finally {
                        hudCanvas.end();
                    }
                });

        Commands commands = new Commands(ctx);
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, buildContext) -> {
            var root = ClientCommands.literal("skybz").executes(c -> {
                pendingPage = "";
                return 1;
            });
            for (String sub : List.of("help", "status", "start", "pause", "stop", "resetkill")) {
                root.then(ClientCommands.literal(sub).executes(c -> run(c, commands, sub, null)));
            }
            for (String sub : List.of("kill", "token", "url", "hud")) {
                root.then(ClientCommands.literal(sub)
                        .executes(c -> run(c, commands, sub, null))
                        .then(ClientCommands.argument("value", StringArgumentType.greedyString())
                                .executes(c -> run(c, commands, sub, StringArgumentType.getString(c, "value")))));
            }
            for (String page : List.of("orders", "flips", "activity", "settings")) {
                root.then(ClientCommands.literal(page).executes(c -> {
                    pendingPage = page;
                    return 1;
                }));
            }
            dispatcher.register(root);
        });

        ClientLifecycleEvents.CLIENT_STARTED.register(client -> ctx.start());
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> ctx.shutdown());
        LOG.info("SkyBz {} (protocol {}) loaded; backend {}", BuildInfo.VERSION, BuildInfo.PROTOCOL_VERSION, ctx.config.backendUrl);
    }

    private static int run(CommandContext<FabricClientCommandSource> c, Commands commands, String sub, String arg) {
        for (String line : commands.run(sub, arg)) {
            c.getSource().sendFeedback(McCompat.chatMessage(line));
        }
        return 1;
    }

    private void openScreen(String page) {
        ui.open(page);
        McCompat.setScreen(new SkyBzScreen(ui));
    }
}
