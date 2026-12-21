package dev.glasswatch;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.brigadier.arguments.IntegerArgumentType;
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
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemLore;

/**
 * GlassWatch: reads the glass orders menu and pops a toast when the best price goes up or down.
 *
 * It never clicks anything. The only command it ever sends is /order glass, and only when you press
 * the refresh key. From the world, that runs in the background: the menu is not drawn, the prices are
 * read, and the menu is closed again.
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

    /** How long to wait for the server to open the orders menu after the key press (20 ticks = 1 second). */
    static final int AWAIT_MENU_TICKS = 60;

    /** How long a background read may take before it gives up and closes the menu. */
    static final int HIDDEN_TIMEOUT_TICKS = 60;

    /** Auto-refresh interval limits and default, in seconds. */
    static final int AUTO_MIN_SECONDS = 10;
    static final int AUTO_MAX_SECONDS = 600;
    static final int AUTO_DEFAULT_SECONDS = 30;

    /** Auto-refresh switches itself off after this many background refreshes in a row where no menu opened. */
    static final int AUTO_MAX_FAILURES = 3;

    static final SystemToast.SystemToastId TOAST_ID = new SystemToast.SystemToastId(6000L);

    /** Matches $1,234.50 / $12.5K / $3M / $1.2B */
    static final Pattern PRICE =
            Pattern.compile("\\$\\s*([0-9][0-9,]*(?:\\.[0-9]+)?)\\s*([kKmMbB])?");

    /** Used by the mixin that hides the orders screen. */
    public static volatile GlassWatchClient INSTANCE;

    private Path saveFile;
    private Path autoFile;
    private double lastPrice = -1;

    private int tickCounter;
    private double candidate = -1;
    private int stableScans;
    private boolean handled;

    private KeyMapping refreshKey;
    private boolean refreshKeyWasDown;
    private int refreshCooldown;

    /** True = pressing the key from the world reads the orders in the background (no menu shown). */
    private boolean backgroundMode = true;

    private boolean autoEnabled;
    private int autoSeconds = AUTO_DEFAULT_SECONDS;
    private int autoCountdown;
    private int autoFailures;
    private boolean awaitingFromAuto;
    private int awaitingTicks;
    private AbstractContainerMenu hiddenMenu;
    private int hiddenTicks;

    private boolean debugArmed;
    private int debugTicks;

    @Override
    public void onInitializeClient() {
        INSTANCE = this;
        saveFile = FabricLoader.getInstance().getConfigDir().resolve("glasswatch.txt");
        autoFile = FabricLoader.getInstance().getConfigDir().resolve("glasswatch-auto.txt");
        load();
        loadAuto();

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
                        .then(ClientCommands.literal("background").executes(ctx -> {
                            backgroundMode = !backgroundMode;
                            ctx.getSource().sendFeedback(Component.literal(backgroundMode
                                    ? "[GlassWatch] Background mode ON: the key reads orders without showing the menu."
                                    : "[GlassWatch] Background mode OFF: the key opens the orders menu normally."));
                            return 1;
                        }))
                        .then(ClientCommands.literal("auto")
                                .executes(ctx -> {
                                    setAuto(!autoEnabled, autoSeconds);
                                    ctx.getSource().sendFeedback(Component.literal(autoStatus()));
                                    return 1;
                                })
                                .then(ClientCommands.argument("seconds",
                                                IntegerArgumentType.integer(AUTO_MIN_SECONDS, AUTO_MAX_SECONDS))
                                        .executes(ctx -> {
                                            setAuto(true, IntegerArgumentType.getInteger(ctx, "seconds"));
                                            ctx.getSource().sendFeedback(Component.literal(autoStatus()));
                                            return 1;
                                        })))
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

        if (awaitingTicks > 0 && --awaitingTicks == 0) {
            onAwaitTimeout(mc);
        }

        tickAuto(mc);

        if (hiddenMenu != null) {
            tickHidden(mc);
            return;
        }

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

        scan(mc, screen.getMenu());
    }

    /**
     * One scan step. Returns true once a stable price has been read and evaluated.
     * The price must stay the same for a few scans in a row, because items arrive from the server a few at a time.
     */
    private boolean scan(Minecraft mc, AbstractContainerMenu menu) {
        if (++tickCounter % SCAN_INTERVAL_TICKS != 0) {
            return false;
        }

        double best = bestGlassPrice(menu);
        if (best < 0) {
            return false;
        }

        if (best != candidate) {
            candidate = best;
            stableScans = 0;
            handled = false;
            return false;
        }
        if (handled) {
            return false;
        }
        if (++stableScans < STABLE_SCANS_REQUIRED) {
            return false;
        }

        handled = true;
        evaluate(mc, best);
        return true;
    }

    /** Background read: the menu is open on the server but never drawn on your screen. */
    private void tickHidden(Minecraft mc) {
        if (mc.player == null || mc.player.containerMenu != hiddenMenu) {
            // The server closed it or something else replaced it. Stop quietly.
            hiddenMenu = null;
            resetScan();
            return;
        }

        boolean done = scan(mc, hiddenMenu);
        if (!done && ++hiddenTicks <= HIDDEN_TIMEOUT_TICKS) {
            return;
        }
        if (!done) {
            toast(mc, "GlassWatch", "No glass orders found");
        }

        hiddenMenu = null;
        resetScan();
        mc.player.closeContainer();
    }

    /**
     * Called by GuiMixin right before any screen is shown. Returns true to swallow the orders screen
     * (only right after the refresh key was pressed from the world, and only for the orders menu).
     */
    public boolean shouldHide(Screen screen) {
        if (awaitingTicks <= 0 || !(screen instanceof AbstractContainerScreen<?> container)) {
            return false;
        }
        awaitingTicks = 0;
        autoFailures = 0; // a menu did open, so the command works
        if (!isOrdersScreen(container)) {
            return false; // some other menu: show it normally
        }
        hiddenMenu = container.getMenu();
        hiddenTicks = 0;
        resetScan();
        return true;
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
        boolean inWorld = screen == null;
        boolean inOrders = screen instanceof AbstractContainerScreen<?> container && isOrdersScreen(container);
        if (!inWorld && !inOrders) {
            return;
        }
        if (hiddenMenu != null || awaitingTicks > 0) {
            return; // a background refresh is already running
        }

        sendRefresh(mc, inWorld && backgroundMode, false);
    }

    /** Sends /order glass. When hidden, the orders screen is swallowed and read in the background. */
    private void sendRefresh(Minecraft mc, boolean hidden, boolean fromAuto) {
        refreshCooldown = REFRESH_COOLDOWN_TICKS;
        if (hidden) {
            awaitingTicks = AWAIT_MENU_TICKS;
            awaitingFromAuto = fromAuto;
        }
        mc.getConnection().sendCommand(REFRESH_COMMAND);
    }

    // ------------------------------------------------------------- auto refresh

    /** Runs a hidden refresh every autoSeconds, but only while you are in the world with no screen open. */
    private void tickAuto(Minecraft mc) {
        if (!autoEnabled) {
            return;
        }
        if (autoCountdown > 0) {
            autoCountdown--;
            return;
        }
        if (mc.player == null || mc.getConnection() == null || mc.gui.screen() != null
                || hiddenMenu != null || awaitingTicks > 0 || refreshCooldown > 0) {
            return; // wait until it is safe, then fire
        }
        autoCountdown = autoSeconds * 20;
        sendRefresh(mc, true, true);
    }

    /** The server never opened a menu after our command. Too many in a row means something is wrong: stop. */
    private void onAwaitTimeout(Minecraft mc) {
        if (!awaitingFromAuto || !autoEnabled) {
            return;
        }
        if (++autoFailures >= AUTO_MAX_FAILURES) {
            setAuto(false, autoSeconds);
            say(mc, "[GlassWatch] Auto-refresh turned off: /order glass did not open a menu "
                    + AUTO_MAX_FAILURES + " times in a row.");
        }
    }

    private void setAuto(boolean enabled, int seconds) {
        autoEnabled = enabled;
        autoSeconds = Math.max(AUTO_MIN_SECONDS, Math.min(AUTO_MAX_SECONDS, seconds));
        autoCountdown = 20; // first run one second after switching on
        autoFailures = 0;
        saveAuto();
    }

    private String autoStatus() {
        return autoEnabled
                ? "[GlassWatch] Auto-refresh ON: every " + autoSeconds + "s while you are in the world. /glasswatch auto to turn off."
                : "[GlassWatch] Auto-refresh OFF. /glasswatch auto turns it on, /glasswatch auto <seconds> sets the interval.";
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
    private double bestGlassPrice(AbstractContainerMenu menu) {
        double best = -1;
        for (Slot slot : menu.slots) {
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

    private void loadAuto() {
        try {
            if (Files.exists(autoFile)) {
                String[] parts = Files.readString(autoFile).trim().split("\\s+");
                autoEnabled = Boolean.parseBoolean(parts[0]);
                autoSeconds = Math.max(AUTO_MIN_SECONDS, Math.min(AUTO_MAX_SECONDS, Integer.parseInt(parts[1])));
                autoCountdown = 20 * 10; // give the world 10 seconds to load before the first run
            }
        } catch (IOException | RuntimeException ignored) {
            autoEnabled = false;
        }
    }

    private void saveAuto() {
        try {
            Files.writeString(autoFile, autoEnabled + " " + autoSeconds);
        } catch (IOException ignored) {
            // not worth crashing over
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
