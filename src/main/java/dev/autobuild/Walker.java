package dev.autobuild;

import fi.dy.masa.litematica.world.WorldSchematic;
import meteordevelopment.meteorclient.pathing.PathManagers;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.utils.player.ChatUtils;
import net.minecraft.block.BlockState;
import net.minecraft.block.FluidBlock;
import net.minecraft.client.MinecraftClient;
import net.minecraft.item.BlockItem;
import net.minecraft.item.Item;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

import java.util.HashMap;
import java.util.Map;
import java.util.function.LongPredicate;
import java.util.function.Predicate;

/**
 * Walks the player to the next part of the schematic that still has to be built.
 *
 * Walking itself is done by Meteor's path manager (Baritone). If no pathing backend is installed,
 * nothing moves. The search for the next spot is spread over many ticks so it never freezes the game.
 *
 * Picking order: lowest layer first, nearest first inside the layer, the same order AutoBuild places in.
 * A spot is only chosen if it touches a real block (so it can be placed) and the player has, or can buy,
 * the block it needs.
 */
public class Walker {
    private final MinecraftClient mc = MinecraftClient.getInstance();

    private final Setting<Boolean> autoWalk;
    private final Setting<Integer> radius;
    private final Setting<Integer> scanBudget;

    // sweep state
    private boolean sweeping;
    private BlockPos origin;
    private int side;
    private long index;
    private long total;
    private BlockPos best;
    private long bestScore;

    // walking state
    private BlockPos goal;
    private int graceTicks;
    private int cooldown;
    private boolean completeNotified;
    private final Map<Long, Integer> failedGoals = new HashMap<>();

    public Walker(SettingGroup sg) {
        autoWalk = sg.add(new BoolSetting.Builder()
            .name("auto-walk").description("Walk to the next unbuilt part of the schematic when nothing is in reach. Needs Baritone (Meteor's path manager).")
            .defaultValue(false).build());

        radius = sg.add(new IntSetting.Builder()
            .name("search-radius").description("How far around you to look for the next block to build.")
            .defaultValue(48).range(8, 96).sliderRange(8, 96).build());

        scanBudget = sg.add(new IntSetting.Builder()
            .name("scan-budget-per-tick").description("Positions checked per tick while searching. Lower it if the game stutters.")
            .defaultValue(30000).min(2000).sliderMax(100000).build());
    }

    public void reset() {
        stop();
        sweeping = false;
        best = null;
        cooldown = 0;
        completeNotified = false;
        failedGoals.clear();
    }

    /** Stops walking (called whenever AutoBuild is about to place, buy, or the player takes over). */
    public void stop() {
        if (goal != null) {
            PathManagers.get().stop();
            goal = null;
        }
    }

    /**
     * One tick of the walker; call it when there was nothing to place.
     *
     * @param blocked     positions AutoBuild has given up on
     * @param obtainable  whether the player has, or can buy, an item
     */
    public void step(WorldSchematic schematic, LongPredicate blocked, Predicate<Item> obtainable) {
        if (!autoWalk.get() || mc.player == null || mc.world == null) return;
        if (cooldown > 0) { cooldown--; return; }

        if (goal != null) {
            if (PathManagers.get().isPathing()) { graceTicks = 0; return; }
            if (++graceTicks < 10) return;       // give the path manager a moment to start or finish
            failedGoals.merge(goal.asLong(), 1, Integer::sum); // reached, or could not get there
            goal = null;
        }

        if (!sweeping) startSweep();
        runSweep(schematic, blocked, obtainable);
    }

    // ------------------------------------------------------------------ search

    private void startSweep() {
        int r = radius.get();
        origin = mc.player.getBlockPos().add(-r, -r, -r);
        side = 2 * r + 1;
        total = (long) side * side * side;
        index = 0;
        best = null;
        bestScore = Long.MAX_VALUE;
        sweeping = true;
    }

    private void runSweep(WorldSchematic schematic, LongPredicate blocked, Predicate<Item> obtainable) {
        BlockPos me = mc.player.getBlockPos();
        long end = Math.min(total, index + scanBudget.get());

        while (index < end) {
            int x = (int) (index % side);
            int y = (int) ((index / side) % side);
            int z = (int) (index / ((long) side * side));
            index++;

            BlockPos p = origin.add(x, y, z);
            BlockState want = schematic.getBlockState(p);
            if (want.isAir() || want.getBlock() instanceof FluidBlock) continue;

            BlockState have = mc.world.getBlockState(p);
            if (have.equals(want) || !have.isReplaceable()) continue;

            long key = p.asLong();
            if (blocked.test(key) || failedGoals.getOrDefault(key, 0) >= 2) continue;

            Item item = want.getBlock().asItem();
            if (item == Items.AIR || !(item instanceof BlockItem)) continue;
            if (!obtainable.test(item)) continue;
            if (!hasSupport(p)) continue;

            long score = (long) p.getY() * 100_000_000L + (long) p.getSquaredDistance(me);
            if (score < bestScore) {
                bestScore = score;
                best = p;
            }
        }

        if (index < total) return;
        sweeping = false;

        if (best == null) {
            cooldown = 100; // nothing to do right now; look again in 5 seconds
            if (!completeNotified) {
                ChatUtils.info("AutoBuild: nothing left to build within " + radius.get() + " blocks.");
                completeNotified = true;
            }
            return;
        }

        completeNotified = false;
        goal = best;
        graceTicks = 0;
        PathManagers.get().moveTo(goal, false);
    }

    /** A spot can only be placed if it touches a real block. */
    private boolean hasSupport(BlockPos p) {
        for (Direction d : Direction.values()) {
            BlockPos n = p.offset(d);
            BlockState s = mc.world.getBlockState(n);
            if (!s.isReplaceable() && !s.getCollisionShape(mc.world, n).isEmpty()) return true;
        }
        return false;
    }
}
