package me.tsukieru.raidpvp.listener;

import me.tsukieru.raidpvp.RaidPvPPlugin;
import me.tsukieru.raidpvp.combat.CombatManager;
import me.tsukieru.raidpvp.config.PluginConfig;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockDamageAbortEvent;
import org.bukkit.event.block.BlockDamageEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.player.PlayerAnimationEvent;
import org.bukkit.event.player.PlayerAnimationType;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.util.Vector;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;

import java.lang.reflect.Array;
import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * PvPManager-style safe-zone border: while a player is combat-tagged, the edge of a
 * WorldGuard region whose effective {@code pvp} flag is DENY is shown to that player
 * only as a red stained-glass wall (fake blocks via sendBlockChange), and crossing
 * into the region bounces the player back out.
 *
 * WorldGuard is a soft dependency accessed reflectively, so the plugin still loads
 * and runs normally on servers without WorldGuard (the feature simply stays off).
 * Only an explicit effective DENY counts: regions that never set the pvp flag
 * (queryState returns null) are not treated as safe zones.
 */
public final class WorldGuardBorderListener implements Listener {
    private static final int WALL_RADIUS = 5;
    private static final int WALL_BELOW = 1;
    private static final int WALL_ABOVE = 2;
    private static final long CACHE_TTL_MILLIS = 2_000L;
    private static final long MESSAGE_THROTTLE_MILLIS = 1_000L;
    /** Minimum gap between bounce impulses, so holding into the wall cannot
     *  re-trigger the push every tick and be ridden upward. */
    private static final long BOUNCE_COOLDOWN_MILLIS = 600L;
    /** Players currently being ejected by this listener; their teleport is
     *  ours, so combat teleport blocking must not cancel it (that loop was
     *  spamming "戰鬥中禁止傳送" every tick while the player stayed inside). */
    /** UUID -> expiry. Paper may fire the teleport event asynchronously
     *  (async chunk load), after teleport() returns, so the mark must
     *  outlive the call or our own eject gets blocked as 禁止傳送. */
    private static final Map<UUID, Long> EJECTING = new ConcurrentHashMap<>();

    public static boolean isEjecting(UUID id) {
        Long until = EJECTING.get(id);
        if (until == null) return false;
        if (System.currentTimeMillis() > until) {
            EJECTING.remove(id, until);
            return false;
        }
        return true;
    }

    private final RaidPvPPlugin plugin;
    private final CombatManager combat;
    private final PluginConfig config;
    private final WgBridge bridge;

    /** Fake glass currently shown to each player. */
    private final Map<UUID, Set<Location>> walls = new ConcurrentHashMap<>();
    /** Last block position the wall was scanned for, to avoid rescanning on rotation. */
    private final Map<UUID, Location> lastScan = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastMessageAt = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastBounceAt = new ConcurrentHashMap<>();
    /** Last known position outside any safe zone, to eject slip-throughs. */
    private final Map<UUID, Location> lastOutside = new ConcurrentHashMap<>();
    private ScheduledTask ticker;
    /** Bedrock (Geyser/Floodgate) detection cache; see isBedrock. */
    private final Map<UUID, Boolean> bedrockCache = new ConcurrentHashMap<>();
    private static final Particle.DustOptions WALL_DUST =
            new Particle.DustOptions(Color.fromRGB(255, 30, 30), 1.6f);

    public WorldGuardBorderListener(RaidPvPPlugin plugin, CombatManager combat, PluginConfig config) {
        this.plugin = plugin;
        this.combat = combat;
        this.config = config;
        this.bridge = WgBridge.create(plugin);
        if (bridge != null) {
            plugin.getLogger().info("WorldGuard safe-zone border enabled (pvp deny regions).");
            // Catches combat starting/ending while the player stands still; movement
            // itself is handled immediately in onMove. Per-player entity scheduler
            // keeps this Folia-safe.
            this.ticker = Bukkit.getGlobalRegionScheduler().runAtFixedRate(plugin, task -> {
                for (Player player : Bukkit.getOnlinePlayers()) {
                    player.getScheduler().run(plugin, scheduled -> tick(player), null);
                }
            }, 5L, 5L);
        }
    }

    public void shutdown() {
        if (ticker != null) ticker.cancel();
        for (Player player : Bukkit.getOnlinePlayers()) clearWall(player);
        walls.clear();
        lastScan.clear();
    }

    private boolean active(Player player) {
        if (bridge == null) return false;
        return config.blockWorldGuardSafezone()
                && config.isPvPWorld(player.getWorld())
                && combat.isInCombat(player)
                && !player.hasPermission("raidpvp.bypass.safezone")
                && !player.hasPermission("raidpvp.bypass.combat");
    }

    private void tick(Player player) {
        if (!player.isOnline()) {
            walls.remove(player.getUniqueId());
            lastScan.remove(player.getUniqueId());
            return;
        }
        if (!active(player)) {
            clearWall(player);
            lastScan.remove(player.getUniqueId());
            lastOutside.remove(player.getUniqueId());
            return;
        }
        Location at = player.getLocation();
        if (bridge.isPvpDeny(player, at)) {
            Location out = lastOutside.get(player.getUniqueId());
            Long lastBounce = lastBounceAt.get(player.getUniqueId());
            boolean ejectDue = lastBounce == null
                    || System.currentTimeMillis() - lastBounce >= MESSAGE_THROTTLE_MILLIS;
            if (ejectDue && out != null && out.getWorld() != null && out.getWorld().equals(at.getWorld())
                    && out.distanceSquared(at) < 100) {
                bounce(player, out, at.clone().subtract(out).toVector());
                return;
            }
        } else {
            lastOutside.put(player.getUniqueId(), at.clone());
        }
        Location last = lastScan.get(player.getUniqueId());
        Set<Location> wall = walls.get(player.getUniqueId());
        if (last == null || !sameBlock(last, at) || wall == null || wall.isEmpty()) {
            // Rescan even standing still when no wall is shown: a scan that
            // came up empty (stale deny cache, combat starting at the edge)
            // must not leave the player wall-less until they change block.
            updateWall(player, at);
        } else {
            // The glass is fake (air server-side): a client that finishes
            // digging it removes it locally and no break event ever fires
            // for air, so standing still must still re-assert the wall or
            // a dug hole stays gone until the player changes block.
            resendWall(player);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent event) {
        Player player = event.getPlayer();
        if (!active(player)) return;
        Location from = event.getFrom();
        Location to = event.getTo();
        boolean fromDeny = bridge.isPvpDeny(player, from);
        if (!fromDeny) {
            lastOutside.put(player.getUniqueId(), from.clone());
            Vector move = to.toVector().subtract(from.toVector());
            // Bounce on touch: hitbox reaching the glass already counts, not
            // only the centre crossing into the region.
            if (bridge.isPvpDeny(player, to) || touchesDeny(player, to, move)) {
                Location back = from.clone();
                back.setYaw(to.getYaw());
                back.setPitch(to.getPitch());
                event.setTo(back);
                bounce(player, null, move);
                updateWall(player, from);
                return;
            }
        } else if (!bridge.isPvpDeny(player, to)) {
            lastOutside.put(player.getUniqueId(), to.clone());
        }
        if (!sameBlock(from, to)) updateWall(player, to);
    }

    /** True when the player's hitbox (expanded a touch) reaches a deny block
     *  in the direction of movement. */
    private boolean touchesDeny(Player player, Location to, Vector move) {
        double mx = move.getX(), mz = move.getZ();
        if (mx * mx + mz * mz < 1.0e-8) return false;
        double reach = 0.45;
        for (double ox : new double[]{-reach, 0, reach}) {
            for (double oz : new double[]{-reach, 0, reach}) {
                if (ox == 0 && oz == 0) continue;
                if (ox * mx + oz * mz <= 0) continue; // only ahead of movement
                for (double oy : new double[]{0.1, 1.0, 1.7}) {
                    if (bridge.isPvpDeny(player, to.clone().add(ox, oy, oz))) return true;
                }
            }
        }
        return false;
    }

    /** Push the player back out; optionally teleport to {@code out} first. */
    private void bounce(Player player, Location out, Vector into) {
        long now = System.currentTimeMillis();
        if (out != null) {
            Location dest = out.clone();
            dest.setYaw(player.getLocation().getYaw());
            dest.setPitch(player.getLocation().getPitch());
            // Mark as our own eject so combat teleport blocking lets it
            // through instead of cancelling it and spamming the player.
            EJECTING.put(player.getUniqueId(), System.currentTimeMillis() + 3_000L);
            player.teleport(dest);
        }
        Long lastBounce = lastBounceAt.get(player.getUniqueId());
        if (lastBounce != null && now - lastBounce < BOUNCE_COOLDOWN_MILLIS) {
            return; // movement into the wall is still cancelled by the caller
        }
        lastBounceAt.put(player.getUniqueId(), now);
        Vector push = into.clone().multiply(-1);
        push.setY(0);
        if (push.lengthSquared() < 1.0e-6) {
            push = player.getLocation().getDirection().multiply(-1);
            push.setY(0);
        }
        if (push.lengthSquared() < 1.0e-6) push = new Vector(0, 0, 1);
        // No upward component, and kill any jump momentum: an upward pop on
        // every touch let players ride the bounce and climb the wall.
        double fallY = Math.min(0.0, player.getVelocity().getY());
        player.setVelocity(push.normalize().multiply(1.2).setY(fallY));
        Long last = lastMessageAt.get(player.getUniqueId());
        if (last == null || now - last >= MESSAGE_THROTTLE_MILLIS) {
            lastMessageAt.put(player.getUniqueId(), now);
            combat.send(player, config.message("safezone-blocked",
                    "&8[&4✖&8] &c戰鬥中不能進入安全區。"));
        }
    }

    // ---------------------------------------------------------- anti-dig wall

    private boolean isWall(Player player, Location at) {
        Set<Location> wall = walls.get(player.getUniqueId());
        if (wall == null) return false;
        for (Location loc : wall) if (sameBlock(loc, at)) return true;
        return false;
    }

    private void resendGlass(Player player, Location at) {
        player.sendBlockChange(at, Material.RED_STAINED_GLASS.createBlockData());
    }

    /**
     * Re-assert one glass block now and again over the next ticks. A single
     * immediate resend loses the race: the client predicts the break locally
     * (instantly in creative, after the short glass hardness in survival)
     * and the server's own dig handling then sends the real air back over
     * our glass. The delayed resends land after that, and each block update
     * also resets the client's crack progress, so the dig never completes.
     */
    private void guardGlass(Player player, Location at) {
        Location block = at.clone();
        resendGlass(player, block);
        for (long delay : new long[]{1L, 2L, 3L, 5L, 8L, 12L}) {
            player.getScheduler().runDelayed(plugin, task -> {
                if (player.isOnline() && isWall(player, block)) resendGlass(player, block);
            }, null, delay);
        }
    }

    /**
     * Re-send the whole wall, one block-change packet per glass block.
     * Deliberately not sendMultiBlockChange: the wall was visible when sent
     * per-block (1.0.15-1.0.17) and stopped showing for the player after
     * 1.0.18 switched the whole wall to multi-block packets, which some
     * clients/proxies (Bedrock via Geyser) do not render the same way.
     */
    private void resendWall(Player player) {
        Set<Location> wall = walls.get(player.getUniqueId());
        if (wall == null || wall.isEmpty()) return;
        org.bukkit.block.data.BlockData glass = Material.RED_STAINED_GLASS.createBlockData();
        boolean bedrock = isBedrock(player);
        for (Location at : wall) {
            if (at.getWorld() != null && at.getWorld().equals(player.getWorld())) {
                player.sendBlockChange(at, glass);
                if (bedrock) {
                    // Diagnostic on the test server: 25-30 fake glass blocks
                    // were sent yet the Bedrock client showed no wall (red
                    // stained glass is near-invisible through Geyser at
                    // night/in rain, and fake-block rendering there is not
                    // reliable). A dense red dust curtain at the same cells
                    // is rendered by Bedrock for certain, so the border is
                    // unmissable even if the glass itself is not drawn.
                    player.spawnParticle(Particle.DUST,
                            at.getX() + 0.5, at.getY() + 0.5, at.getZ() + 0.5,
                            4, 0.38, 0.45, 0.38, 0.0, WALL_DUST);
                }
            }
        }
    }

    /**
     * Bedrock detection without a compile-time Geyser/Floodgate dependency:
     * FloodgateApi.isFloodgatePlayer, then GeyserApi.isBedrockPlayer, then
     * the Floodgate "." name prefix as a last resort.
     */
    private boolean isBedrock(Player player) {
        return bedrockCache.computeIfAbsent(player.getUniqueId(), id -> {
            try {
                Class<?> floodgate = Class.forName("org.geysermc.floodgate.api.FloodgateApi");
                Object api = floodgate.getMethod("getInstance").invoke(null);
                if (api != null && Boolean.TRUE.equals(
                        floodgate.getMethod("isFloodgatePlayer", UUID.class).invoke(api, id))) {
                    return true;
                }
            } catch (Throwable ignored) {
                // Floodgate not installed; try Geyser next.
            }
            try {
                Class<?> geyser = Class.forName("org.geysermc.geyser.api.GeyserApi");
                Object api = geyser.getMethod("api").invoke(null);
                if (api != null && Boolean.TRUE.equals(
                        geyser.getMethod("isBedrockPlayer", UUID.class).invoke(api, id))) {
                    return true;
                }
            } catch (Throwable ignored) {
                // Geyser not installed either.
            }
            return player.getName().startsWith(".");
        });
    }

    /** The glass is fake; digging it must not make it vanish client-side. */
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onInteract(PlayerInteractEvent event) {
        if (event.getClickedBlock() == null) return;
        if (event.getAction() != Action.LEFT_CLICK_BLOCK
                && event.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        Player player = event.getPlayer();
        Location at = event.getClickedBlock().getLocation();
        if (!isWall(player, at)) return;
        event.setCancelled(true);
        guardGlass(player, at);
    }

    /**
     * Holding attack on the fake glass keeps swinging even though the real
     * block is air and no damage/break event fires. Catch the swing, find
     * the wall block along the look ray (a server raytrace would pass
     * straight through the fake glass), and re-assert it so crack progress
     * keeps resetting. Also covers Bedrock clients, whose dig may not
     * surface as a left-click interact at all.
     */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onAnimation(PlayerAnimationEvent event) {
        if (event.getAnimationType() != PlayerAnimationType.ARM_SWING) return;
        Player player = event.getPlayer();
        Set<Location> wall = walls.get(player.getUniqueId());
        if (wall == null || wall.isEmpty()) return;
        Location eye = player.getEyeLocation();
        Vector step = eye.getDirection().multiply(0.2);
        Location probe = eye.clone();
        Location previous = null;
        for (int i = 0; i < 30; i++) {
            probe.add(step);
            if (previous != null && sameBlock(previous, probe)) continue;
            previous = probe.clone();
            if (isWall(player, probe)) {
                guardGlass(player, probe);
                return;
            }
            if (!probe.getBlock().isEmpty()) return; // real block in the way
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onDamage(BlockDamageEvent event) {
        Location at = event.getBlock().getLocation();
        if (!isWall(event.getPlayer(), at)) return;
        event.setCancelled(true);
        guardGlass(event.getPlayer(), at);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onDamageAbort(BlockDamageAbortEvent event) {
        Location at = event.getBlock().getLocation();
        if (!isWall(event.getPlayer(), at)) return;
        guardGlass(event.getPlayer(), at);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onBreak(BlockBreakEvent event) {
        Location at = event.getBlock().getLocation();
        if (!isWall(event.getPlayer(), at)) return;
        event.setCancelled(true);
        guardGlass(event.getPlayer(), at);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPlace(BlockPlaceEvent event) {
        Player player = event.getPlayer();
        Location placed = event.getBlockPlaced().getLocation();
        Location against = event.getBlockAgainst().getLocation();
        if (!isWall(player, placed) && !isWall(player, against)) return;
        event.setCancelled(true);
        if (isWall(player, placed)) guardGlass(player, placed);
        if (isWall(player, against)) guardGlass(player, against);
    }

    /** Portals and the like must not smuggle a tagged player into a safe zone. */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        Player player = event.getPlayer();
        if (isEjecting(player.getUniqueId())) return;
        if (!active(player) || event.getTo() == null) return;
        switch (event.getCause()) {
            case NETHER_PORTAL, END_PORTAL, END_GATEWAY, PLUGIN, COMMAND -> { }
            default -> { return; }
        }
        if (bridge.isPvpDeny(player, event.getTo()) && !bridge.isPvpDeny(player, event.getFrom())) {
            event.setCancelled(true);
            combat.send(player, config.message("safezone-blocked",
                    "&8[&4✖&8] &c戰鬥中不能進入安全區。"));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        walls.remove(id);
        lastScan.remove(id);
        lastMessageAt.remove(id);
        lastBounceAt.remove(id);
        lastOutside.remove(id);
        bedrockCache.remove(id);
        if (bridge != null) bridge.forget(id);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDeath(PlayerDeathEvent event) {
        clearWall(event.getEntity());
        lastScan.remove(event.getEntity().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(PlayerChangedWorldEvent event) {
        // Fake blocks belong to the old world; just drop them, the ticker rescans.
        walls.remove(event.getPlayer().getUniqueId());
        lastScan.remove(event.getPlayer().getUniqueId());
    }

    // ------------------------------------------------------------------ wall

    private void updateWall(Player player, Location center) {
        lastScan.put(player.getUniqueId(), center.clone());
        World world = center.getWorld();
        if (world == null) return;
        int cx = center.getBlockX();
        int cy = center.getBlockY();
        int cz = center.getBlockZ();

        Set<Location> next = new HashSet<>();
        for (int dx = -WALL_RADIUS; dx <= WALL_RADIUS; dx++) {
            for (int dz = -WALL_RADIUS; dz <= WALL_RADIUS; dz++) {
                if (dx * dx + dz * dz > WALL_RADIUS * WALL_RADIUS) continue;
                for (int dy = -WALL_BELOW; dy <= WALL_ABOVE; dy++) {
                    int x = cx + dx;
                    int y = cy + dy;
                    int z = cz + dz;
                    Location at = new Location(world, x, y, z);
                    if (!bridge.isPvpDeny(player, at)) continue;
                    // Only the skin of the region: a deny block touching non-deny.
                    if (bridge.isPvpDeny(player, new Location(world, x + 1, y, z))
                            && bridge.isPvpDeny(player, new Location(world, x - 1, y, z))
                            && bridge.isPvpDeny(player, new Location(world, x, y, z + 1))
                            && bridge.isPvpDeny(player, new Location(world, x, y, z - 1))) {
                        continue;
                    }
                    Block block = world.getBlockAt(x, y, z);
                    // Never hide a real solid block, but plants/water/snow
                    // layers must not punch holes in the wall either.
                    if (!block.isEmpty() && !block.isPassable()) continue;
                    next.add(at);
                }
            }
        }

        Set<Location> previous = walls.getOrDefault(player.getUniqueId(), Set.of());
        for (Location old : previous) {
            if (!next.contains(old) && old.getWorld() != null
                    && old.getWorld().equals(player.getWorld())) {
                player.sendBlockChange(old, old.getBlock().getBlockData());
            }
        }
        if (next.isEmpty()) walls.remove(player.getUniqueId());
        else walls.put(player.getUniqueId(), next);
        // Send the whole wall, not just the diff: a block the client dug
        // away is still in both sets, and a diff-only update would leave
        // the hole in place.
        resendWall(player);
    }

    private void clearWall(Player player) {
        Set<Location> previous = walls.remove(player.getUniqueId());
        if (previous == null || !player.isOnline()) return;
        for (Location old : previous) {
            if (old.getWorld() != null && old.getWorld().equals(player.getWorld())) {
                player.sendBlockChange(old, old.getBlock().getBlockData());
            }
        }
    }

    private static boolean sameBlock(Location a, Location b) {
        return a.getWorld() != null && a.getWorld().equals(b.getWorld())
                && a.getBlockX() == b.getBlockX()
                && a.getBlockY() == b.getBlockY()
                && a.getBlockZ() == b.getBlockZ();
    }

    // ------------------------------------------------------------------ WorldGuard bridge

    /**
     * Reflective WorldGuard 7 API access:
     * WorldGuard.getInstance().getPlatform().getRegionContainer().createQuery()
     *   .queryState(BukkitAdapter.adapt(location), WorldGuardPlugin.inst().wrapPlayer(player), Flags.PVP)
     * Returns DENY only for an explicit effective deny (null = flag unset).
     */
    private static final class WgBridge {
        private final Object query;
        private final Object pvpFlag;
        private final Object[] flagArray;
        private final Method adaptLocation;
        private final Method wrapPlayer;
        private final Object worldGuardPlugin;
        private final Method queryState;
        private final Map<UUID, Object> localPlayers = new ConcurrentHashMap<>();
        private final Map<String, long[]> cache = new ConcurrentHashMap<>(); // key -> [expiry, deny?1:0]
        /** Query failures pause the border briefly instead of disabling it
         *  for good: one transient error must not remove the wall until the
         *  next plugin reload. */
        private volatile long brokenUntil;

        private WgBridge(Object query, Object pvpFlag, Object[] flagArray, Method adaptLocation,
                         Method wrapPlayer, Object worldGuardPlugin, Method queryState) {
            this.query = query;
            this.pvpFlag = pvpFlag;
            this.flagArray = flagArray;
            this.adaptLocation = adaptLocation;
            this.wrapPlayer = wrapPlayer;
            this.worldGuardPlugin = worldGuardPlugin;
            this.queryState = queryState;
        }

        static WgBridge create(Plugin plugin) {
            Plugin wg = Bukkit.getPluginManager().getPlugin("WorldGuard");
            if (wg == null) return null;
            try {
                ClassLoader loader = wg.getClass().getClassLoader();
                Class<?> worldGuard = Class.forName("com.sk89q.worldguard.WorldGuard", true, loader);
                Object instance = worldGuard.getMethod("getInstance").invoke(null);
                Object platform = worldGuard.getMethod("getPlatform").invoke(instance);
                Object container = platform.getClass().getMethod("getRegionContainer").invoke(platform);
                Object query = container.getClass().getMethod("createQuery").invoke(container);

                Class<?> flags = Class.forName("com.sk89q.worldguard.protection.flags.Flags", true, loader);
                Object pvp = flags.getField("PVP").get(null);
                Class<?> stateFlag = Class.forName("com.sk89q.worldguard.protection.flags.StateFlag", true, loader);
                Object[] flagArray = (Object[]) Array.newInstance(stateFlag, 1);
                flagArray[0] = pvp;

                Class<?> adapter = Class.forName("com.sk89q.worldedit.bukkit.BukkitAdapter", true, loader);
                Method adapt = adapter.getMethod("adapt", Location.class);

                Class<?> wgPlugin = Class.forName("com.sk89q.worldguard.bukkit.WorldGuardPlugin", true, loader);
                Object wgPluginInstance = wgPlugin.getMethod("inst").invoke(null);
                Method wrap = wgPlugin.getMethod("wrapPlayer", Player.class);

                Class<?> weLocation = Class.forName("com.sk89q.worldedit.util.Location", true, loader);
                Class<?> localPlayer = Class.forName("com.sk89q.worldguard.LocalPlayer", true, loader);
                Method queryState = query.getClass().getMethod("queryState",
                        weLocation, localPlayer, Array.newInstance(stateFlag, 0).getClass());

                return new WgBridge(query, pvp, flagArray, adapt, wrap, wgPluginInstance, queryState);
            } catch (Throwable throwable) {
                plugin.getLogger().warning("WorldGuard found but its API could not be hooked; "
                        + "safe-zone border disabled: " + throwable);
                return null;
            }
        }

        void forget(UUID id) {
            localPlayers.remove(id);
        }

        private Object queryRaw(Player player, Location location, boolean withPlayer) throws Exception {
            Object local = null;
            if (withPlayer) {
                local = localPlayers.computeIfAbsent(player.getUniqueId(), id -> {
                    try {
                        return wrapPlayer.invoke(worldGuardPlugin, player);
                    } catch (Exception exception) {
                        throw new IllegalStateException(exception);
                    }
                });
            }
            Object adapted = adaptLocation.invoke(null,
                    new Location(location.getWorld(),
                            location.getBlockX() + 0.5, location.getBlockY() + 0.5, location.getBlockZ() + 0.5));
            return queryState.invoke(query, adapted, local, flagArray);
        }

        boolean isPvpDeny(Player player, Location location) {
            if (System.currentTimeMillis() < brokenUntil || location.getWorld() == null) return false;
            String key = player.getUniqueId() + "|" + location.getWorld().getUID()
                    + "|" + location.getBlockX() + "|" + location.getBlockY() + "|" + location.getBlockZ();
            long now = System.currentTimeMillis();
            long[] cached = cache.get(key);
            if (cached != null && cached[0] > now) return cached[1] == 1L;
            try {
                // Query both with the player as subject and with no subject:
                // a pvp flag set for a region group (e.g. -g nonmembers)
                // reads as unset when the tester is a region member/owner,
                // which silently removed the wall for exactly the person
                // who set the region up. A safe zone is a safe zone either way.
                Object state = queryRaw(player, location, true);
                boolean deny = state != null && "DENY".equals(state.toString());
                if (!deny) {
                    Object anonymous = queryRaw(player, location, false);
                    deny = anonymous != null && "DENY".equals(anonymous.toString());
                }
                if (cache.size() > 20_000) cache.clear();
                cache.put(key, new long[]{now + CACHE_TTL_MILLIS, deny ? 1L : 0L});
                return deny;
            } catch (Throwable throwable) {
                brokenUntil = System.currentTimeMillis() + 30_000L;
                cache.clear();
                Bukkit.getLogger().warning("[RaidPvP] WorldGuard query failed; safe-zone border paused 30s: " + throwable);
                return false;
            }
        }
    }
}
