package dev.agentnet.role;

import java.util.ArrayList;
import java.util.List;

import dev.agentnet.pathing.BlockSource;
import dev.agentnet.pathing.Rules;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * Crossbow carting, chained (the user, 2026-11-29: "chain carts like crazy", "x-bow carting", and how it is done: the
 * cart and the carter never on the same level; the fire where the bolt goes through it on its way to the cart: on the
 * lower ground in front of a cart below, against the step under a cart one block up, on the side of a planks block
 * under a cart high above).
 *
 * <p>No fixed layouts: for each cart it searches the real ground around the enemy's feet for a rail spot, a fire spot
 * and a shot, and flies the bolt the way the game does (AbstractArrow.stepMoveAndHit: the blocks the bolt passes
 * through on the way to what it hits act on it first, so a fire anywhere on that path lights it). A shot counts when
 * the bolt's path touches the fire, then reaches the cart, and no block stops it. From where it stands if it can, else
 * from a step nearby, or one block up on a block of its own (an "artificial ledge"). For a target high above or deep
 * below with no fire spot on the ground, a planks block under the cart: fire burns on the side of it.
 *
 * <p>The whole cart goes in one tick, in order: planks, rail, the carts (as many as the bolt goes through, Piercing
 * IV: five), the fire, the shot. Then the crossbow loads again (Quick Charge III: 10 ticks) and the next one.
 */
final class XbowCart {
    private enum St { OFF, CHARGE, READY, PILLAR }

    /** One cart: where everything goes and where to look for the shot. plank/plankOn null when none is needed. */
    private record Shot(BlockPos rail, boolean railThere, BlockPos fire, BlockPos fireOn, Direction fireFace,
                        BlockPos plank, BlockPos plankOn, Direction plankFace, float yaw, float pitch, int margin, double score) {}

    private St st = St.OFF;
    private int timer, total, chargedAt, shots, misses, noShot, pillarTries;
    int cooldown;
    String tactic = "";
    private BlockPos goal;
    private int goalAge;
    private Vec3 lastEnemy;
    private int lastEnemyId = -1;
    private double evx, evz;
    private long shotAt;
    private float hpBefore;
    private String lastPlanLog = "";
    private Shot diag;
    /** Where its own carts went (rail, when): those are not dodged or broken. */
    private final java.util.Deque<long[]> ownRails = new java.util.ArrayDeque<>();
    private int diagAt;

    boolean active() { return st != St.OFF; }

    // ------------------------------------------------------------------ the kit

    private static int slotOf(AgentHandle a, java.util.function.Predicate<ItemStack> p) {
        List<ItemStack> inv = a.inventory();
        for (int i = 0; i < inv.size(); i++) if (!inv.get(i).isEmpty() && p.test(inv.get(i))) return i;
        return -1;
    }
    private static int crossbow(AgentHandle a) { return slotOf(a, s -> s.getItem() == Items.CROSSBOW); }
    private static int planks(AgentHandle a) { return slotOf(a, s -> Gear.id(s).endsWith("_planks")); }
    private static boolean charged(ItemStack s) { var c = s.get(DataComponents.CHARGED_PROJECTILES); return c != null && !c.isEmpty(); }
    private static int carts(AgentHandle a) { int n = 0; for (ItemStack s : a.inventory()) if (s.getItem() == Items.TNT_MINECART) n += s.getCount(); return n; }

    /** A crossbow (loaded, or arrows for it), rails, a TNT minecart and flint and steel; not in rain (the fire and the bolt go out). */
    static boolean ready(AgentHandle a) {
        if (a.raining()) return false;
        int x = crossbow(a);
        if (x < 0 || CartPvp.railSlot(a) < 0 || CartPvp.cartSlot(a) < 0 || CartPvp.flintSlot(a) < 0) return false;
        return charged(a.inventory().get(x)) || CartPvp.arrows(a);
    }

    void start(AgentHandle a) {
        st = St.CHARGE; timer = 0; total = 0; chargedAt = -1; goal = null; noShot = 0; pillarTries = 0;
        a.log("§ccart: crossbow carting");
    }

    private void go(St s) { st = s; timer = 0; }

    private boolean stop(AgentHandle a, String why, int cool) {
        if (why != null) a.log("§ecart: " + why);
        if (st == St.CHARGE) a.releaseUse();
        st = St.OFF; cooldown = cool;
        if (a.isNavigating()) a.stopNavigation();
        return false;
    }

    // ------------------------------------------------------------------ one tick

    boolean tick(AgentHandle a, Seen enemy) {
        if (st == St.OFF) return false;
        timer++; total++;
        BlockSource w = a.openWorld();
        if (w == null) return stop(a, "no world data", 40);
        if (a.raining()) return stop(a, "rain: the fire and the bolt go out", 200);
        if (!ready(a)) return stop(a, "out of " + (CartPvp.cartSlot(a) < 0 ? "TNT minecarts" : CartPvp.railSlot(a) < 0 ? "rails" : CartPvp.flintSlot(a) < 0 ? "flint and steel" : "arrows"), 200);
        if (enemy.distance() > 28) return stop(a, enemy.name() + " got away", 20);
        if (lastEnemy != null && lastEnemyId == enemy.id()) {
            double mx = enemy.pos().x - lastEnemy.x, mz = enemy.pos().z - lastEnemy.z;
            if (mx * mx + mz * mz < 4) { evx += (mx - evx) * 0.35; evz += (mz - evz) * 0.35; }
        } else { evx = 0; evz = 0; }
        lastEnemy = enemy.pos(); lastEnemyId = enemy.id();
        report(a, enemy);
        if (diag != null && (total == diagAt + 1 || total == diagAt + 3)) { dev.agentnet.AgentNet.LOG.info("[{}] cart {} +{} ticks, the server: {}", a.name(), shots, total - diagAt, serverCart(a, diag, enemy)); if (total == diagAt + 3) diag = null; }
        arrangeHotbar(a);

        int x = crossbow(a);
        if (x >= 9) { if (st == St.CHARGE && timer > 1) a.releaseUse(); a.moveToHotbar(x, 0); timer = 0; return true; }
        boolean loaded = charged(a.inventory().get(x));

        switch (st) {
            case CHARGE -> {
                tactic = "loading the crossbow";
                if (loaded) { go(St.READY); break; }
                // 25 ticks to load, 5 fewer per Quick Charge level; let go once it's full (a tick or two over for the queue).
                int need = Math.max(5, 25 - 5 * Gear.level(a.inventory().get(x), Enchantments.QUICK_CHARGE)) + 2;
                if (timer == 1) { a.useHeldWith(x, a.yaw(), a.pitch()); chargedAt = 1; }
                else if (timer == need) a.releaseUse();
                else if (timer > need + 6) timer = 0; // it didn't take: again
                move(a, w, enemy, true);
                return true;
            }
            case PILLAR -> {
                tactic = "one block up on its own block";
                if (timer > 30) { goal = null; go(loaded ? St.READY : St.CHARGE); }
                else if (timer > 2 && !a.airborne() && a.y() >= goal.getY() - 0.05) { goal = null; go(loaded ? St.READY : St.CHARGE); }
                return true;
            }
            case READY -> {
                if (!loaded) { go(St.CHARGE); return true; }
                tactic = "cart on " + enemy.name();
                // Only standing still: knocked about, the server has it somewhere else and the bolt went wide (test 2026-11-29).
                Shot s = a.airborne() || a.horizontalSpeed() > 0.2 ? null : best(a, w, enemy, a.x(), a.y(), a.z());
                if (s != null && s.margin() >= 4) { fire(a, enemy, s, x); return true; }
                // Aggressive (the user: "cart is a very aggressive game mode"): no shot this tick and it is in reach, the sword
                // (the fight engine's crits; the crossbow stays loaded), else straight at it.
                if (enemy.distance() <= 3.3) { noShot++; return false; }
                move(a, w, enemy, false);
                if (++noShot % 100 == 0) a.log("§7cart: no cart shot at " + enemy.name() + " from here for " + noShot / 20 + " s");
                return true;
            }
            default -> {}
        }
        return true;
    }

    /** The cart: everything in one tick, in order. Then the crossbow loads again. */
    private void fire(AgentHandle a, Seen enemy, Shot s, int xb) {
        if (a.isNavigating()) a.stopNavigation();
        int pierce = Gear.level(a.inventory().get(xb), Enchantments.PIERCING);
        // One cart, two while there are plenty: more on one rail add next to nothing (the target is invulnerable for half a
        // second after the first blast, only a bigger roll counts), and five a shot spent 24 carts in 6 shots (test 2026-11-29).
        int want = Math.max(1, Math.min(pierce + 1, carts(a) >= 16 ? 2 : 1));
        if (s.plank() != null) { int p = planks(a); if (p >= 0 && p < 9) a.useOnWith(p, s.plankOn().getX(), s.plankOn().getY(), s.plankOn().getZ(), s.plankFace()); }
        if (!s.railThere()) { int r = CartPvp.railSlot(a); if (r < 9) a.useOnWith(r, s.rail().getX(), s.rail().getY() - 1, s.rail().getZ(), Direction.UP); }
        int placed = 0;
        List<ItemStack> inv = a.inventory();
        for (int i = 0; i < 9 && placed < want; i++) {
            if (inv.get(i).getItem() != Items.TNT_MINECART) continue;
            a.useOnWith(i, s.rail().getX(), s.rail().getY(), s.rail().getZ(), Direction.UP);
            placed++;
        }
        int f = CartPvp.flintSlot(a);
        if (f < 9) a.useOnWith(f, s.fireOn().getX(), s.fireOn().getY(), s.fireOn().getZ(), s.fireFace());
        a.useHeldWith(xb, s.yaw(), s.pitch());
        if (shotAt != 0) { dev.agentnet.AgentNet.LOG.info("[{}] cart blast {}: {} from {} to {} HP", a.name(), shots, enemy.name(), String.format("%.1f", hpBefore), String.format("%.1f", a.healthOf(enemy.id()))); }
        shots++;
        hpBefore = a.healthOf(enemy.id());
        shotAt = System.currentTimeMillis();
        String how = String.format("§ccart %d: %d cart%s at %s (%s), fire at %s%s, from %.1f %.1f %.1f (%+d levels), %d of 27 aim points hit",
                shots, placed, placed == 1 ? "" : "s", s.rail().toShortString(), s.railThere() ? "rail was there" : "new rail", s.fire().toShortString(),
                s.plank() != null ? " on the side of a planks block at " + s.plank().toShortString() : "", a.x(), a.y(), a.z(),
                (int) Math.floor(a.y() + 0.01) - s.rail().getY(), s.margin());
        a.log(how);
        goal = null; noShot = 0;
        diag = s; diagAt = total;
        ownRails.addLast(new long[]{s.rail().asLong(), System.currentTimeMillis()});
        while (ownRails.size() > 12) ownRails.removeFirst();
        go(St.CHARGE);
    }

    /** What the last blast took, a second after. */
    private void report(AgentHandle a, Seen enemy) {
        if (shotAt == 0 || System.currentTimeMillis() - shotAt < 1000) return;
        float now = a.healthOf(enemy.id());
        dev.agentnet.AgentNet.LOG.info("[{}] cart blast {}: {} from {} to {} HP", a.name(), shots, enemy.name(), String.format("%.1f", hpBefore), String.format("%.1f", now));
        if (!(now < hpBefore)) misses++;
        shotAt = 0;
    }

    // ------------------------------------------------------------------ the enemy's carts

    /**
     * An enemy TNT minecart near it (the user, 2026-11-29: "horrible at avoiding carts"): in reach, one sword hit breaks it
     * (a cart standing still is dropped as an item, it doesn't go off: MinecartTNT.destroy); out of reach but close, away
     * from it, out of the line. True when it did something this tick.
     */
    boolean defend(AgentHandle a) {
        long now = System.currentTimeMillis();
        Seen near = null;
        for (Seen s : a.entitiesNear(6)) {
            if (!s.name().equals("tnt_minecart")) continue;
            boolean ours = false;
            for (long[] r : ownRails) {
                if (now - r[1] > 3000) continue;
                BlockPos b = BlockPos.of(r[0]);
                if (b.distToCenterSqr(s.pos().x, s.pos().y + 0.3, s.pos().z) < 1.6 * 1.6) { ours = true; break; }
            }
            if (ours) continue;
            if (near == null || s.distance() < near.distance()) near = s;
        }
        if (near == null) return false;
        if (near.distance() <= 3.0) {
            int sw = -1;
            List<ItemStack> inv = a.inventory();
            for (int i = 0; i < 9; i++) { String id = Gear.id(inv.get(i)); if (id.endsWith("_sword") || id.endsWith("_axe") || id.endsWith("mace")) { sw = i; break; } }
            if (sw < 0) for (int i = 9; i < inv.size(); i++) { String id = Gear.id(inv.get(i)); if (id.endsWith("_sword") || id.endsWith("_axe")) { a.moveToHotbar(i, 8); sw = 8; break; } }
            a.lookAt(near.pos().x, near.pos().y + 0.35, near.pos().z);
            if (sw >= 0) a.attackWith(near.id(), sw); else a.attack(near.id());
            if (now - defendSaid > 2000) { defendSaid = now; a.log(String.format("§ecart: breaking an enemy cart %.1f blocks away", near.distance())); }
            if (st == St.CHARGE) timer = 0; // the swap cancelled the loading: again
            return true;
        }
        double dx = a.x() - near.pos().x, dz = a.z() - near.pos().z, l = Math.max(0.01, Math.hypot(dx, dz));
        if (a.isNavigating()) a.stopNavigation();
        a.stepToward(a.x() + dx / l * 2, a.z() + dz / l * 2);
        if (now - defendSaid > 2000) { defendSaid = now; a.log(String.format("§ecart: away from an enemy cart %.1f blocks off", near.distance())); }
        return true;
    }
    private long defendSaid;

    // ------------------------------------------------------------------ getting to a spot

    /** No shot from here: walk to the nearest spot that has one, or step up on a block (charging may go on meanwhile). */
    private void move(AgentHandle a, BlockSource w, Seen enemy, boolean charging) {
        double d = enemy.distance();
        if (d > 4.5) {
            goal = null;
            if (!a.isNavigating() || timer % 10 == 0) a.navigate((int) Math.floor(enemy.pos().x), (int) Math.floor(enemy.pos().y), (int) Math.floor(enemy.pos().z), 2);
            return;
        }
        if (goal != null) {
            boolean there = (int) Math.floor(a.x()) == goal.getX() && (int) Math.floor(a.z()) == goal.getZ() && Math.abs(a.y() - goal.getY()) < 0.6;
            if (there || ++goalAge > 60) goal = null;
            else { if (!a.isNavigating() && goalAge % 5 == 1) a.navigate(goal.getX(), goal.getY(), goal.getZ(), 0); return; }
        }
        if (timer % 10 != 0) return;
        if (!charging && best(a, w, enemy, a.x(), a.y(), a.z()) != null) return;
        int fx = (int) Math.floor(a.x()), fy = (int) Math.floor(a.y() + 0.01), fz = (int) Math.floor(a.z());
        BlockPos pick = null; double ps = Double.MAX_VALUE;
        List<int[]> cells = new ArrayList<>();
        for (int dx = -4; dx <= 4; dx++) for (int dz = -4; dz <= 4; dz++) for (int dy = -2; dy <= 2; dy++) if (Math.abs(dx) + Math.abs(dz) <= 6 && (dx != 0 || dz != 0 || dy != 0)) cells.add(new int[]{dx, dy, dz});
        cells.sort(java.util.Comparator.comparingInt(c -> Math.abs(c[0]) + Math.abs(c[2]) + Math.abs(c[1]) * 2));
        int tried = 0;
        for (int[] c : cells) {
            int dx = c[0], dy = c[1], dz = c[2];
            int sx = fx + dx, sy = fy + dy, sz = fz + dz;
            if (!stand(w, sx, sy, sz)) continue;
            if (pick != null && Math.abs(dx) + Math.abs(dz) + Math.abs(dy) * 1.5 > ps) break;
            if (++tried > 40) break;
            double ex = enemy.pos().x - (sx + 0.5), ez = enemy.pos().z - (sz + 0.5);
            double ed = Math.hypot(ex, ez);
            if (ed < 1.5 || ed > 4.5) continue;
            Shot s = best(a, w, enemy, sx + 0.5, sy, sz + 0.5);
            if (s == null) continue;
            double cost = Math.abs(dx) + Math.abs(dz) + Math.abs(dy) * 1.5 + s.score() + ed;
            if (cost < ps) { ps = cost; pick = new BlockPos(sx, sy, sz); }
        }
        // One block up on its own block: a cart on the ground in front then has the level between them.
        boolean canPillar = !charging && pillarTries < 3 && stand(w, fx, fy + 1, fz) && open(w, fx, fy + 2, fz) && hasBlock(a);
        if (canPillar) {
            Shot up = best(a, w, enemy, a.x(), fy + 1.0, a.z());
            if (up != null && (pick == null || up.score() + 2 < ps)) {
                a.log("§7cart: stepping up on a block of its own (the cart is on its level)");
                if (a.isNavigating()) a.stopNavigation();
                pillarTries++;
                if (a.pillarUp()) { goal = new BlockPos(fx, fy + 1, fz); go(St.PILLAR); }
                return;
            }
        }
        if (pick != null) {
            goal = pick; goalAge = 0;
            String l = "§7cart: going to " + pick.toShortString() + " for a shot";
            if (!l.equals(lastPlanLog)) { a.log(l); lastPlanLog = l; }
            a.navigate(pick.getX(), pick.getY(), pick.getZ(), 0);
        } else if (!a.isNavigating() || timer % 20 == 0) {
            // Nothing in range: closer, to 3 blocks.
            a.navigate((int) Math.floor(enemy.pos().x), (int) Math.floor(enemy.pos().y), (int) Math.floor(enemy.pos().z), 2);
        }
    }

    private static boolean hasBlock(AgentHandle a) {
        for (ItemStack s : a.inventory()) {
            String id = Gear.id(s);
            if (id.equals("minecraft:cobblestone") || id.equals("minecraft:cobbled_deepslate") || id.equals("minecraft:dirt")
                    || id.equals("minecraft:netherrack") || id.equals("minecraft:stone") || id.endsWith("_planks")) return true;
        }
        return false;
    }

    /** The carts, rail, flint and steel, planks and crossbow in the hotbar (TNT minecarts don't stack: one slot each). */
    private void arrangeHotbar(AgentHandle a) {
        if (total % 4 != 1) return;
        List<ItemStack> inv = a.inventory();
        int sel = a.selectedSlot();
        java.util.Set<Integer> keep = new java.util.HashSet<>();
        int[] need = {crossbow(a), CartPvp.railSlot(a), CartPvp.flintSlot(a), planks(a)};
        for (int n : need) if (n >= 0 && n < 9) keep.add(n);
        for (int n : need) {
            if (n < 9) continue;
            int free = freeSlot(a, keep, sel);
            if (free < 0) return;
            a.moveToHotbar(n, free); keep.add(free);
            return; // one swap at a time: the inventory list is stale after it
        }
        int inHot = 0;
        for (int i = 0; i < 9; i++) if (inv.get(i).getItem() == Items.TNT_MINECART) { inHot++; keep.add(i); }
        if (inHot >= 5) return;
        for (int i = 9; i < inv.size(); i++) {
            if (inv.get(i).getItem() != Items.TNT_MINECART) continue;
            int free = freeSlot(a, keep, sel);
            if (free < 0) return;
            a.moveToHotbar(i, free);
            return;
        }
    }

    /** A hotbar slot to put something in: an empty one, else one with nothing the cart needs (never the held one). */
    private static int freeSlot(AgentHandle a, java.util.Set<Integer> keep, int sel) {
        List<ItemStack> inv = a.inventory();
        for (int i = 0; i < 9; i++) if (i != sel && !keep.contains(i) && inv.get(i).isEmpty()) return i;
        for (int i = 8; i >= 0; i--) if (i != sel && !keep.contains(i) && inv.get(i).getItem() != Items.TNT_MINECART) return i;
        return -1;
    }

    // ------------------------------------------------------------------ the search

    private static boolean solid(BlockState s) { return s != null && !s.isAir() && !Rules.canWalkThrough(s) && s.getFluidState().isEmpty(); }
    private static boolean solid(BlockSource w, int x, int y, int z) { return solid(w.get(x, y, z)); }
    private static boolean open(BlockSource w, int x, int y, int z) { BlockState s = w.get(x, y, z); return s != null && (s.isAir() || Rules.canWalkThrough(s)) && s.getFluidState().isEmpty(); }
    private static boolean air(BlockSource w, int x, int y, int z) { BlockState s = w.get(x, y, z); return s != null && s.isAir(); }
    /** Room for a block to go in (air, grass, flowers, snow layer...). */
    private static boolean replaceable(BlockSource w, int x, int y, int z) { BlockState s = w.get(x, y, z); return s != null && (s.isAir() || s.canBeReplaced()) && s.getFluidState().isEmpty(); }
    private static boolean floor(BlockSource w, int x, int y, int z) { BlockState s = w.get(x, y, z); return s != null && Rules.canStandOn(s) && s.getFluidState().isEmpty() && !s.is(net.minecraft.tags.BlockTags.LEAVES); }
    private static boolean flammable(BlockState s) { return s != null && !s.isAir() && s.ignitedByLava(); }
    private static boolean stand(BlockSource w, int x, int y, int z) { return floor(w, x, y - 1, z) && open(w, x, y, z) && open(w, x, y + 1, z); }

    private static final Direction[] SIDES = {Direction.NORTH, Direction.SOUTH, Direction.WEST, Direction.EAST};

    /**
     * The best cart shot from feet (fx, fy, fz), or null. Rail spots: the enemy's own block and the 8 around it, on the
     * ground there (or on a planks block it puts there); fire spots: the 26 blocks around the rail; each checked by
     * flying the bolt.
     */
    private Shot best(AgentHandle a, BlockSource w, Seen enemy, double fx, double fy, double fz) {
        double eyeY = fy + 1.62;
        Vec3 start = new Vec3(fx, fy + 1.52, fz); // the bolt starts 0.1 under the eyes
        Vec3 ep = enemy.pos().add(evx * 2, 0, evz * 2);
        int ex = (int) Math.floor(ep.x), ez = (int) Math.floor(ep.z);
        int ey = (int) Math.floor(enemy.pos().y + 0.01);
        // In the air: the ground under it, 5 down at most.
        for (int k = 0; k < 5 && !floor(w, ex, ey - 1, ez) && open(w, ex, ey - 1, ez); k++) ey--;
        int ax = (int) Math.floor(fx), ay = (int) Math.floor(fy + 0.01), az = (int) Math.floor(fz);
        boolean hasPlanks = planks(a) >= 0;
        int xb = crossbow(a);
        int pierce = xb >= 0 ? Gear.level(a.inventory().get(xb), Enchantments.PIERCING) : 0;
        Shot best = null;
        for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) for (int dy = 1; dy >= -1; dy--) {
            int rx = ex + dx, ry = ey + dy, rz = ez + dz;
            if (rx == ax && rz == az && (ry == ay || ry == ay + 1 || ry == ay - 1)) continue; // its own block
            if (a.spawnProtected(rx, rz)) continue;
            BlockState at = w.get(rx, ry, rz);
            if (at == null) continue;
            boolean railThere = at.is(net.minecraft.tags.BlockTags.RAILS);
            if (!railThere && !replaceable(w, rx, ry, rz)) continue;
            if (!open(w, rx, ry + 1, rz) && !railThere) continue;
            BlockPos plank = null, plankOn = null; Direction plankFace = null;
            if (!railThere && !floor(w, rx, ry - 1, rz)) {
                // A planks block under it, against a block next to that spot.
                if (!hasPlanks || !replaceable(w, rx, ry - 1, rz) || rx == ax && rz == az) continue;
                for (Direction d : Direction.values()) {
                    if (d == Direction.UP) continue;
                    int nx = rx + d.getStepX(), ny = ry - 1 + d.getStepY(), nz = rz + d.getStepZ();
                    if (solid(w, nx, ny, nz)) { plank = new BlockPos(rx, ry - 1, rz); plankOn = new BlockPos(nx, ny, nz); plankFace = d.getOpposite(); break; }
                }
                if (plank == null) continue;
                if (inBox(enemy.pos(), plank) || inBox(new Vec3(fx, fy, fz), plank)) continue;
                if (eyeDist(fx, eyeY, fz, plankOn) > 5.0) continue;
            }
            int heightDiff = ay - ry;
            if (heightDiff == 0) continue; // the cart never on its own level (the user: "there has to be a height difference")
            BlockPos rail = new BlockPos(rx, ry, rz);
            if (eyeDist(fx, eyeY, fz, rail.below()) > 5.0) continue;
            if (friendNear(a, rail)) continue;
            // Its own blast: never closer than 3 blocks (from 2 its own carts took it from 20 to 8, test 2026-11-29).
            if (rail.distToCenterSqr(fx, fy + 0.9, fz) < 3.0 * 3.0) continue;
            double enemyOff = Math.hypot(rx + 0.5 - ep.x, rz + 0.5 - ep.z) + Math.abs(ry - enemy.pos().y) * 0.5;
            double self = -1;
            double lx = rx + 0.5 - start.x, ly = ry + 0.4 - start.y, lz = rz + 0.5 - start.z, ll = lx * lx + ly * ly + lz * lz;
            for (int fdx = -1; fdx <= 1; fdx++) for (int fdz = -1; fdz <= 1; fdz++) for (int fdy = -1; fdy <= 1; fdy++) {
                if (fdx == 0 && fdz == 0) continue;
                int qx = rx + fdx, qy = ry + fdy, qz = rz + fdz;
                // Not in its own body, nor where the planks go.
                if (qx == ax && qz == az && (qy == ay || qy == ay + 1)) continue;
                if (plank != null && qx == plank.getX() && qy == plank.getY() && qz == plank.getZ()) continue;
                if (!air(w, qx, qy, qz)) continue;
                // The fire on the floor there, or on the side of something that burns (or of our planks).
                BlockPos on = null; Direction face = null;
                if (floor(w, qx, qy - 1, qz)) { on = new BlockPos(qx, qy - 1, qz); face = Direction.UP; }
                else for (Direction d : SIDES) {
                    int nx = qx + d.getStepX(), nz = qz + d.getStepZ();
                    boolean ours = plank != null && nx == plank.getX() && qy == plank.getY() && nz == plank.getZ();
                    if (ours || flammable(w.get(nx, qy, nz))) { on = new BlockPos(nx, qy, nz); face = d.getOpposite(); break; }
                }
                if (on == null || eyeDist(fx, eyeY, fz, on) > 5.0) continue;
                BlockPos fire = new BlockPos(qx, qy, qz);
                // Nowhere near the line to the cart: skip the flying.
                double ox = qx + 0.5 - start.x, oy = qy + 0.5 - start.y, oz = qz + 0.5 - start.z;
                double tt = Math.max(0, Math.min(1, (ox * lx + oy * ly + oz * lz) / ll));
                double gx = ox - lx * tt, gy = oy - ly * tt, gz = oz - lz * tt;
                if (gx * gx + gy * gy + gz * gz > 1.3 * 1.3) continue;
                int[] hits = new int[1];
                float[] aim = aim(w, start, rail, fire, plank, enemy.pos(), pierce, hits);
                if (aim == null) continue;
                if (self < 0) self = 3 * Math.max(0, 8 - Math.sqrt(rail.distToCenterSqr(fx, fy + 0.9, fz))) * CartPvp.exposureOf(w, fx, fy, fz, rail);
                double score = enemyOff * 3 + self + (plank != null ? 2 : 0) - Math.min(hits[0], 10) * 0.3 + (railThere ? -1 : 0);
                if (best == null || score < best.score())
                    best = new Shot(rail, railThere, fire, on, face, plank, plankOn, plankFace, aim[0], aim[1], hits[0], score);
            }
        }
        return best;
    }

    private static boolean inBox(Vec3 feet, BlockPos b) {
        return feet.x + 0.3 > b.getX() && feet.x - 0.3 < b.getX() + 1 && feet.z + 0.3 > b.getZ() && feet.z - 0.3 < b.getZ() + 1
                && feet.y + 1.8 > b.getY() && feet.y < b.getY() + 1;
    }

    private static double eyeDist(double x, double y, double z, BlockPos b) { return Math.sqrt(b.distToCenterSqr(x, y, z)); }

    /**
     * The facing for the shot (yaw, pitch), or null: 27 points over the cart tried, the bolt flown for each, the one in
     * the middle of those that work. hits[0]: how many worked.
     */
    private static float[] aim(BlockSource w, Vec3 start, BlockPos rail, BlockPos fire, BlockPos plank, Vec3 enemy, int pierce, int[] hits) {
        double cx = rail.getX() + 0.5, cz = rail.getZ() + 0.5, cy = rail.getY();
        List<double[]> ok = new ArrayList<>();
        for (int i = -1; i <= 1; i++) for (int k = -1; k <= 1; k++) for (int j = 0; j < 3; j++) {
            double tx = cx + i * 0.3, tz = cz + k * 0.3, ty = cy + 0.2 + j * 0.2;
            double dx = tx - start.x, dy = ty - start.y, dz = tz - start.z;
            double h = Math.sqrt(dx * dx + dz * dz);
            float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
            float pitch = (float) -Math.toDegrees(Math.atan2(dy, h));
            if (fly(w, start, yaw, pitch, rail, fire, plank, enemy, pierce)) ok.add(new double[]{yaw, pitch, i, k, j});
        }
        hits[0] = ok.size();
        if (ok.isEmpty()) return null;
        double[] pick = null; int bestN = -1;
        for (double[] o : ok) {
            int n = 0;
            for (double[] p : ok) if (Math.abs(p[2] - o[2]) + Math.abs(p[3] - o[3]) + Math.abs(p[4] - o[4]) <= 1) n++;
            if (n > bestN) { bestN = n; pick = o; }
        }
        return new float[]{(float) pick[0], (float) pick[1]};
    }

    /**
     * The bolt as the game flies it: 3.15 blocks a tick from 0.1 under the eyes, air drag 0.99, gravity 0.05; stopped by
     * the first block with a collision box; lit by a fire its 0.5 box passes through; hits the cart (its box, 0.3 of
     * margin) and must be alight by then. Without Piercing the enemy, if in the way, takes the bolt first.
     */
    private static boolean fly(BlockSource w, Vec3 start, float yaw, float pitch, BlockPos rail, BlockPos fire, BlockPos plank, Vec3 enemy, int pierce) {
        double yr = Math.toRadians(yaw), pr = Math.toRadians(pitch);
        double vx = -Math.sin(yr) * Math.cos(pr) * 3.15, vy = -Math.sin(pr) * 3.15, vz = Math.cos(yr) * Math.cos(pr) * 3.15;
        double px = start.x, py = start.y, pz = start.z;
        double m = 0; // ProjectileUtil.computeMargin: 0 for a bolt's first ticks (0.3 only after 8): the real box
        double x0 = rail.getX() + 0.01 - m, x1 = rail.getX() + 0.99 + m, y0 = rail.getY() + 0.0625 - m, y1 = rail.getY() + 0.7625 + m, z0 = rail.getZ() + 0.01 - m, z1 = rail.getZ() + 0.99 + m;
        boolean lit = false;
        for (int t = 0; t < 4; t++) {
            double len = Math.sqrt(vx * vx + vy * vy + vz * vz);
            int n = Math.max(1, (int) Math.ceil(len / 0.08));
            for (int s = 1; s <= n; s++) {
                double qx = px + vx * s / n, qy = py + vy * s / n, qz = pz + vz * s / n;
                // The fire: the bolt's box (0.5 wide, 0.5 tall from its position) touching that block.
                if (!lit && qx + 0.25 > fire.getX() && qx - 0.25 < fire.getX() + 1 && qz + 0.25 > fire.getZ() && qz - 0.25 < fire.getZ() + 1
                        && qy + 0.5 > fire.getY() && qy < fire.getY() + 1) lit = true;
                if (qx > x0 && qx < x1 && qy > y0 && qy < y1 && qz > z0 && qz < z1) return lit;
                if (pierce == 0 && Math.abs(qx - enemy.x) < 0.6 && Math.abs(qz - enemy.z) < 0.6 && qy > enemy.y - 0.3 && qy < enemy.y + 2.1) return false;
                int bx = (int) Math.floor(qx), by = (int) Math.floor(qy), bz = (int) Math.floor(qz);
                if (plank != null && bx == plank.getX() && by == plank.getY() && bz == plank.getZ()) return false;
                if (bx == rail.getX() && by == rail.getY() && bz == rail.getZ()) continue;
                if (solid(w, bx, by, bz)) return false;
            }
            px += vx; py += vy; pz += vz;
            vx *= 0.99; vy *= 0.99; vz *= 0.99;
            vy -= 0.05;
        }
        return false;
    }

    /** Our own world only: what is at the rail and the fire spot right after the shot, the carts and bolts there, the target. */
    private static String serverCart(AgentHandle a, Shot s, Seen enemy) {
        try {
            var srv = net.minecraft.client.Minecraft.getInstance().getSingleplayerServer();
            if (srv == null) return "(not our own world)";
            var p = srv.getPlayerList().getPlayerByName(a.name());
            if (p == null) return "(no such player)";
            var lvl = p.level();
            var box = new net.minecraft.world.phys.AABB(s.rail()).inflate(3);
            var cl = lvl.getEntitiesOfClass(net.minecraft.world.entity.vehicle.minecart.MinecartTNT.class, box);
            int carts = cl.size();
            StringBuilder cs = new StringBuilder();
            for (var c : cl) cs.append(String.format(" cart box %.2f..%.2f y %.2f..%.2f", c.getBoundingBox().minX, c.getBoundingBox().maxX, c.getBoundingBox().minY, c.getBoundingBox().maxY));
            StringBuilder arrows = new StringBuilder();
            for (var ar : lvl.getEntitiesOfClass(net.minecraft.world.entity.projectile.arrow.AbstractArrow.class, new net.minecraft.world.phys.AABB(s.rail()).inflate(8)))
                if (ar.getOwner() == p) arrows.append(String.format(" bolt at %.1f %.1f %.1f %s%s", ar.getX(), ar.getY(), ar.getZ(), ar.isOnFire() ? "burning" : "not burning", ar.getDeltaMovement().lengthSqr() < 0.01 ? " (stopped)" : "") + String.format(" v %.2f %.2f %.2f age %d", ar.getDeltaMovement().x, ar.getDeltaMovement().y, ar.getDeltaMovement().z, ar.tickCount));
            var t = srv.getPlayerList().getPlayerByName(enemy.name());
            return String.format("aim sent %.1f %.1f, server facing %.1f %.1f, at %.2f %.2f %.2f, held %s; ", s.yaw(), s.pitch(), p.getYRot(), p.getXRot(), p.getX(), p.getY(), p.getZ(), p.getMainHandItem().getItem()) + String.format("own HP %.1f, rail block %s, fire block %s, %d TNT carts near%s,%s; %s at %s, %.1f HP", p.getHealth(), lvl.getBlockState(s.rail()).getBlock().getName().getString(),
                    lvl.getBlockState(s.fire()).getBlock().getName().getString(), carts, cs, arrows.length() == 0 ? " no bolt" : arrows,
                    enemy.name(), t == null ? "?" : String.format("%.1f %.1f %.1f", t.getX(), t.getY(), t.getZ()), t == null ? Float.NaN : t.getHealth());
        } catch (RuntimeException e) { return "(" + e + ")"; }
    }

    /** One of ours (an agent, a friendly player not in creative or spectator) within 5 blocks of the cart. */
    private static boolean friendNear(AgentHandle a, BlockPos cart) {
        var me = net.minecraft.client.Minecraft.getInstance().player;
        for (Seen s : a.entitiesNear(40)) {
            if (!s.player() || a.isEnemy(s.name()) || s.name().equalsIgnoreCase(a.name())) continue;
            if (me != null && me.getName().getString().equalsIgnoreCase(s.name()) && (me.isCreative() || me.isSpectator())) continue;
            if (cart.distToCenterSqr(s.pos().x, s.pos().y, s.pos().z) <= 5 * 5) return true;
        }
        return false;
    }
}
