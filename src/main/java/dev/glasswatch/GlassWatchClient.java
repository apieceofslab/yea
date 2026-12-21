package dev.glasswatch;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingContext;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemLore;

/**
 * GlassWatch: purely passive. It only reads the container screen that YOU opened
 * (/orders), finds the glass orders, and pops a toast if the best price went up
 * since the last time it looked. It never sends commands or clicks anything.
 */
public class GlassWatchClient implements ClientModInitializer {

    /** The orders GUI title must contain this (case-insensitive). Use /glasswatch debug to see the real title. */
    static final String TITLE_KEYWORD = "order";

    /** Scan every N ticks (20 ticks = 1 second). */
    static final int SCAN_INTERVAL_TICKS = 2;

    /** The best price must be identical for this many scans in a row before we trust it (items load in). */
    static final int STABLE_SCANS_REQUIRED = 2;

    /** Command the refresh key runs (no leading slash). */
    static final String REFRESH_COMMAND = "order glass";

    /** Minimum ticks between refreshes so a held/mashed key can't spam the server (20 ticks = 1 second). */
    static final int REFRESH_COOLDOWN_TICKS = 20;

    static final SystemToast.SystemToastId TOAST_ID = new SystemToast.SystemToastId(6000L);

    /** Matches $1,234.50 / $12.5K / $3M / $1.2B */
    static final Pattern PRICE =
            Pattern.compile("\\$\\s*([0-9][0-9,]*(?:\\.[0-9]+)?)\\s*([kKmMbB])?");

    private Path saveFile;
    private double lastPrice = -1;

    private int tickCounter;
    private double candidate = -1;
    private int stableScans;
    private boolean handled;

    private KeyMapping refreshKey;
    private boolean refreshKeyWasDown;
    private int refreshCooldown;

    private boolean debugArmed;
    private int debugTicks;

    @Override
    public void onInitializeClient() {
        saveFile = FabricLoader.getInstance().getConfigDir().resolve("glasswatch.txt");
        load();

        refreshKey = KeyMappingHelper.registerKeyMapping(
                new KeyMapping("key.glasswatch.refresh", InputConstants.KEY_LBRACKET, KeyMapping.Category.MISC),
                KeyMappingContext.ALL);

        ClientTickEvents.END_CLIENT_TICK.register(this::tick);

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
                dispatcher.register(ClientCommands.literal("glasswatch")
                        .then(ClientCommands.literal("debug").executes(ctx -> {
                            debugArmed = true;
                            debugTicks = 0;
                            ctx.getSource().sendFeedback(Component.literal(
                                    "[GlassWatch] Now open /orders. In ~2 seconds I'll print what I see."));
                            return 1;
                        }))
                        .then(ClientCommands.literal("reset").executes(ctx -> {
                            lastPrice = -1;
                            save();
                            ctx.getSource().sendFeedback(Component.literal(
                                    "[GlassWatch] Saved price cleared. Next /orders visit starts fresh."));
                            return 1;
                        }))
                        .then(ClientCommands.literal("price").executes(ctx -> {
                            ctx.getSource().sendFeedback(Component.literal(lastPrice < 0
                                    ? "[GlassWatch] No glass price saved yet."
                                    : "[GlassWatch] Last seen best glass order: " + format(lastPrice)));
                            return 1;
                        }))));
    }

    // ------------------------------------------------------------------ tick

    private void tick(Minecraft mc) {
        handleRefreshKey(mc);

        if (!(mc.gui.screen() instanceof AbstractContainerScreen<?> screen)) {
            resetScan();
            debugTicks = 0;
            return;
        }

        if (debugArmed) {
            if (++debugTicks >= 40) {
                debugArmed = false;
                dump(mc, screen);
            }
            return;
        }

        if (!isOrdersScreen(screen)) {
            resetScan();
            return;
        }

        if (++tickCounter % SCAN_INTERVAL_TICKS != 0) {
            return;
        }

        double best = bestGlassPrice(screen);
        if (best < 0) {
            return;
        }

        if (best != candidate) {
            candidate = best;
            stableScans = 0;
            handled = false;
            return;
        }
        if (handled) {
            return;
        }
        if (++stableScans < STABLE_SCANS_REQUIRED) {
            return;
        }

        handled = true;
        evaluate(mc, best);
    }

    /**
     * One key press = one /order glass. Only fires in the world or while the orders menu is open
     * (never in chat or other screens), at most once per second.
     */
    private void handleRefreshKey(Minecraft mc) {
        if (refreshCooldown > 0) {
            refreshCooldown--;
        }
        if (refreshKey == null || refreshKey.isUnbound()) {
            return;
        }

        InputConstants.Key bound = KeyMappingHelper.getBoundKeyOf(refreshKey);
        boolean down = InputConstants.isKeyDown(bound.getValue());
        boolean pressed = down && !refreshKeyWasDown;
        refreshKeyWasDown = down;

        if (!pressed || refreshCooldown > 0 || mc.player == null || mc.getConnection() == null) {
            return;
        }

        var screen = mc.gui.screen();
        boolean allowed = screen == null
                || (screen instanceof AbstractContainerScreen<?> container && isOrdersScreen(container));
        if (!allowed) {
            return;
        }

        refreshCooldown = REFRESH_COOLDOWN_TICKS;
        mc.getConnection().sendCommand(REFRESH_COMMAND);
    }

    private void resetScan() {
        tickCounter = 0;
        candidate = -1;
        stableScans = 0;
        handled = false;
    }

    // ------------------------------------------------------------ price logic

    private void evaluate(Minecraft mc, double best) {
        if (lastPrice < 0) {
            lastPrice = best;
            save();
            toast(mc, "GlassWatch is tracking", "Best glass order: " + format(best));
            return;
        }

        if (best > lastPrice) {
            double pct = (best - lastPrice) / lastPrice * 100.0;
            toast(mc, "Glass price up!",
                    format(lastPrice) + "  ->  " + format(best) + String.format(Locale.ROOT, "  (+%.1f%%)", pct));
        }

        if (best < lastPrice) {
            double pct = (lastPrice - best) / lastPrice * 100.0;
            toast(mc, "Glass price down!",
                    format(lastPrice) + "  ->  " + format(best) + String.format(Locale.ROOT, "  (-%.1f%%)", pct));
        }

        if (best != lastPrice) {
            lastPrice = best;
            save();
        }
    }

    private boolean isOrdersScreen(AbstractContainerScreen<?> screen) {
        return screen.getTitle().getString().toLowerCase(Locale.ROOT).contains(TITLE_KEYWORD);
    }

    /** Highest price among all glass entries currently shown, or -1 if none / unreadable. */
    private double bestGlassPrice(AbstractContainerScreen<?> screen) {
        double best = -1;
        for (Slot slot : screen.getMenu().slots) {
            if (slot.container instanceof Inventory) {
                continue; // skip the player's own inventory
            }
            ItemStack stack = slot.getItem();
            if (stack.isEmpty() || !stack.is(Items.GLASS)) {
                continue;
            }
            double price = parsePrice(stack);
            if (price > best) {
                best = price;
            }
        }
        return best;
    }

    /** Prefers a lore line that says "each"/"per"/"price"; otherwise the first $ amount in the lore. */
    static double parsePrice(ItemStack stack) {
        ItemLore lore = stack.get(DataComponents.LORE);
        if (lore == null) {
            return -1;
        }
        List<Component> lines = lore.lines();
        double fallback = -1;
        for (Component line : lines) {
            String text = line.getString();
            Matcher m = PRICE.matcher(text);
            if (!m.find()) {
                continue;
            }
            double value = toNumber(m);
            String lower = text.toLowerCase(Locale.ROOT);
            if (lower.contains("each") || lower.contains("per") || lower.contains("price")) {
                return value;
            }
            if (fallback < 0) {
                fallback = value;
            }
        }
        return fallback;
    }

    private static double toNumber(Matcher m) {
        double value = Double.parseDouble(m.group(1).replace(",", ""));
        String suffix = m.group(2);
        if (suffix != null) {
            switch (Character.toLowerCase(suffix.charAt(0))) {
                case 'k' -> value *= 1_000.0;
                case 'm' -> value *= 1_000_000.0;
                case 'b' -> value *= 1_000_000_000.0;
                default -> { }
            }
        }
        return value;
    }

    static String format(double v) {
        if (v >= 1_000_000_000) return String.format(Locale.ROOT, "$%.2fB", v / 1_000_000_000.0);
        if (v >= 1_000_000) return String.format(Locale.ROOT, "$%.2fM", v / 1_000_000.0);
        if (v >= 1_000) return String.format(Locale.ROOT, "$%.2fK", v / 1_000.0);
        return String.format(Locale.ROOT, "$%.2f", v);
    }

    // ------------------------------------------------------------------ toast

    private void toast(Minecraft mc, String title, String message) {
        SystemToast.addOrUpdate(mc.gui.toastManager(), TOAST_ID,
                Component.literal(title), Component.literal(message));
    }

    // ------------------------------------------------------------------ debug

    private void dump(Minecraft mc, AbstractContainerScreen<?> screen) {
        say(mc, "[GlassWatch] Screen title: \"" + screen.getTitle().getString() + "\""
                + (isOrdersScreen(screen) ? " (matches)" : " (does NOT match TITLE_KEYWORD '" + TITLE_KEYWORD + "')"));

        int shownGlass = 0;
        int shownOther = 0;
        for (Slot slot : screen.getMenu().slots) {
            if (slot.container instanceof Inventory) {
                continue;
            }
            ItemStack stack = slot.getItem();
            if (stack.isEmpty()) {
                continue;
            }
            boolean glass = stack.is(Items.GLASS);
            if (glass && shownGlass < 2) {
                shownGlass++;
                say(mc, "[GlassWatch] GLASS slot " + slot.index + " name=\"" + stack.getHoverName().getString()
                        + "\" parsedPrice=" + parsePrice(stack));
                ItemLore lore = stack.get(DataComponents.LORE);
                if (lore != null) {
                    for (Component line : lore.lines()) {
                        say(mc, "    | " + line.getString());
                    }
                }
            } else if (!glass && shownGlass == 0 && shownOther < 4) {
                shownOther++;
                say(mc, "[GlassWatch] slot " + slot.index + " = " + stack.getHoverName().getString());
            }
        }
        if (shownGlass == 0) {
            say(mc, "[GlassWatch] No plain glass items found on this page. Open the glass orders page and try again.");
        }
    }

    private static void say(Minecraft mc, String text) {
        if (mc.player != null) {
            mc.player.sendSystemMessage(Component.literal(text));
        }
    }

    // ------------------------------------------------------------ persistence

    private void load() {
        try {
            if (Files.exists(saveFile)) {
                lastPrice = Double.parseDouble(Files.readString(saveFile).trim());
            }
        } catch (IOException | NumberFormatException ignored) {
            lastPrice = -1;
        }
    }

    private void save() {
        try {
            Files.writeString(saveFile, Double.toString(lastPrice));
        } catch (IOException ignored) {
            // not worth crashing over
        }
    }
}
