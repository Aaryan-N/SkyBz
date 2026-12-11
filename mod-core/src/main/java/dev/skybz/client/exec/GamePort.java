package dev.skybz.client.exec;

import java.util.List;

/**
 * What the executor needs from the game. All methods are called on the game thread. Ported from SkyFlip AutoBuy's
 * MinecraftPort: menus are read through the container screen, clicks go through the game's own container input (the
 * same as a player's click), and the sign is written by setting its first line and closing it, as pressing Done does.
 */
public interface GamePort {
    /** One item in an open menu. Names and lore have formatting codes removed. */
    record Slot(int index, String name, List<String> lore, String itemId, boolean inventory, int count) {}

    /**
     * The open menu. {@code sign} is true for the sign editor Hypixel uses for typed amounts and prices. A container
     * whose contents have not arrived yet has {@code containerId} -1 and no slots.
     */
    record Menu(String title, int containerId, int revision, List<Slot> slots, boolean sign) {
        /** The first slot of the menu itself (not the player's inventory) with this name, ignoring case. */
        public Slot button(String name) {
            for (Slot s : slots) {
                if (!s.inventory() && s.name().equalsIgnoreCase(name)) {
                    return s;
                }
            }
            return null;
        }

        public boolean titleHas(String part) {
            return title.toLowerCase(java.util.Locale.ROOT).contains(part.toLowerCase(java.util.Locale.ROOT));
        }

        public boolean ready() {
            return sign || containerId >= 0;
        }
    }

    /** The game is loaded and the player is in a world. */
    boolean ready();

    /** The open menu; null when no screen is open (or only the pause menu). */
    Menu menu();

    /** Clicks a slot, only while {@code expected} is still exactly the open menu (same container and revision). */
    boolean clickSlot(Menu expected, int index);

    /**
     * Right-clicks a slot, under the same rule as {@link #clickSlot}. In Manage Orders this opens a filled order's
     * options (a left click would claim it).
     */
    default boolean rightClickSlot(Menu expected, int index) {
        return false;
    }

    /** Writes {@code text} on the open sign's first line and closes it. False when no sign is open. */
    boolean writeSign(String text);

    /** Closes the open menu or sign, like Esc. */
    void closeMenu();

    /** Sends a chat command without the slash. */
    void sendCommand(String command);

    /** The purse from the SkyBlock sidebar; null when it is not shown. */
    Double purse();

    /** The Cookie Buff from the tab list: null when it cannot be read. */
    Boolean boosterCookie();

    /** On Hypixel SkyBlock (the sidebar says so). */
    boolean onSkyBlock();

    /** Items of this product in the player's inventory, by SkyBlock id, or by name for items without one. */
    int inventoryCount(String productId, String name);

    /** Every item in the 36 main inventory slots, counted by SkyBlock id (else name); null when not known. */
    default java.util.Map<String, Long> inventoryItems() {
        return null;
    }

    String playerName();

    /** Empty slots among the inventory's 36 main slots; -1 when it cannot be read. */
    default int freeSlots() {
        return -1;
    }
}
