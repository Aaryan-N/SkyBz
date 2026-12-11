package dev.skybz.mod;

import dev.skybz.client.exec.BazaarText;
import dev.skybz.client.exec.GamePort;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.gui.screens.inventory.AbstractSignEditScreen;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.ItemStack;

/**
 * The executor's view of the game, adapted from SkyFlip AutoBuy's MinecraftPort. Supported container interaction
 * only: clicks go through the game's own container input, like a player's. Reflection reads two private vanilla fields
 * with no accessor, found by type: the sign editor's lines (to type the amount or price) and the tab list footer (the
 * Cookie Buff).
 */
final class McGamePort implements GamePort {
    private static final Pattern PURSE = Pattern.compile("^(?:Purse|Piggy):\\s*([0-9,]+(?:\\.[0-9]+)?)(?: .*|$)");
    private final Minecraft mc = Minecraft.getInstance();

    @Override
    public boolean ready() {
        return mc.player != null && mc.level != null && mc.getConnection() != null && mc.gameMode != null;
    }

    /** No screen, or only a pause-type menu (opened when the window loses focus). */
    static boolean idle(Screen screen) {
        return screen == null || screen.isPauseScreen() && !(screen instanceof AbstractContainerScreen<?>);
    }

    @Override
    public Menu menu() {
        if (mc.player == null) {
            return null;
        }
        Screen screen = mc.gui.screen();
        if (idle(screen)) {
            return null;
        }
        if (screen instanceof AbstractSignEditScreen) {
            return new Menu("", -1, 0, List.of(), true);
        }
        String title = BazaarText.clean(screen.getTitle().getString());
        if (!(screen instanceof AbstractContainerScreen<?> cs)) {
            return new Menu(title, -1, 0, List.of(), false);
        }
        var menu = cs.getMenu();
        // Not the server's menu yet, or an item on the cursor: nothing to click on.
        if (menu != mc.player.containerMenu || !menu.getCarried().isEmpty()) {
            return new Menu(title, -1, 0, List.of(), false);
        }
        List<Slot> slots = new ArrayList<>();
        for (int i = 0; i < menu.slots.size(); i++) {
            var slot = menu.slots.get(i);
            ItemStack stack = slot.getItem();
            if (stack.isEmpty()) {
                continue;
            }
            String id = attributes(custom(stack)).getStringOr("id", "");
            slots.add(new Slot(i, BazaarText.clean(stack.getHoverName().getString()), lore(stack), id.isEmpty() ? null : id,
                    slot.container instanceof Inventory, stack.getCount()));
        }
        return new Menu(title, menu.containerId, menu.getStateId(), List.copyOf(slots), false);
    }

    @Override
    public boolean clickSlot(Menu expected, int index) {
        if (!ready()) {
            return false;
        }
        Menu now = menu();
        if (now == null || now.sign() || now.containerId() < 0 || now.containerId() != expected.containerId() || now.revision() != expected.revision()) {
            return false;
        }
        mc.gameMode.handleContainerInput(expected.containerId(), index, 0, ContainerInput.PICKUP, mc.player);
        return true;
    }

    @Override
    public boolean rightClickSlot(Menu expected, int index) {
        if (!ready()) {
            return false;
        }
        Menu now = menu();
        if (now == null || now.sign() || now.containerId() < 0 || now.containerId() != expected.containerId() || now.revision() != expected.revision()) {
            return false;
        }
        mc.gameMode.handleContainerInput(expected.containerId(), index, 1, ContainerInput.PICKUP, mc.player);
        return true;
    }

    private Field signField;

    @Override
    public boolean writeSign(String text) {
        if (!(mc.gui.screen() instanceof AbstractSignEditScreen sign)) {
            return false;
        }
        try {
            if (signField == null) {
                for (Class<?> c = sign.getClass(); c != null && signField == null; c = c.getSuperclass()) {
                    for (Field f : c.getDeclaredFields()) {
                        if (!Modifier.isStatic(f.getModifiers()) && f.getType() == String[].class) {
                            f.setAccessible(true);
                            signField = f;
                            break;
                        }
                    }
                }
            }
            if (signField == null) {
                return false;
            }
            String[] lines = (String[]) signField.get(sign);
            if (lines == null || lines.length == 0) {
                return false;
            }
            lines[0] = text;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return false;
        }
        sign.onClose();
        return true;
    }

    @Override
    public void closeMenu() {
        Screen screen = mc.gui.screen();
        if (screen instanceof AbstractSignEditScreen sign) {
            sign.onClose();
        } else if (mc.player != null && screen instanceof AbstractContainerScreen<?>) {
            mc.player.closeContainer();
        }
    }

    @Override
    public void sendCommand(String command) {
        if (ready()) {
            mc.getConnection().sendCommand(command);
        }
    }

    @Override
    public Double purse() {
        Double value = null;
        for (String line : McCompat.sidebarLines()) {
            Matcher m = PURSE.matcher(BazaarText.clean(line));
            if (m.matches()) {
                if (value != null) {
                    return null;
                }
                value = Double.parseDouble(m.group(1).replace(",", ""));
            }
        }
        return value;
    }

    @Override
    public boolean onSkyBlock() {
        String title = McCompat.sidebarTitle();
        return title != null && BazaarText.clean(title).toUpperCase(Locale.ROOT).contains("SKYBLOCK");
    }

    @Override
    public int freeSlots() {
        if (mc.player == null) {
            return -1;
        }
        Inventory inv = mc.player.getInventory();
        int free = 0;
        // The 36 main slots (hotbar and the three rows); armour and the off hand don't take Bazaar claims.
        for (int i = 0; i < Math.min(36, inv.getContainerSize()); i++) {
            if (inv.getItem(i).isEmpty()) {
                free++;
            }
        }
        return free;
    }

    @Override
    public java.util.Map<String, Long> inventoryItems() {
        if (mc.player == null) {
            return null;
        }
        java.util.Map<String, Long> out = new java.util.LinkedHashMap<>();
        Inventory inv = mc.player.getInventory();
        for (int i = 0; i < Math.min(36, inv.getContainerSize()); i++) {
            ItemStack stack = inv.getItem(i);
            if (stack.isEmpty()) {
                continue;
            }
            String id = attributes(custom(stack)).getStringOr("id", "");
            String key = id.isEmpty() ? stack.getHoverName().getString() : id;
            out.merge(key, (long) stack.getCount(), Long::sum);
        }
        return out;
    }

    @Override
    public int inventoryCount(String productId, String name) {
        if (mc.player == null) {
            return 0;
        }
        int count = 0;
        Inventory inv = mc.player.getInventory();
        // Bazaar ids with a colon (INK_SACK:3) are not item ids: those are matched by name.
        boolean byName = productId == null || productId.contains(":");
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack stack = inv.getItem(i);
            if (stack.isEmpty()) {
                continue;
            }
            String id = attributes(custom(stack)).getStringOr("id", "");
            boolean match = byName ? BazaarText.sameName(stack.getHoverName().getString(), name) : productId.equals(id);
            if (match) {
                count += stack.getCount();
            }
        }
        return count;
    }

    @Override
    public String playerName() {
        return McCompat.playerName();
    }

    private static CompoundTag custom(ItemStack stack) {
        var data = stack.get(DataComponents.CUSTOM_DATA);
        return data == null ? null : data.copyTag();
    }

    /** SkyBlock attributes: top level of the custom data on current versions, ExtraAttributes on older ones. */
    private static CompoundTag attributes(CompoundTag tag) {
        if (tag == null) {
            return new CompoundTag();
        }
        var nested = tag.getCompoundOrEmpty("ExtraAttributes");
        return nested.getStringOr("id", "").isEmpty() ? tag : nested;
    }

    private static List<String> lore(ItemStack stack) {
        var l = stack.get(DataComponents.LORE);
        return l == null ? List.of() : l.lines().stream().map(x -> BazaarText.clean(x.getString())).toList();
    }

    // ---- Booster Cookie (tab list footer) ----

    private Object tabOverlay;
    private long cookieCheckedAt;
    private long tabSearchedAt = Long.MIN_VALUE / 2;
    private Boolean cookie;

    @Override
    public Boolean boosterCookie() {
        long now = System.currentTimeMillis();
        if (now - cookieCheckedAt < 1000 && now >= cookieCheckedAt) {
            return cookie;
        }
        cookieCheckedAt = now;
        cookie = null;
        if (!ready()) {
            return null;
        }
        if (tabOverlay == null && now - tabSearchedAt >= 10_000) {
            tabSearchedAt = now;
            tabOverlay = findTabOverlay(mc.gui, 3);
        }
        if (tabOverlay == null) {
            return null;
        }
        for (Class<?> c = tabOverlay.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) || !Component.class.isAssignableFrom(f.getType())) {
                    continue;
                }
                try {
                    f.setAccessible(true);
                    if (f.get(tabOverlay) instanceof Component text) {
                        Boolean b = parseCookie(text.getString());
                        if (b != null) {
                            return cookie = b;
                        }
                    }
                } catch (ReflectiveOperationException | RuntimeException ignored) {
                    // try the next field
                }
            }
        }
        return null;
    }

    /** TRUE when the footer shows an active Cookie Buff, FALSE for "Not active", null without a Cookie Buff section. */
    static Boolean parseCookie(String footer) {
        if (footer == null) {
            return null;
        }
        String[] lines = footer.replaceAll("§.", "").split("\\R");
        for (int i = 0; i < lines.length; i++) {
            if (!lines[i].strip().equalsIgnoreCase("Cookie Buff")) {
                continue;
            }
            for (int j = i + 1; j < lines.length; j++) {
                String next = lines[j].strip().toLowerCase(Locale.ROOT);
                if (!next.isEmpty()) {
                    return !next.startsWith("not active");
                }
            }
            return null;
        }
        return null;
    }

    private static Object findTabOverlay(Object root, int depth) {
        if (root == null) {
            return null;
        }
        for (Class<?> c = root.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) || f.getType().isPrimitive() || f.getType().isArray()) {
                    continue;
                }
                try {
                    f.setAccessible(true);
                    Object v = f.get(root);
                    if (v == null) {
                        continue;
                    }
                    String n = v.getClass().getSimpleName();
                    if (n.equals("PlayerTabOverlay") || n.contains("TabOverlay")) {
                        return v;
                    }
                    if (depth > 1 && v.getClass().getName().startsWith("net.minecraft.client.gui")) {
                        Object found = findTabOverlay(v, depth - 1);
                        if (found != null) {
                            return found;
                        }
                    }
                } catch (ReflectiveOperationException | RuntimeException ignored) {
                    // keep looking
                }
            }
        }
        return null;
    }

    // ---- staff checks (copied from SkyFlip AutoBuy's MinecraftPort) ------------------------------------------------

    private double mouseX = Double.NaN;
    private double mouseY = Double.NaN;
    private final java.util.Set<net.minecraft.client.KeyMapping> keysDown = new java.util.HashSet<>();
    /** A key was pressed inside a screen (typing a command, Esc, ...) since the last {@link #userInput()}. */
    volatile boolean screenInput;

    /** The player moved the mouse or pressed a key since the last call. */
    boolean userInput() {
        boolean input = screenInput;
        screenInput = false;
        double x = mc.mouseHandler.xpos();
        double y = mc.mouseHandler.ypos();
        if (x != mouseX || y != mouseY) {
            if (!Double.isNaN(mouseX)) {
                input = true;
            }
            mouseX = x;
            mouseY = y;
        }
        // Presses, not held keys: toggle sprint/sneak read as held for as long as they are on.
        for (var k : mc.options.keyMappings) {
            if (!k.isDown()) {
                keysDown.remove(k);
                continue;
            }
            if (keysDown.add(k)) {
                input = true;
            }
        }
        return input;
    }

    /** After joining a world, how long the server may still be moving the player to where they really are. */
    private static final long SETTLE_MS = 5000;
    private Object staffLevel;
    private long staffLevelSince;

    /**
     * What the staff checks compare from tick to tick: position, view, hotbar slot, nearby blocks and the open screen.
     *
     * @param acting the executor is working in the Bazaar menus (its own screens and signs are not a staff check)
     */
    dev.skybz.client.exec.StaffCheck.Snapshot staffSnapshot(boolean acting) {
        var p = mc.player;
        var pos = p.blockPosition();
        int solid = 0;
        for (int dy = 0; dy <= 2; dy++) {
            for (int dz = -1; dz <= 1; dz++) {
                for (int dx = -1; dx <= 1; dx++) {
                    var at = pos.offset(dx, dy, dz);
                    if (!mc.level.getBlockState(at).getCollisionShape(mc.level, at).isEmpty()) {
                        solid |= dev.skybz.client.exec.StaffCheck.bit(dx, dy, dz);
                    }
                }
            }
        }
        Screen screen = mc.gui.screen();
        String shown = null;
        boolean own = false;
        if (!idle(screen)) {
            String title = BazaarText.clean(screen.getTitle().getString());
            shown = screen.getClass().getName() + ":" + title;
            // The executor's own work, and Bazaar menus while it is switched on: it opens them (sometimes a moment
            // before or after it counts as acting), and a staff check does not pose as the Bazaar.
            own = (acting && (screen instanceof AbstractContainerScreen<?> || screen instanceof AbstractSignEditScreen))
                    || (screen instanceof AbstractContainerScreen<?> && BazaarText.bazaarMenu(title));
        }
        var v = p.getDeltaMovement();
        double speed = p.getAttributeValue(net.minecraft.world.entity.ai.attributes.Attributes.MOVEMENT_SPEED);
        // A jump and a step-up can happen in the same tick (jumping into a block edge): 0.42 + 0.6 in vanilla.
        double rise = p.getAttributeValue(net.minecraft.world.entity.ai.attributes.Attributes.JUMP_STRENGTH) + p.getJumpBoostPower() + p.maxUpStep();
        long now = System.currentTimeMillis();
        if (mc.level != staffLevel) {
            staffLevel = mc.level;
            staffLevelSince = now;
        }
        return new dev.skybz.client.exec.StaffCheck.Snapshot(mc.level, p.getX(), p.getY(), p.getZ(), v.x, v.y, v.z, speed, rise, p.getYRot(),
                p.getXRot(), p.getInventory().getSelectedSlot(), pos.getX(), pos.getY(), pos.getZ(), solid, shown, own,
                now - staffLevelSince < SETTLE_MS);
    }

    /** On the player's own private island: the SkyBlock sidebar's location line reads "Your Island". */
    boolean onPrivateIsland() {
        for (String line : McCompat.sidebarLines()) {
            if (BazaarText.clean(line).contains("Your Island")) {
                return true;
            }
        }
        return false;
    }
}
