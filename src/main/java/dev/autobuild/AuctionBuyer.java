package dev.autobuild;

import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.DoubleSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.settings.StringListSetting;
import meteordevelopment.meteorclient.utils.player.ChatUtils;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.ingame.HandledScreen;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.LoreComponent;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Buys a missing block from the auction house:
 *   /ah <item name>  ->  click the matching stack (next page if it is not on this page)
 *                    ->  click the green confirm button.
 *
 * Safety rules built in:
 *  - Off by default. You turn it on in the "Auto Buy" settings group.
 *  - Never clicks a stack unless its item type is the one that is needed.
 *  - Never clicks "confirm" unless the item shown in the confirm window is the needed one.
 *  - Optional price cap, a cap on purchases per session, and a cool-down after any failure.
 */
public class AuctionBuyer {
    private enum State { IDLE, WAIT_AH, SCAN, WAIT_CONFIRM, WAIT_DONE }

    private static final Pattern PRICE = Pattern.compile("\\$\\s*([0-9][0-9,]*\\.?[0-9]*)\\s*([kKmMbB])?");

    private final MinecraftClient mc = MinecraftClient.getInstance();

    private final Setting<Boolean> enabled;
    private final Setting<List<String>> ahTitles;
    private final Setting<List<String>> confirmTitles;
    private final Setting<Integer> confirmSlot;
    private final Setting<Integer> confirmItemSlot;
    private final Setting<Integer> nextPageColumn;
    private final Setting<Integer> maxPages;
    private final Setting<Integer> skipSeconds;
    private final Setting<Integer> clickDelay;
    private final Setting<Double> maxPrice;
    private final Setting<Integer> maxPurchases;

    private State state = State.IDLE;
    private Item target;
    private int page;
    private int wait;
    private int waited;
    private int cooldown;
    private int purchases;
    private final Map<Item, Long> skippedUntil = new HashMap<>();

    public AuctionBuyer(SettingGroup sg) {
        enabled = sg.add(new BoolSetting.Builder()
            .name("auto-buy").description("When a block runs out, buy it with /ah.")
            .defaultValue(false).build());

        ahTitles = sg.add(new StringListSetting.Builder()
            .name("auction-window-titles").description("Lower-case words that appear in the auction window title.")
            .defaultValue(List.of("auktion", "auction")).build());

        confirmTitles = sg.add(new StringListSetting.Builder()
            .name("confirm-window-titles").description("Lower-case words that appear in the confirm window title.")
            .defaultValue(List.of("bestätig", "confirm")).build());

        confirmSlot = sg.add(new IntSetting.Builder()
            .name("confirm-slot").description("Slot index (0 = top-left) of the green confirm button.")
            .defaultValue(15).min(0).sliderMax(53).build());

        confirmItemSlot = sg.add(new IntSetting.Builder()
            .name("confirm-item-slot").description("Slot index of the item shown in the confirm window.")
            .defaultValue(13).min(0).sliderMax(53).build());

        nextPageColumn = sg.add(new IntSetting.Builder()
            .name("next-page-column").description("Column (0-8) of the next-page button in the bottom row of the auction window.")
            .defaultValue(5).range(0, 8).sliderRange(0, 8).build());

        maxPages = sg.add(new IntSetting.Builder()
            .name("max-pages").description("How many pages to look through before giving up on an item.")
            .defaultValue(10).min(1).sliderMax(30).build());

        skipSeconds = sg.add(new IntSetting.Builder()
            .name("skip-item-seconds").description("After an item is not found, leave it alone for this long and buy other missing items first.")
            .defaultValue(300).min(10).sliderMax(1800).build());

        clickDelay = sg.add(new IntSetting.Builder()
            .name("click-delay-ticks").description("Ticks to wait after each click.")
            .defaultValue(5).min(1).sliderMax(40).build());

        maxPrice = sg.add(new DoubleSetting.Builder()
            .name("max-price").description("Do not buy a stack that costs more than this (0 = no limit). "
                + "Read from the item lore as '$1.5K'; if the price cannot be read, the stack is skipped.")
            .defaultValue(0).min(0).sliderMax(1_000_000).build());

        maxPurchases = sg.add(new IntSetting.Builder()
            .name("max-purchases").description("Stop buying after this many purchases in one session.")
            .defaultValue(10).min(1).sliderMax(100).build());
    }

    public void reset() {
        state = State.IDLE;
        target = null;
        cooldown = 0;
        purchases = 0;
        skippedUntil.clear();
    }

    public boolean active() { return state != State.IDLE; }

    public boolean ready() { return enabled.get() && state == State.IDLE && cooldown <= 0 && purchases < maxPurchases.get(); }

    /** True while an item that could not be found is being left alone. */
    public boolean isSkipped(Item item) {
        Long until = skippedUntil.get(item);
        if (until == null) return false;
        if (System.currentTimeMillis() >= until) { skippedUntil.remove(item); return false; }
        return true;
    }

    /** Whether this item can be bought right now (feature on, under the purchase cap, not given up on). */
    public boolean canBuy(Item item) {
        return enabled.get() && purchases < maxPurchases.get() && !isSkipped(item);
    }

    public void coolDownTick() { if (cooldown > 0) cooldown--; }

    public void start(Item item) {
        target = item;
        page = 0;
        wait = 0;
        waited = 0;
        state = State.WAIT_AH;
        String name = Registries.ITEM.getId(item).getPath().replace('_', ' ');
        mc.player.networkHandler.sendChatCommand("ah " + name);
    }

    public void tick() {
        if (mc.player == null) { state = State.IDLE; return; }
        if (wait > 0) { wait--; return; }
        if (++waited > 200) {
            // An auction window that stays empty means this item has no listings at all.
            if (state == State.SCAN) notFound("no listings"); else fail("timed out");
            return;
        }

        HandledScreen<?> screen = mc.currentScreen instanceof HandledScreen<?> h ? h : null;

        switch (state) {
            case WAIT_AH -> {
                if (screen == null || !titleHas(screen, ahTitles.get())) return;
                state = State.SCAN;
                wait = clickDelay.get(); // let the items arrive
            }
            case SCAN -> {
                if (screen == null || !titleHas(screen, ahTitles.get())) return;
                scan(screen);
            }
            case WAIT_CONFIRM -> {
                if (screen == null || !titleHas(screen, confirmTitles.get())) return;
                confirm(screen);
            }
            case WAIT_DONE -> {
                if (screen != null) {
                    if (waited > 60) fail("confirm window did not close");
                    return;
                }
                purchases++;
                state = State.IDLE;
                cooldown = 20;
            }
            default -> {}
        }
    }

    // ------------------------------------------------------------------ steps

    private void scan(HandledScreen<?> screen) {
        ScreenHandler h = screen.getScreenHandler();
        int top = h.slots.size() - 36;      // container slots (player inventory is the last 36)
        int itemArea = top - 9;             // the bottom row holds the buttons

        boolean anyItems = false;
        for (int i = 0; i < itemArea; i++) {
            ItemStack st = h.getSlot(i).getStack();
            if (st.isEmpty()) continue;
            anyItems = true;
            if (st.isOf(target) && priceOk(st)) {
                click(h, i);
                state = State.WAIT_CONFIRM;
                waited = 0;
                wait = clickDelay.get();
                return;
            }
        }

        if (!anyItems) return; // page not loaded yet (or no listings: the timeout handles it)

        if (page + 1 >= maxPages.get()) { notFound("not in " + maxPages.get() + " pages"); return; }

        int next = top - 9 + nextPageColumn.get();
        if (next < 0 || next >= h.slots.size() || h.getSlot(next).getStack().isEmpty()) {
            notFound("last page reached");  // empty next-page button = end of the listings
            return;
        }
        click(h, next);
        page++;
        waited = 0;
        wait = clickDelay.get() * 2;
    }

    private void confirm(HandledScreen<?> screen) {
        ScreenHandler h = screen.getScreenHandler();
        int itemSlot = confirmItemSlot.get();
        int okSlot = confirmSlot.get();
        if (itemSlot >= h.slots.size() || okSlot >= h.slots.size()) { fail("confirm slots are out of range"); return; }

        if (!h.getSlot(itemSlot).getStack().isOf(target)) {
            fail("confirm window shows a different item");
            return;
        }
        click(h, okSlot);
        state = State.WAIT_DONE;
        waited = 0;
        wait = clickDelay.get();
    }

    private void click(ScreenHandler h, int slot) {
        mc.interactionManager.clickSlot(h.syncId, slot, 0, SlotActionType.PICKUP, mc.player);
    }

    /** The item is not on sale: close the window, leave this item alone for a while and let other missing items go first. */
    private void notFound(String why) {
        if (target != null) skippedUntil.put(target, System.currentTimeMillis() + skipSeconds.get() * 1000L);
        ChatUtils.warning("AutoBuild: " + (target == null ? "item" : target.getName().getString())
            + " not found (" + why + "); trying other items.");
        finish(40);
    }

    private void fail(String why) {
        ChatUtils.warning("AutoBuild: could not buy " + (target == null ? "item" : target.getName().getString()) + " (" + why + ").");
        finish(400); // 20 seconds before trying again
    }

    private void finish(int cooldownTicks) {
        if (mc.currentScreen != null && mc.player != null) mc.player.closeHandledScreen();
        state = State.IDLE;
        cooldown = cooldownTicks;
    }

    // ------------------------------------------------------------------ helpers

    private static boolean titleHas(HandledScreen<?> screen, List<String> words) {
        String title = screen.getTitle().getString().toLowerCase();
        for (String w : words) {
            if (!w.isBlank() && title.contains(w.toLowerCase())) return true;
        }
        return false;
    }

    private boolean priceOk(ItemStack stack) {
        double max = maxPrice.get();
        if (max <= 0) return true;

        LoreComponent lore = stack.get(DataComponentTypes.LORE);
        if (lore == null) return false;
        for (Text line : lore.lines()) {
            Matcher m = PRICE.matcher(line.getString());
            if (!m.find()) continue;
            double value;
            try {
                value = Double.parseDouble(m.group(1).replace(",", ""));
            } catch (NumberFormatException e) {
                return false;
            }
            String suffix = m.group(2);
            if (suffix != null) {
                switch (Character.toLowerCase(suffix.charAt(0))) {
                    case 'k' -> value *= 1_000;
                    case 'm' -> value *= 1_000_000;
                    case 'b' -> value *= 1_000_000_000;
                    default -> {}
                }
            }
            return value <= max;
        }
        return false;
    }
}
