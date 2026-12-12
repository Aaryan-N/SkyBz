package dev.skybz.mod;

import dev.skybz.client.ClientContext;
import dev.skybz.client.bazaar.BazaarMenu;
import dev.skybz.client.ui.BazaarOverlay;
import dev.skybz.client.ui.Rect;
import dev.skybz.client.ui.Theme;
import dev.skybz.client.ui.TooltipArea;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import net.fabricmc.fabric.api.client.item.v1.ItemTooltipCallback;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenMouseEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Watches Hypixel's Bazaar menus, read-only: the menu's slots are read when they change and handed to the
 * {@link BazaarOverlay}, which decides what to show; this class draws its side panel beside the menu, colours the
 * slots it marks, and adds its tooltip lines. It never clicks (the executor does that, separately).
 */
final class BazaarScreens {
    private static final Logger LOG = LoggerFactory.getLogger("SkyBz");
    private final ClientContext ctx;
    private final BazaarOverlay overlay;
    private final McCanvas canvas = new McCanvas();
    /** The screen the overlay last read, so its tooltip lines are only added there. */
    private AbstractContainerScreen<?> current;

    BazaarScreens(ClientContext ctx) {
        this.ctx = ctx;
        this.overlay = new BazaarOverlay(ctx);
    }

    void register() {
        ScreenEvents.AFTER_INIT.register((client, screen, w, h) -> {
            if (!(screen instanceof AbstractContainerScreen<?> cs)) {
                return;
            }
            long[] seen = {0};
            // Reading the menus (Manage Orders, the stash, the product pages) never stops, asleep or not: it is how
            // SkyBz keeps track of orders. Asleep only the drawing and the click handling stop.
            ScreenEvents.afterTick(screen).register(s -> safely(() -> tick(cs, seen)));
            ScreenEvents.afterExtract(screen).register((s, g, mx, my, d) -> safely(() -> {
                if (!ctx.dormant) {
                    draw(cs, g, mx, my);
                }
            }));
            ScreenMouseEvents.allowMouseClick(screen).register((s, event) -> {
                boolean[] allow = {true};
                if (ctx.dormant) {
                    return true;
                }
                safely(() -> {
                    Slot slot = hoveredSlot(cs);
                    if (slot != null && !(slot.container instanceof Inventory) && current == cs && !slot.getItem().isEmpty()) {
                        ItemStack st = slot.getItem();
                        boolean ctrlShift = event.hasControlDown() && event.hasShiftDown();
                        allow[0] = overlay.allowClick(menuIndex(cs, slot), st.getHoverName().getString(), lore(st), null, ctrlShift,
                                System.currentTimeMillis());
                    }
                });
                return allow[0];
            });
            ScreenEvents.remove(screen).register(s -> safely(() -> {
                if (current == cs) {
                    current = null;
                    // Another Bazaar menu replaces this one at once; only a real close clears the product.
                    if (!(Minecraft.getInstance().gui.screen() instanceof AbstractContainerScreen<?>)) {
                        overlay.onClosed();
                    }
                }
            }));
        });
        ItemTooltipCallback.EVENT.register((stack, context, flag, lines) -> safely(() -> {
            AbstractContainerScreen<?> cs = current;
            if (cs == null || ctx.dormant || Minecraft.getInstance().gui.screen() != cs) {
                return;
            }
            Slot slot = hoveredSlot(cs);
            if (slot == null || slot.getItem() != stack || slot.container instanceof Inventory) {
                return;
            }
            for (String line : overlay.tooltip(menuIndex(cs, slot))) {
                lines.add(Component.literal(line));
            }
        }));
    }

    private static void safely(Runnable r) {
        try {
            r.run();
        } catch (RuntimeException e) {
            LOG.debug("Bazaar overlay failed: {}", e.toString());
        }
    }

    /** Reads the menu when any of its stacks changed. */
    private void tick(AbstractContainerScreen<?> cs, long[] seen) {
        long fp = 17;
        for (Slot slot : cs.getMenu().slots) {
            if (slot.container instanceof Inventory) {
                continue;
            }
            ItemStack st = slot.getItem();
            fp = fp * 31 + System.identityHashCode(st) + st.getCount();
        }
        fp = fp * 31 + cs.getTitle().getString().hashCode();
        if (fp == seen[0]) {
            return;
        }
        seen[0] = fp;
        List<BazaarMenu.Slot> slots = new ArrayList<>();
        int i = 0;
        for (Slot slot : cs.getMenu().slots) {
            if (slot.container instanceof Inventory) {
                continue;
            }
            ItemStack st = slot.getItem();
            if (!st.isEmpty()) {
                slots.add(new BazaarMenu.Slot(i, st.getHoverName().getString(), lore(st)));
            }
            i++;
        }
        String title = cs.getTitle().getString();
        if (BazaarMenu.classify(title, slots) == BazaarMenu.Kind.NONE) {
            if (current == cs) {
                current = null;
            }
            return;
        }
        current = cs;
        overlay.onMenu(title, slots, System.currentTimeMillis());
    }

    private static List<String> lore(ItemStack st) {
        var l = st.get(DataComponents.LORE);
        if (l == null) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (Component c : l.lines()) {
            out.add(c.getString());
        }
        return out;
    }

    /** The slot's index in the menu's own grid (0 at the top left), as {@link BazaarMenu.Slot} counts. */
    private static int menuIndex(AbstractContainerScreen<?> cs, Slot target) {
        int i = 0;
        for (Slot slot : cs.getMenu().slots) {
            if (slot.container instanceof Inventory) {
                continue;
            }
            if (slot == target) {
                return i;
            }
            i++;
        }
        return -1;
    }

    private void draw(AbstractContainerScreen<?> cs, GuiGraphicsExtractor g, int mx, int my) {
        if (current != cs || !overlay.active()) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        Rect menu = menuRect(cs);
        McCanvas c = canvas.begin(g, mc.font, cs.width, cs.height);
        try {
            Theme t = Theme.of(ctx.config.theme, false, false);
            // Slot colours: a tint and an outline, so the item stays visible.
            int i = 0;
            for (Slot slot : cs.getMenu().slots) {
                if (slot.container instanceof Inventory) {
                    continue;
                }
                Integer color = overlay.highlight(i, t);
                if (color != null) {
                    int x = menu.x() + slot.x;
                    int y = menu.y() + slot.y;
                    c.fill(x, y, x + 16, y + 16, color);
                    int edge = color | 0xFF000000;
                    c.fill(x - 1, y - 1, x + 17, y, edge);
                    c.fill(x - 1, y + 16, x + 17, y + 17, edge);
                    c.fill(x - 1, y, x, y + 16, edge);
                    c.fill(x + 16, y, x + 17, y + 16, edge);
                }
                i++;
            }
            // The side panel, leaving a hole where the item tooltip is so the tooltip stays readable.
            Rect tip = tooltipArea(cs, mc, mx, my);
            long now = System.currentTimeMillis();
            if (tip == null) {
                overlay.render(c, menu, now);
            } else {
                for (Rect r : TooltipArea.around(tip, cs.width, cs.height)) {
                    c.pushClip(r.x(), r.y(), r.right(), r.bottom());
                    try {
                        overlay.render(c, menu, now);
                    } finally {
                        c.popClip();
                    }
                }
            }
        } finally {
            canvas.end();
        }
    }

    /** Where the container sits on screen (vanilla centres a 176-wide menu). */
    static Rect menuRect(AbstractContainerScreen<?> cs) {
        int rows = cs.getMenu() instanceof ChestMenu chest ? chest.getRowCount() : 3;
        int h = 114 + rows * 18;
        return new Rect((cs.width - 176) / 2, (cs.height - h) / 2, 176, h);
    }

    /** Where the hovered item's tooltip is on screen (with SkyBz's extra lines), or null when none shows. */
    private Rect tooltipArea(AbstractContainerScreen<?> cs, Minecraft mc, int mouseX, int mouseY) {
        if (!cs.getMenu().getCarried().isEmpty()) {
            return null;
        }
        Slot hovered = hoveredSlot(cs);
        if (hovered == null || hovered.getItem().isEmpty()) {
            return null;
        }
        ItemStack st = hovered.getItem();
        int w = mc.font.width(st.getHoverName());
        int lines = 1;
        var lore = st.get(DataComponents.LORE);
        if (lore != null) {
            for (Component line : lore.lines()) {
                w = Math.max(w, mc.font.width(line));
                lines++;
            }
        }
        if (!(hovered.container instanceof Inventory)) {
            for (String extra : overlay.tooltip(menuIndex(cs, hovered))) {
                w = Math.max(w, mc.font.width(Component.literal(extra)));
                lines++;
            }
        }
        return TooltipArea.of(mouseX, mouseY, w, lines, cs.width, cs.height);
    }

    private static Field hoveredSlotField;
    private static boolean hoveredSlotResolved;

    /** The container screen keeps the slot under the mouse in a protected field: found once, by name or by type. */
    static Slot hoveredSlot(AbstractContainerScreen<?> cs) {
        if (!hoveredSlotResolved) {
            hoveredSlotResolved = true;
            try {
                Field named = AbstractContainerScreen.class.getDeclaredField("hoveredSlot");
                named.setAccessible(true);
                hoveredSlotField = named;
            } catch (NoSuchFieldException | RuntimeException e) {
                LOG.debug("hoveredSlot not found by name: {}", e.toString());
            }
            for (Class<?> c = AbstractContainerScreen.class; c != null && hoveredSlotField == null; c = c.getSuperclass()) {
                for (Field f : c.getDeclaredFields()) {
                    if (f.getType() == Slot.class) {
                        try {
                            f.setAccessible(true);
                            hoveredSlotField = f;
                            break;
                        } catch (RuntimeException e) {
                            LOG.debug("hovered slot unavailable: {}", e.toString());
                        }
                    }
                }
            }
        }
        if (hoveredSlotField == null) {
            return null;
        }
        try {
            return (Slot) hoveredSlotField.get(cs);
        } catch (IllegalAccessException | RuntimeException e) {
            return null;
        }
    }
}
