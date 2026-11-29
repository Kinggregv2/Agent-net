package dev.agentnet.role;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import dev.agentnet.bus.AgentBus;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;

/**
 * Cleanup crew: first where a player just died (its whole inventory is on the ground there, {@link LootSpots}), then
 * any other items lying on the ground (what mobs dropped, what fell off a tunnel, loads nobody came
 * back for) and picks them up. Its load goes to the storage keeper (dropped at the keeper's feet, who puts it in the
 * chests); with no keeper online, a distributor is called to collect it, as for any gatherer.
 */
final class PickupModule extends GathererModule {
    /** As far as it can see items (the server sends them out to about 6 chunks). */
    private static final int SEARCH = 96;
    private enum State { LOOK, FETCH, DELIVER }

    private State state = State.LOOK;
    private Vec3 item;
    private int timer, idle, dropTicks;
    private final Map<Long, Integer> gaveUp = new HashMap<>();
    private int ticks;
    private String status = "looking for items on the ground";
    private LootSpots.Spot lastSpot;

    @Override public void onStart(AgentHandle a) { a.keepWorld(true); }
    @Override public void onStop(AgentHandle a) { a.keepWorld(false); if (a.isNavigating()) a.stopNavigation(); }
    @Override public String status() { return status; }
    /** A long while with nothing on the ground and nothing to bring in. */
    @Override public boolean idle() { return state == State.LOOK && idle > 30; }

    /** Who takes its load: the nearest distributor, who hands the soldiers what they lack from it (the user, 2026-11-21:
     *  "the cleanup crew should hand this to the distributor for the distributor to distribute it amongst the soldiers").
     *  The keeper only when no distributor is about. */
    private static AgentHandle keeper(AgentHandle a) {
        var d = AgentBus.closest(Role.DISTRIBUTOR, a);
        if (d.isPresent() && d.get().isOnline() && AgentHandle.sameDim(d.get().dimension(), a.dimension())) return d.get();
        var k = AgentBus.closest(Role.KEEPER, a);
        return k.isPresent() && k.get().isOnline() && AgentHandle.sameDim(k.get().dimension(), a.dimension()) ? k.get() : null;
    }

    /** A keeper to take the load: no distributor called. */
    @Override protected boolean carriesHome(AgentHandle a) { return keeper(a) != null; }

    private int loose(AgentHandle a) {
        Set<Integer> keep = keepSlots(a);
        List<ItemStack> inv = a.inventory();
        int n = 0;
        for (int i = 0; i < inv.size(); i++) if (!inv.get(i).isEmpty() && !keep.contains(i)) n++;
        return n;
    }

    /** Something a soldier needs (totems, armor, weapons, golden apples, rockets, an elytra): taken over at once, not at half full. */
    private boolean warLoot(AgentHandle a) {
        java.util.Set<Integer> keep = keepSlots(a);
        java.util.List<ItemStack> inv = a.inventory();
        for (int i = 0; i < inv.size(); i++) if (!keep.contains(i) && DistributorModule.soldierItem(Gear.id(inv.get(i)))) return true;
        return false;
    }

    /** The block to stand in under this point: down to the first solid block (8 at most), one above it. */
    private static int[] ground(AgentHandle a, Vec3 p) {
        int x = (int) Math.floor(p.x), y = (int) Math.floor(p.y), z = (int) Math.floor(p.z);
        if (a.openWorld() instanceof dev.agentnet.pathing.BlockView w)
            for (int dy = 0; dy < 8; dy++) { var s = w.get(x, y - dy - 1, z); if (s != null && !s.isAir() && !s.canBeReplaced()) return new int[]{x, y - dy, z}; }
        return new int[]{x, y, z};
    }

    private static long key(Vec3 v) { return ((long) Math.floor(v.x) << 32) ^ ((long) Math.floor(v.z) & 0xffffffffL) ^ ((long) Math.floor(v.y) << 52); }

    @Override
    protected void work(AgentHandle a) {
        ticks++;
        timer++;
        switch (state) {
            case LOOK -> {
                if (ticks % 10 != 0) return;
                gaveUp.values().removeIf(t -> ticks - t > 20 * 300);
                // Everything it can carry first, then one trip to the distributor (the user, 2026-11-29: "it should pick up items until
                // its inventory is full, then give it to the distributor"; it went back after every single item). A partial load only
                // once nothing has been left on the ground for 30 s.
                if (keeper(a) != null && (a.inventoryFill() > 0.9 || idle > 60 && loose(a) > 0)) { state = State.DELIVER; timer = 0; dropTicks = 0; return; }
                // Where a player just died first: all it carried is there, for 5 minutes. Not into the fight that killed it
                // (an enemy seen within 20 blocks of the spot in the last 30 s: it waits).
                Vec3 here = new Vec3(a.x(), a.y(), a.z());
                LootSpots.Spot spot = LootSpots.next(String.valueOf(a.dimension()), here, 192);
                if (spot != null) {
                    Sightings.Sighting en = Sightings.latest(String.valueOf(a.dimension()));
                    boolean hot = en != null && en.pos().distanceToSqr(spot.pos()) < 20 * 20;
                    double sd = spot.pos().distanceToSqr(here);
                    if (hot) { status = "waiting for the fight to end before cleaning up after " + spot.who(); idle = 0; if (a.isNavigating()) a.stopNavigation(); return; }
                    // The items themselves, wherever they lie (the user, 2026-11-29: "the cleanup should go after items dropped on the
                    // ground"): straight to the nearest one by the spot it can see. Walking to where it died first, it got there after
                    // the others had taken it all, or stood stuck at a point in the air. Only when it sees none there yet: to the spot.
                    Vec3 seen = null; double sn = Double.MAX_VALUE;
                    for (Vec3 v : a.itemsNear(SEARCH)) {
                        if (gaveUp.containsKey(key(v)) || v.distanceToSqr(spot.pos()) > 12 * 12) continue;
                        double d = v.distanceToSqr(here);
                        if (d < sn) { sn = d; seen = v; }
                    }
                    if (seen != null) {
                        if (!spot.equals(lastSpot)) { lastSpot = spot; a.log("cleaning up after " + spot.who() + ": its things " + Math.round(Math.sqrt(sn)) + " blocks off"); }
                        idle = 0; item = seen; timer = 0; state = State.FETCH;
                        a.navigate((int) Math.floor(item.x), (int) Math.floor(item.y + 0.2), (int) Math.floor(item.z), 0);
                        return;
                    }
                    if (sd > 6 * 6) {
                        if (!spot.equals(lastSpot)) { lastSpot = spot; a.log("going to clean up where " + spot.who() + " died (" + Math.round(Math.sqrt(sd)) + " blocks)"); }
                        status = "going to where " + spot.who() + " died (" + Math.round(Math.sqrt(sd)) + " blocks)";
                        idle = 0;
                        // To the ground under where it died: it often dies mid-jump, and a goal in the air was never reached ("stuck for
                        // 20 s ... goal 14 192 1", cleanup test 2026-11-29).
                        if (!a.isNavigating()) { int[] g = ground(a, spot.pos()); a.navigate(g[0], g[1], g[2], 2); }
                        return;
                    }
                    Vec3 near = null; double nd = Double.MAX_VALUE;
                    for (Vec3 v : a.itemsNear(16)) {
                        if (gaveUp.containsKey(key(v)) || v.distanceToSqr(spot.pos()) > 10 * 10) continue;
                        double d = v.distanceToSqr(here);
                        if (d < nd) { nd = d; near = v; }
                    }
                    if (near == null) { LootSpots.cleared(spot); a.log("cleaned up where " + spot.who() + " died"); return; }
                    idle = 0; item = near; timer = 0; state = State.FETCH;
                    a.navigate((int) Math.floor(item.x), (int) Math.floor(item.y + 0.2), (int) Math.floor(item.z), 0);
                    return;
                }
                Vec3 best = null;
                double bd = Double.MAX_VALUE;
                for (Vec3 v : a.itemsNear(SEARCH)) {
                    if (gaveUp.containsKey(key(v)) || GroundDrops.reservedFor(a.name(), v) || Math.abs(v.y - a.y()) > 16) continue;
                    double d = v.distanceToSqr(a.x(), a.y(), a.z());
                    if (d < bd) { bd = d; best = v; }
                }
                if (best == null) { idle++; status = "no items on the ground around"; HomeBase.goHome(a, ticks); return; }
                idle = 0;
                item = best;
                timer = 0;
                state = State.FETCH;
                a.navigate((int) Math.floor(item.x), (int) Math.floor(item.y + 0.2), (int) Math.floor(item.z), 0);
            }
            case FETCH -> {
                status = String.format("picking up an item at %.0f %.0f %.0f", item.x, item.y, item.z);
                boolean still = false;
                for (Vec3 v : a.itemsNear(SEARCH)) if (v.distanceToSqr(item) < 1.5 * 1.5) { still = true; break; }
                if (!still) { if (a.isNavigating()) a.stopNavigation(); state = State.LOOK; return; } // picked up (or someone else got it)
                if (timer % 40 == 0 && item.distanceToSqr(a.x(), a.y(), a.z()) < 2.5 * 2.5)
                    dev.agentnet.AgentNet.LOG.info("[{}] next to the item at {} {} {} for {} ticks and not picked up; navigating {}; the server: {}", a.name(), String.format("%.1f", item.x), String.format("%.1f", item.y), String.format("%.1f", item.z), timer, a.isNavigating(), Fight.serverSide(a));
                if (timer > 20 * 40 || timer > 40 && !a.isNavigating() && a.navStatus().startsWith("failed")) {
                    gaveUp.put(key(item), ticks);
                    if (a.isNavigating()) a.stopNavigation();
                    state = State.LOOK;
                    return;
                }
                if (!a.isNavigating() && timer % 40 == 0) a.navigate((int) Math.floor(item.x), (int) Math.floor(item.y + 0.2), (int) Math.floor(item.z), 0);
            }
            case DELIVER -> {
                AgentHandle k = keeper(a);
                if (k == null || loose(a) == 0 || timer > 20 * 180) { state = State.LOOK; idle = 0; return; }
                status = "bringing what it picked up to " + k.name();
                double d = Math.sqrt(AgentBus.distSq(a, k));
                if (d > 2.5) { if (!a.isNavigating() && timer % 40 == 1) a.navigate((int) Math.floor(k.x()), (int) Math.floor(k.y()), (int) Math.floor(k.z()), 1); return; }
                if (a.isNavigating()) a.stopNavigation();
                if (++dropTicks % 3 != 0) return;
                Set<Integer> keep = keepSlots(a);
                List<ItemStack> inv = a.inventory();
                for (int i = 0; i < inv.size(); i++) {
                    if (inv.get(i).isEmpty() || keep.contains(i)) continue;
                    a.lookAt(k.x(), k.y() + 0.5, k.z());
                    a.dropStack(i);
                    return;
                }
                a.log("handed what it picked up to " + k.name());
                state = State.LOOK;
                idle = 0;
            }
        }
    }
}
