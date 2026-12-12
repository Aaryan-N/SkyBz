package dev.skybz.mod;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import dev.skybz.client.ClientContext;
import dev.skybz.client.Commands;
import dev.skybz.client.Hotkeys;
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
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenKeyboardEvents;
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
 * <p>Shows the backend's state and sends its commands (start, pause, stop, kill) over HTTP. The in-game executor
 * (live trading) is off at every start; switched on with {@code /skybz exec assist|auto confirm}, it carries out the
 * backend's orders in the Bazaar menus. The stop key (F10 by default, also inside menus) switches it off at once.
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
        KeyMapping stop = KeyMappingHelper.registerKeyMapping(
                new KeyMapping("key.skybz.exec_stop", InputConstants.Type.KEYBOARD, InputConstants.KEY_F10, CATEGORY));
        // The rest: some bound by default (F7-F9 and O are unused by vanilla and SkyBlock), the others for the player to set.
        java.util.Map<Hotkeys.Action, KeyMapping> keys = new java.util.EnumMap<>(Hotkeys.Action.class);
        for (Hotkeys.Action a : Hotkeys.Action.values()) {
            if (a == Hotkeys.Action.EXEC_STOP) {
                continue;
            }
            int def = switch (a) {
                case TRADING_TOGGLE -> InputConstants.KEY_F7;
                case EXEC_ASSIST -> InputConstants.KEY_F8;
                case EXEC_AUTO -> InputConstants.KEY_F9;
                case OPEN_ORDERS -> InputConstants.KEY_O;
                default -> InputConstants.UNKNOWN.getValue();
            };
            keys.put(a, KeyMappingHelper.registerKeyMapping(new KeyMapping("key.skybz." + a.name().toLowerCase(java.util.Locale.ROOT),
                    InputConstants.Type.KEYBOARD, def, CATEGORY)));
        }

        McGamePort port = new McGamePort();
        ctx.attachExecutor(port, BuildInfo.VERSION);
        ctx.gameCommand = port::sendCommand;
        ctx.openUrl = url -> Minecraft.getInstance().execute(() -> {
            try {
                // The game's own "open this link?" prompt, which returns to the menu afterwards.
                net.minecraft.client.gui.screens.ConfirmLinkScreen.confirmLinkNow(McCompat.currentScreen(), java.net.URI.create(url));
            } catch (RuntimeException e) {
                LOG.warn("Could not open {}: {}", url, e.toString());
            }
        });
        guard = new dev.skybz.client.exec.SessionGuard(ctx.executor, () -> ctx.config, ctx.chat::add, new GuardGame(port));
        ctx.guard = guard;
        // SkyCoord (if installed) gets the context now; nothing changes without it.
        SkyCoordBridge.ctx = ctx;
        SkyCoordBridge.wire();
        Hotkeys hotkeys = new Hotkeys(ctx, port::sendCommand);
        new BazaarScreens(ctx).register();
        // Key mappings don't fire while a menu is open, and the executor works in menus: catch the executor keys there
        // too (never while typing in a text box or a sign).
        ScreenEvents.AFTER_INIT.register((client, screen, w, h) -> ScreenKeyboardEvents.beforeKeyPress(screen).register((s, event) -> {
            // The player's own key press in a screen: whatever follows is theirs, not a staff check.
            port.screenInput = true;
            if (ctx.dormant) {
                return;
            }
            if (stop.matches(event)) {
                stopExecutor();
                return;
            }
            if (!(s instanceof net.minecraft.client.gui.screens.inventory.AbstractContainerScreen<?>)) {
                return;
            }
            for (Hotkeys.Action a : new Hotkeys.Action[] {Hotkeys.Action.EXEC_ASSIST, Hotkeys.Action.EXEC_AUTO, Hotkeys.Action.KILL,
                    Hotkeys.Action.TRADING_TOGGLE, Hotkeys.Action.PICKUP_STASH}) {
                KeyMapping k = keys.get(a);
                if (k != null && !k.isUnbound() && k.matches(event)) {
                    if (a == Hotkeys.Action.PICKUP_STASH) {
                        // Bazaar Utils' stash helper: close the menu, then pick the stash up.
                        Minecraft.getInstance().execute(() -> McCompat.setScreen(null));
                    }
                    hotkeys.press(a, System.currentTimeMillis());
                }
            }
        }));
        // Every server line goes to the guard, the executor and the order watch, including lines the chat cleanup hides.
        ClientReceiveMessageEvents.ALLOW_GAME.register((message, actionBar) -> actionBar || ctx.dormant
                || !dev.skybz.client.bazaar.ChatFilter.hide(message.getString(), ctx.config.chatHideBazaarProgress, ctx.config.chatHideStashReminders));
        ClientReceiveMessageEvents.GAME.register((message, actionBar) -> onServerLine(message.getString(), actionBar));
        ClientReceiveMessageEvents.GAME_CANCELED.register((message, actionBar) -> onServerLine(message.getString(), actionBar));

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            long now = System.currentTimeMillis();
            ctx.tick(now);
            try {
                ctx.sidebar = McCompat.sidebar();
            } catch (RuntimeException e) {
                ctx.sidebar = null;
            }
            while (stop.consumeClick()) {
                stopExecutor();
            }
            // Asleep under SkyCoord: the executor stays off whatever asks for it.
            if (ctx.dormant && ctx.executor.mode() != dev.skybz.client.exec.BazaarExecutor.Mode.OFF) {
                ctx.executor.setMode(dev.skybz.client.exec.BazaarExecutor.Mode.OFF);
            }
            try {
                // Before the executor acts this tick: a staff check stops everything first.
                guard.tick(now);
                ctx.executor.tick(now);
            } catch (RuntimeException e) {
                LOG.error("Executor failed; switching it off", e);
                ctx.executor.setMode(dev.skybz.client.exec.BazaarExecutor.Mode.OFF);
            }
            while (open.consumeClick()) {
                openScreen(null);
            }
            for (var e : keys.entrySet()) {
                while (e.getValue().consumeClick()) {
                    hotkeys.press(e.getKey(), now);
                }
            }
            String sound;
            while ((sound = ctx.sounds.poll()) != null) {
                if (ctx.soundsOn()) {
                    playSound(sound);
                }
            }
            long pings = ctx.executor.assistPings.get();
            if (pings != assistPingsSeen) {
                assistPingsSeen = pings;
                if (ctx.config.execAssistSound && ctx.soundsOn()) {
                    playSound("assist");
                }
            }
            String line;
            while ((line = ctx.chat.poll()) != null) {
                if (client.player != null && !ctx.dormant) {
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
                    if (SkyBzScreen.isOpen() || ctx.dormant) {
                        return;
                    }
                    Minecraft mc = Minecraft.getInstance();
                    try {
                        hud.render(hudCanvas.begin(graphics, mc.font, graphics.guiWidth(), graphics.guiHeight()), System.currentTimeMillis(),
                                McCompat.menuOpen());
                    } catch (RuntimeException e) {
                        LOG.debug("HUD render failed: {}", e.toString());
                    } finally {
                        hudCanvas.end();
                    }
                });

        // The split dock can stand in for the scoreboard; the game's own then stays hidden (back as soon as the dock
        // steps aside for a menu, or the option is off).
        HudElementRegistry.replaceElement(VanillaHudElements.SCOREBOARD, vanilla -> (graphics, deltaTracker) -> {
            if (ctx.dormant || SkyBzScreen.isOpen() || McCompat.menuOpen() || !hud.replacesScoreboard()) {
                vanilla.extractRenderState(graphics, deltaTracker);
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
            for (String sub : List.of("kill", "token", "url", "hud", "exec")) {
                root.then(ClientCommands.literal(sub)
                        .executes(c -> run(c, commands, sub, null))
                        .then(ClientCommands.argument("value", StringArgumentType.greedyString())
                                .executes(c -> run(c, commands, sub, StringArgumentType.getString(c, "value")))));
            }
            for (String page : List.of("orders", "positions", "flips", "market", "watchlist", "myorders", "alerts", "activity", "executor", "limits",
                    "safety", "strategy", "hud", "menus", "chat", "settings")) {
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

    private void onServerLine(String text, boolean actionBar) {
        if (actionBar) {
            return;
        }
        try {
            guard.onChat(dev.skybz.client.exec.BazaarText.clean(text), System.currentTimeMillis());
        } catch (RuntimeException e) {
            LOG.warn("Guard failed on a chat message", e);
        }
        if (ctx.executor != null) {
            ctx.executor.onChat(text);
        }
        ctx.onChat(text, System.currentTimeMillis());
    }

    private long assistPingsSeen;
    private dev.skybz.client.exec.SessionGuard guard;
    /** The server logged out of for a break, to come back to. */
    private net.minecraft.client.multiplayer.ServerData restServer;

    /** The game side of the guard: copied from SkyFlip AutoBuy's mod (logging out and back in, warps, the alarm). */
    private final class GuardGame implements dev.skybz.client.exec.SessionGuard.Game {
        private final McGamePort port;

        GuardGame(McGamePort port) {
            this.port = port;
        }

        @Override
        public boolean ready() {
            return port.ready();
        }

        @Override
        public boolean inSkyBlock() {
            return port.onSkyBlock();
        }

        @Override
        public boolean onIsland() {
            return port.onPrivateIsland();
        }

        @Override
        public boolean userInput() {
            return port.userInput();
        }

        @Override
        public dev.skybz.client.exec.StaffCheck.Snapshot snapshot(boolean acting) {
            return port.staffSnapshot(acting);
        }

        @Override
        public void command(String command) {
            port.sendCommand(command);
        }

        @Override
        public void disconnect(String why) {
            Minecraft client = Minecraft.getInstance();
            restServer = client.getCurrentServer();
            if (restServer == null || client.isLocalServer()) {
                guard.rest().cancel("NOT ON A SERVER");
                return;
            }
            client.schedule(() -> {
                if (client.level != null) {
                    client.disconnectFromWorld(net.minecraft.network.chat.Component.literal(why));
                }
            });
        }

        @Override
        public void reconnect() {
            Minecraft client = Minecraft.getInstance();
            if (restServer == null) {
                guard.rest().cancel("NO SERVER TO RETURN TO");
                return;
            }
            // Still trying from the last attempt: let it finish.
            if (client.gui.screen() instanceof net.minecraft.client.gui.screens.ConnectScreen) {
                return;
            }
            var server = restServer;
            client.schedule(() -> {
                if (client.level == null) {
                    net.minecraft.client.gui.screens.ConnectScreen.startConnecting(
                            new net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen(new net.minecraft.client.gui.screens.TitleScreen()),
                            client, net.minecraft.client.multiplayer.resolver.ServerAddress.parseString(server.ip), server, false, null);
                }
            });
        }

        @Override
        public void alarm() {
            var sm = Minecraft.getInstance().getSoundManager();
            var pling = net.minecraft.sounds.SoundEvents.NOTE_BLOCK_PLING.value();
            sm.play(net.minecraft.client.resources.sounds.SimpleSoundInstance.forUI(pling, 0.5f, 1f));
            sm.play(net.minecraft.client.resources.sounds.SimpleSoundInstance.forUI(net.minecraft.sounds.SoundEvents.NOTE_BLOCK_BASS.value(), 0.5f, 1f));
        }
    }

    /** Short notification sounds: three low notes when outbid, two high when filled, one when Assist needs a click. */
    private static void playSound(String kind) {
        var sm = Minecraft.getInstance().getSoundManager();
        var pling = net.minecraft.sounds.SoundEvents.NOTE_BLOCK_PLING.value();
        switch (kind) {
            case "outbid" -> sm.play(net.minecraft.client.resources.sounds.SimpleSoundInstance.forUI(net.minecraft.sounds.SoundEvents.NOTE_BLOCK_BASS.value(),
                    0.7f, 1f));
            case "filled" -> sm.play(net.minecraft.client.resources.sounds.SimpleSoundInstance.forUI(pling, 1.6f, 1f));
            default -> sm.play(net.minecraft.client.resources.sounds.SimpleSoundInstance.forUI(pling, 1.2f, 0.8f));
        }
    }

    private static int run(CommandContext<FabricClientCommandSource> c, Commands commands, String sub, String arg) {
        for (String line : commands.run(sub, arg)) {
            c.getSource().sendFeedback(McCompat.chatMessage(line));
        }
        return 1;
    }

    private void stopExecutor() {
        if (ctx.executor != null && ctx.executor.mode() != dev.skybz.client.exec.BazaarExecutor.Mode.OFF) {
            ctx.executor.setMode(dev.skybz.client.exec.BazaarExecutor.Mode.OFF);
            ctx.chat.add("Executor OFF (stop key).");
        }
    }

    private void openScreen(String page) {
        ui.open(page);
        McCompat.setScreen(new SkyBzScreen(ui));
    }
}
