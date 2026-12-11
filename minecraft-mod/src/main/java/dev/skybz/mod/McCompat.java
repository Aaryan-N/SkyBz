package dev.skybz.mod;

import com.mojang.blaze3d.platform.InputConstants;
import dev.skybz.client.ui.Ui;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

/**
 * The Minecraft calls that change between versions, in one place (adapted from SkyFlip's). Written against
 * Minecraft 26.3 with Mojang's names: screens on {@code Minecraft#gui}, SDL scancodes via {@link InputConstants}.
 */
final class McCompat {
    private McCompat() {}

    static void setScreen(Screen screen) {
        Minecraft.getInstance().gui.setScreen(screen);
    }

    static Screen currentScreen() {
        return Minecraft.getInstance().gui.screen();
    }

    /** The sidebar scoreboard's lines as shown (team prefix + name + suffix); order not guaranteed. */
    static java.util.List<String> sidebarLines() {
        var level = Minecraft.getInstance().level;
        if (level == null) {
            return java.util.List.of();
        }
        net.minecraft.world.scores.Scoreboard board = level.getScoreboard();
        net.minecraft.world.scores.Objective objective = board.getDisplayObjective(net.minecraft.world.scores.DisplaySlot.SIDEBAR);
        if (objective == null) {
            return java.util.List.of();
        }
        java.util.List<String> out = new java.util.ArrayList<>();
        for (net.minecraft.world.scores.PlayerScoreEntry e : board.listPlayerScores(objective)) {
            net.minecraft.world.scores.PlayerTeam team = board.getPlayersTeam(e.owner());
            out.add(net.minecraft.world.scores.PlayerTeam.formatNameForTeam(team, e.ownerName()).getString());
        }
        return out;
    }

    /** The sidebar as shown: its title and its visible lines top to bottom (highest score first), or null. */
    static dev.skybz.client.ClientContext.Sidebar sidebar() {
        var level = Minecraft.getInstance().level;
        if (level == null) {
            return null;
        }
        net.minecraft.world.scores.Scoreboard board = level.getScoreboard();
        net.minecraft.world.scores.Objective objective = board.getDisplayObjective(net.minecraft.world.scores.DisplaySlot.SIDEBAR);
        if (objective == null) {
            return null;
        }
        java.util.List<net.minecraft.world.scores.PlayerScoreEntry> entries = new java.util.ArrayList<>();
        for (net.minecraft.world.scores.PlayerScoreEntry e : board.listPlayerScores(objective)) {
            if (!e.isHidden()) {
                entries.add(e);
            }
        }
        // Vanilla: highest score at the top, at most 15 lines.
        entries.sort(java.util.Comparator.comparingInt(net.minecraft.world.scores.PlayerScoreEntry::value).reversed()
                .thenComparing(net.minecraft.world.scores.PlayerScoreEntry::owner));
        java.util.List<String> lines = new java.util.ArrayList<>();
        for (net.minecraft.world.scores.PlayerScoreEntry e : entries.subList(0, Math.min(15, entries.size()))) {
            net.minecraft.world.scores.PlayerTeam team = board.getPlayersTeam(e.owner());
            lines.add(net.minecraft.world.scores.PlayerTeam.formatNameForTeam(team, e.ownerName()).getString());
        }
        return new dev.skybz.client.ClientContext.Sidebar(objective.getDisplayName().getString(), java.util.List.copyOf(lines));
    }

    /** A menu or other screen is open (chat does not count): the HUD steps aside for it. */
    static boolean menuOpen() {
        Screen s = currentScreen();
        return s != null && !(s instanceof net.minecraft.client.gui.screens.ChatScreen);
    }

    /** The sidebar's title ("SKYBLOCK" on Hypixel SkyBlock), or null. */
    static String sidebarTitle() {
        var level = Minecraft.getInstance().level;
        if (level == null) {
            return null;
        }
        var objective = level.getScoreboard().getDisplayObjective(net.minecraft.world.scores.DisplaySlot.SIDEBAR);
        return objective == null ? null : objective.getDisplayName().getString();
    }

    static String playerName() {
        var player = Minecraft.getInstance().player;
        return player == null ? Minecraft.getInstance().getUser().getName() : player.getName().getString();
    }

    /** The gold "[SkyBz] " tag every chat line from the mod starts with. */
    static MutableComponent chatPrefix() {
        return Component.literal("[SkyBz] ").withStyle(ChatFormatting.GOLD);
    }

    static Component chatMessage(String text) {
        return Component.empty().append(chatPrefix()).append(Component.literal(text));
    }

    /** Resolves a modern item id ("golden_sword") to a stack; unknown ids give paper. */
    static ItemStack stack(String id) {
        Identifier ident = Identifier.tryParse("minecraft:" + id);
        Item item = ident == null ? null : BuiltInRegistries.ITEM.getValue(ident);
        if (item == null || new ItemStack(item).isEmpty()) {
            return new ItemStack(BuiltInRegistries.ITEM.getValue(Identifier.withDefaultNamespace("paper")));
        }
        return new ItemStack(item);
    }

    /** 26.3 mouse buttons use SDL numbering (1 = left, 2 = middle, 3 = right); the UI uses 0/1/2. */
    static int button(int sdlButton) {
        if (sdlButton == org.lwjgl.sdl.SDLMouse.SDL_BUTTON_LEFT) {
            return 0;
        }
        if (sdlButton == org.lwjgl.sdl.SDLMouse.SDL_BUTTON_RIGHT) {
            return 1;
        }
        return 2;
    }

    /** Maps SDL scancodes (26.3 {@code KeyEvent#key}) onto the UI's key set. */
    static Ui.Key key(int key) {
        if (key == InputConstants.KEY_ESCAPE) {
            return Ui.Key.ESCAPE;
        }
        if (key == InputConstants.KEY_RETURN || key == InputConstants.KEY_NUMPADENTER) {
            return Ui.Key.ENTER;
        }
        if (key == InputConstants.KEY_UP) {
            return Ui.Key.UP;
        }
        if (key == InputConstants.KEY_DOWN) {
            return Ui.Key.DOWN;
        }
        if (key == InputConstants.KEY_LEFT) {
            return Ui.Key.LEFT;
        }
        if (key == InputConstants.KEY_RIGHT) {
            return Ui.Key.RIGHT;
        }
        if (key == InputConstants.KEY_TAB) {
            return Ui.Key.TAB;
        }
        if (key == InputConstants.KEY_PAGEUP) {
            return Ui.Key.PAGE_UP;
        }
        if (key == InputConstants.KEY_PAGEDOWN) {
            return Ui.Key.PAGE_DOWN;
        }
        if (key == InputConstants.KEY_HOME) {
            return Ui.Key.HOME;
        }
        if (key == InputConstants.KEY_END) {
            return Ui.Key.END;
        }
        return Ui.Key.OTHER;
    }
}
