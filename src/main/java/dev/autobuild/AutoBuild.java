package dev.autobuild;

import fi.dy.masa.litematica.world.SchematicWorldHandler;
import fi.dy.masa.litematica.world.WorldSchematic;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.DoubleSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.utils.player.FindItemResult;
import meteordevelopment.meteorclient.utils.player.InvUtils;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.BlockWithEntity;
import net.minecraft.block.Blocks;
import net.minecraft.block.FluidBlock;
import net.minecraft.block.ShapeContext;
import net.minecraft.item.BlockItem;
import net.minecraft.item.Item;
import net.minecraft.item.ItemPlacementContext;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.network.packet.c2s.play.PlayerInputC2SPacket;
import net.minecraft.network.packet.c2s.play.PlayerMoveC2SPacket;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.state.property.Properties;
import net.minecraft.state.property.Property;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.PlayerInput;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * AutoBuild: builds the schematic currently loaded in Litematica, one block at a time.
 *
 * How it works (all original code):
 *  1. Scans a small cube around the player for positions where the schematic wants a block
 *     and the world has air / a replaceable block.
 *  2. Orders them bottom-up, then nearest-first.
 *  3. For the chosen position, looks for a solid neighbour to click on. For every candidate
 *     (face, hit point, yaw, pitch) it asks the block itself what state it would produce
 *     (Block#getPlacementState) and keeps the first candidate that equals the schematic state.
 *  4. Turns the camera to that yaw/pitch, sends the look packet, selects the item and right-clicks.
 *
 * It never breaks blocks, never places outside vanilla reach, and pauses while you use the mouse.
 */
public class AutoBuild extends Module {
    private final SettingGroup sg = settings.getDefaultGroup();

    private final Setting<Double> range = sg.add(new DoubleSetting.Builder()
        .name("range").description("Maximum distance from your eyes to the clicked point.")
        .defaultValue(4.5).min(1.0).sliderMax(5.5).build());

    private final Setting<Integer> delay = sg.add(new IntSetting.Builder()
        .name("delay-ticks").description("Ticks to wait after each placement.")
        .defaultValue(3).min(1).sliderMax(20).build());

    private final Setting<Integer> pauseAfterManual = sg.add(new IntSetting.Builder()
        .name("pause-after-manual-ticks").description("Pause this long after you press attack or use.")
        .defaultValue(40).min(0).sliderMax(200).build());

    private final Setting<Boolean> useEasyplace = sg.add(new BoolSetting.Builder()
        .name("use-easyplace").description("Only choose where to place; Easyplace picks the item, direction and sneaking. "
            + "Enable Easyplace V2 with Direction: Auto, Rotation Spoofer and Litematica Smart Placement. Turn this off to let AutoBuild do everything itself.")
        .defaultValue(true).build());

    private final Setting<Boolean> pullFromInventory = sg.add(new BoolSetting.Builder()
        .name("pull-from-inventory").description("Move the needed block from the main inventory into the hotbar.")
        .visible(() -> !useEasyplace.get())
        .defaultValue(true).build());

    private final Setting<Integer> pullSlot = sg.add(new IntSetting.Builder()
        .name("pull-hotbar-slot").description("Hotbar slot (1-9) used when pulling blocks from the inventory.")
        .visible(() -> !useEasyplace.get())
        .defaultValue(9).range(1, 9).sliderRange(1, 9).build());

    private final Setting<Boolean> sneakOnInteractive = sg.add(new BoolSetting.Builder()
        .name("sneak-on-interactive").description("Sneak while placing against note blocks, chests, doors, buttons and similar, so they are not activated.")
        .visible(() -> !useEasyplace.get())
        .defaultValue(true).build());

    private final Setting<Boolean> swapBack = sg.add(new BoolSetting.Builder()
        .name("swap-back").description("Return to the previously selected slot after placing.")
        .visible(() -> !useEasyplace.get())
        .defaultValue(true).build());

    private static final float[] YAWS = {0f, 90f, 180f, 270f};   // south, west, north, east
    private static final float[] PITCHES = {0f, 90f, -90f};      // level, down, up
    private static final int MAX_ATTEMPTS_PER_POS = 4;

    private int timer;
    private int manualCooldown;
    private int remaining = -1;
    private int ticksSinceReset;
    private final Map<Long, Integer> attempts = new HashMap<>();
    private final AuctionBuyer buyer = new AuctionBuyer(settings.createGroup("Auto Buy"));
    private final Walker walker = new Walker(settings.createGroup("Auto Walk"));
    private Item missing;

    public AutoBuild() {
        super(AutoBuildAddon.CATEGORY, "auto-build", "Builds the schematic loaded in Litematica.");
    }

    @Override
    public void onActivate() {
        timer = 0;
        manualCooldown = 0;
        remaining = -1;
        attempts.clear();
        buyer.reset();
        walker.reset();
    }

    @Override
    public void onDeactivate() {
        walker.stop();
    }

    @Override
    public String getInfoString() {
        return remaining < 0 ? null : Integer.toString(remaining);
    }

    @EventHandler
    private void onTick(TickEvent.Pre event) {
        if (mc.player == null || mc.world == null || mc.interactionManager == null) return;

        // While buying from /ah the auction windows are open, so this has to run before the screen check.
        if (buyer.active()) { buyer.tick(); return; }
        buyer.coolDownTick();

        if (mc.currentScreen != null) return;

        if (++ticksSinceReset > 400) {
            attempts.clear();
            ticksSinceReset = 0;
        }

        if (mc.options.useKey.isPressed() || mc.options.attackKey.isPressed()) {
            manualCooldown = pauseAfterManual.get();
            walker.stop(); // the player took over
        }
        if (manualCooldown > 0) { manualCooldown--; return; }
        if (timer > 0) { timer--; return; }

        WorldSchematic schematic = SchematicWorldHandler.getSchematicWorld();
        if (schematic == null) { remaining = -1; return; }

        List<Target> targets = collectTargets(schematic);
        remaining = targets.size();

        missing = null;
        for (Target t : targets) {
            if (attempts.getOrDefault(t.pos.asLong(), 0) >= MAX_ATTEMPTS_PER_POS) continue;
            if (tryPlace(t)) {
                walker.stop();
                timer = delay.get();
                return;
            }
        }

        // Nothing could be placed because a block ran out: go and buy it.
        if (missing != null && buyer.ready()) {
            walker.stop();
            buyer.start(missing);
            return;
        }

        // Nothing to place from here: walk to the next unbuilt part of the schematic.
        walker.step(schematic,
            key -> attempts.getOrDefault(key, 0) >= MAX_ATTEMPTS_PER_POS,
            item -> InvUtils.find(item).found() || buyer.canBuy(item));
    }

    // ------------------------------------------------------------------ scanning

    private List<Target> collectTargets(WorldSchematic schematic) {
        List<Target> out = new ArrayList<>();
        Vec3d eye = mc.player.getEyePos();
        BlockPos base = mc.player.getBlockPos();
        int r = (int) Math.ceil(range.get()) + 1;
        double maxSq = (range.get() + 1.0) * (range.get() + 1.0);

        for (int dx = -r; dx <= r; dx++) {
            for (int dy = -r; dy <= r; dy++) {
                for (int dz = -r; dz <= r; dz++) {
                    BlockPos p = base.add(dx, dy, dz);
                    if (eye.squaredDistanceTo(Vec3d.ofCenter(p)) > maxSq) continue;

                    BlockState want = schematic.getBlockState(p);
                    if (want.isAir()) continue;
                    if (want.getBlock() instanceof FluidBlock) continue;

                    BlockState have = mc.world.getBlockState(p);
                    if (have.equals(want)) continue;   // already built
                    if (!have.isReplaceable()) continue; // something else is there; we never break blocks

                    out.add(new Target(p, want, eye.squaredDistanceTo(Vec3d.ofCenter(p))));
                }
            }
        }

        out.sort(Comparator.<Target>comparingInt(t -> t.pos.getY()).thenComparingDouble(t -> t.distSq));
        return out;
    }

    // ------------------------------------------------------------------ placing

    private boolean tryPlace(Target t) {
        Item item = t.want.getBlock().asItem();
        if (item == Items.AIR || !(item instanceof BlockItem)) return false;

        if (useEasyplace.get()) return placeViaEasyplace(t, item);

        Plan plan = plan(t, item);
        if (plan == null) return false;

        int slot = ensureInHotbar(item);
        if (slot == -1) {                      // do not have the block in the hotbar
            if (!InvUtils.find(item).found() && !buyer.isSkipped(item)) missing = item; // not anywhere else, and not given up on
            return false;
        }
        if (slot == -2) return true;           // moved an item this tick; place on a later tick

        attempts.merge(t.pos.asLong(), 1, Integer::sum);

        mc.player.setYaw(plan.yaw);
        mc.player.setPitch(plan.pitch);
        mc.player.networkHandler.sendPacket(new PlayerMoveC2SPacket.LookAndOnGround(
            plan.yaw, plan.pitch, mc.player.isOnGround(), mc.player.horizontalCollision));

        InvUtils.swap(slot, swapBack.get());
        if (plan.sneak) setSneak(true);
        BlockHitResult hit = new BlockHitResult(plan.hit, plan.face, plan.neighbour, false);
        ActionResult result = mc.interactionManager.interactBlock(mc.player, Hand.MAIN_HAND, hit);
        if (result.isAccepted()) mc.player.swingHand(Hand.MAIN_HAND);
        if (plan.sneak) setSneak(false);
        if (swapBack.get()) InvUtils.swapBack();
        return true;
    }

    /**
     * Easyplace mode: AutoBuild only picks the spot and the block to click. Easyplace hooks interactBlock, so it
     * selects the item, sets the direction (rotation spoofer + Litematica) and handles sneaking by itself.
     */
    private boolean placeViaEasyplace(Target t, Item item) {
        if (!InvUtils.find(item).found()) {            // not in the hotbar or inventory: nothing Easyplace could select
            if (!buyer.isSkipped(item)) missing = item;
            return false;
        }
        if (!mc.world.canPlace(t.want, t.pos, ShapeContext.of(mc.player))) return false; // e.g. you are standing in the spot

        Support s = findSupport(t.pos);
        if (s == null) return false;

        attempts.merge(t.pos.asLong(), 1, Integer::sum);
        BlockHitResult hit = new BlockHitResult(s.hit, s.face, s.neighbour, false);
        ActionResult result = mc.interactionManager.interactBlock(mc.player, Hand.MAIN_HAND, hit);
        if (result.isAccepted()) mc.player.swingHand(Hand.MAIN_HAND);
        return true;
    }

    /** The closest solid neighbour within reach; plain blocks are preferred over interactive ones. */
    private Support findSupport(BlockPos pos) {
        Vec3d eye = mc.player.getEyePos();
        Support best = null;
        double bestScore = Double.MAX_VALUE;

        for (Direction toNeighbour : Direction.values()) {
            BlockPos neighbour = pos.offset(toNeighbour);
            BlockState ns = mc.world.getBlockState(neighbour);
            if (ns.isReplaceable() || ns.getCollisionShape(mc.world, neighbour).isEmpty()) continue;

            Direction face = toNeighbour.getOpposite();
            Vec3d hit = Vec3d.ofCenter(neighbour).add(face.getOffsetX() * 0.5, face.getOffsetY() * 0.5, face.getOffsetZ() * 0.5);
            double dist = eye.distanceTo(hit);
            if (dist > range.get()) continue;

            double score = dist + (isInteractive(ns) ? 100 : 0);
            if (score < bestScore) {
                bestScore = score;
                best = new Support(neighbour, face, hit);
            }
        }
        return best;
    }

    /**
     * Sneak on: tells the server (input packet) and the client (so interactBlock skips the clicked block's own use action).
     * Sneak off: restores whatever the keyboard is really doing.
     */
    private void setSneak(boolean on) {
        PlayerInput real = mc.player.input.playerInput;
        boolean sneak = on || real.sneak();
        mc.player.networkHandler.sendPacket(new PlayerInputC2SPacket(new PlayerInput(
            real.forward(), real.backward(), real.left(), real.right(), real.jump(), sneak, real.sprint())));
        mc.player.setSneaking(sneak);
    }

    /** @return hotbar index 0-8, -1 if the player has none, -2 if an inventory move was issued. */
    private int ensureInHotbar(Item item) {
        FindItemResult inHotbar = InvUtils.findInHotbar(item);
        if (inHotbar.found()) return inHotbar.slot();

        if (!pullFromInventory.get()) return -1;
        FindItemResult anywhere = InvUtils.find(item);
        if (!anywhere.found()) return -1;

        InvUtils.move().from(anywhere.slot()).toHotbar(pullSlot.get() - 1);
        return -2;
    }

    // ------------------------------------------------------------------ planning

    private Plan plan(Target t, Item item) {
        Vec3d eye = mc.player.getEyePos();
        ItemStack stack = item.getDefaultStack();

        // Pass 0: ordinary blocks. Pass 1: interactive blocks (only with sneaking enabled).
        for (int pass = 0; pass < 2; pass++) {
            boolean interactivePass = pass == 1;
            if (interactivePass && !sneakOnInteractive.get()) break;

            for (Direction toNeighbour : Direction.values()) {
                BlockPos neighbour = t.pos.offset(toNeighbour);
                BlockState ns = mc.world.getBlockState(neighbour);
                if (ns.isReplaceable() || ns.getCollisionShape(mc.world, neighbour).isEmpty()) continue;
                if (isInteractive(ns) != interactivePass) continue;

                Direction face = toNeighbour.getOpposite(); // face of the neighbour that touches our target

                for (Vec3d hit : hitPoints(neighbour, face)) {
                    if (eye.distanceTo(hit) > range.get()) continue;
                    for (float pitch : PITCHES) {
                        for (float yaw : YAWS) {
                            BlockState produced = simulate(stack, hit, face, neighbour, yaw, pitch);
                            if (produced != null && matches(produced, t.want)) {
                                return new Plan(neighbour, face, hit, yaw, pitch, interactivePass);
                            }
                        }
                    }
                }
            }
        }
        return null;
    }

    /** Points on the clicked face. Side faces get a low and a high point so slabs/stairs can pick top or bottom. */
    private static List<Vec3d> hitPoints(BlockPos neighbour, Direction face) {
        Vec3d c = Vec3d.ofCenter(neighbour).add(face.getOffsetX() * 0.5, face.getOffsetY() * 0.5, face.getOffsetZ() * 0.5);
        List<Vec3d> pts = new ArrayList<>(2);
        if (face.getAxis().isHorizontal()) {
            pts.add(new Vec3d(c.x, neighbour.getY() + 0.25, c.z));
            pts.add(new Vec3d(c.x, neighbour.getY() + 0.75, c.z));
        } else {
            pts.add(c);
        }
        return pts;
    }

    /** Asks the block what state it would produce for this click, using a temporary camera rotation. */
    private BlockState simulate(ItemStack stack, Vec3d hit, Direction face, BlockPos neighbour, float yaw, float pitch) {
        float oldYaw = mc.player.getYaw();
        float oldPitch = mc.player.getPitch();
        mc.player.setYaw(yaw);
        mc.player.setPitch(pitch);
        try {
            BlockHitResult bhr = new BlockHitResult(hit, face, neighbour, false);
            ItemPlacementContext ctx = new ItemPlacementContext(mc.player, Hand.MAIN_HAND, stack, bhr);
            if (!ctx.canPlace()) return null;
            Block block = ((BlockItem) stack.getItem()).getBlock();
            return block.getPlacementState(ctx);
        } catch (Throwable ignored) {
            return null;
        } finally {
            mc.player.setYaw(oldYaw);
            mc.player.setPitch(oldPitch);
        }
    }

    /** Same block and same properties, except ones the player cannot control by placing. */
    private static boolean matches(BlockState got, BlockState want) {
        if (got.getBlock() != want.getBlock()) return false;
        for (Property<?> p : want.getProperties()) {
            if (p == Properties.WATERLOGGED || p == Properties.POWERED) continue;
            if (!got.get(p).equals(want.get(p))) return false;
        }
        return true;
    }

    private static boolean isInteractive(BlockState s) {
        Block b = s.getBlock();
        return b instanceof BlockWithEntity
            || s.isIn(BlockTags.DOORS) || s.isIn(BlockTags.TRAPDOORS) || s.isIn(BlockTags.BUTTONS)
            || s.isIn(BlockTags.FENCE_GATES) || s.isIn(BlockTags.BEDS) || s.isIn(BlockTags.ANVIL)
            || b == Blocks.LEVER || b == Blocks.CRAFTING_TABLE || b == Blocks.NOTE_BLOCK
            || b == Blocks.REPEATER || b == Blocks.COMPARATOR || b == Blocks.CAKE;
    }

    // ------------------------------------------------------------------ data

    private record Target(BlockPos pos, BlockState want, double distSq) {}

    private record Support(BlockPos neighbour, Direction face, Vec3d hit) {}

    private record Plan(BlockPos neighbour, Direction face, Vec3d hit, float yaw, float pitch, boolean sneak) {}
}
