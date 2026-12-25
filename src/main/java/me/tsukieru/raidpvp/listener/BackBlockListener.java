package me.tsukieru.raidpvp.listener;

import me.tsukieru.raidpvp.combat.IndirectAttribution;
import me.tsukieru.raidpvp.config.PluginConfig;
import me.tsukieru.raidpvp.npc.CombatNpcService;
import me.tsukieru.raidpvp.util.Text;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;

import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Blocks /back and /dback after a player kill (replaces the old Skript script):
 * <ul>
 *   <li>Killed by a player: /back is blocked until the next teleport elsewhere
 *       (the respawn teleport does not count), /dback is blocked until the next
 *       death that is not a player kill.</li>
 *   <li>A combat-logout death (plugin setHealth(0)) has no player killer, so it
 *       never triggers the block.</li>
 * </ul>
 * State is in-memory only; a restart clears it.
 */
public final class BackBlockListener implements Listener {
    private static final long GUARD_MILLIS = 5_000L;

    private static final long LAST_ATTACKER_MILLIS = 10_000L;

    private final Plugin plugin;
    private final PluginConfig config;
    private final CombatNpcService npcService;
    private final IndirectAttribution attribution;
    /** Last player who damaged each victim (fallback when getKiller() is null). */
    private final Map<UUID, LastAttack> lastAttacker = new ConcurrentHashMap<>();
    private final Set<UUID> noBack = ConcurrentHashMap.newKeySet();
    private final Set<UUID> noDback = ConcurrentHashMap.newKeySet();
    /** Where each flagged player died; teleporting back onto it is blocked even
     *  if the command event never reaches us (seen with Bedrock killers). */
    private final Map<UUID, Location> deathLocation = new ConcurrentHashMap<>();
    /** Until when teleports (respawn / join) must not clear the /back block. */
    private final Map<UUID, Long> teleportGuardUntil = new ConcurrentHashMap<>();

    public BackBlockListener(Plugin plugin, PluginConfig config, CombatNpcService npcService,
                             IndirectAttribution attribution) {
        this.plugin = plugin;
        this.config = config;
        this.npcService = npcService;
        this.attribution = attribution;
    }

    private record LastAttack(String attackerName, long atMillis) { }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDamage(EntityDamageByEntityEvent event) {
        if (!(event.getEntity() instanceof Player victim) || victim.hasMetadata("NPC")) return;
        // Same attribution as combat tagging: wolves, dispenser projectiles and
        // other indirect damage count as a player attack for /back purposes.
        IndirectAttribution.Attacker attacker = attribution.resolveDamager(event.getDamager());
        if (attacker == null) {
            attacker = attribution.resolveDamager(event.getDamageSource().getCausingEntity());
        }
        if (attacker == null || attacker.id().equals(victim.getUniqueId())) return;
        if (attacker.online() != null && attacker.online().hasMetadata("NPC")) return;
        lastAttacker.put(victim.getUniqueId(),
                new LastAttack(attacker.name(), System.currentTimeMillis()));
    }

    /** Tracked lava / burning kills count as player kills too. MONITOR: denied damage never records. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onLavaDamage(EntityDamageEvent event) {
        if (event instanceof EntityDamageByEntityEvent) return;
        EntityDamageEvent.DamageCause cause = event.getCause();
        if (cause != EntityDamageEvent.DamageCause.LAVA
                && cause != EntityDamageEvent.DamageCause.FIRE
                && cause != EntityDamageEvent.DamageCause.FIRE_TICK) return;
        if (!(event.getEntity() instanceof Player victim) || victim.hasMetadata("NPC")) return;
        IndirectAttribution.Attacker attacker = attribution.lavaAttacker(victim);
        if (attacker == null || attacker.id().equals(victim.getUniqueId())) return;
        lastAttacker.put(victim.getUniqueId(),
                new LastAttack(attacker.name(), System.currentTimeMillis()));
    }

    // ignoreCancelled=true: a cancelled death event means the player did not die, so it must
    // neither block /back nor consume the login-settlement kill flag.
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDeath(PlayerDeathEvent event) {
        Player victim = event.getEntity();
        if (victim.hasMetadata("NPC")) return; // Citizens NPC, not a real player

        Player killer = victim.getKiller();
        boolean byKiller = killer != null && killer != victim && !killer.hasMetadata("NPC");
        LastAttack last = lastAttacker.remove(victim.getUniqueId());
        long lastAge = last == null ? -1L : System.currentTimeMillis() - last.atMillis();
        boolean byLastAttacker = last != null && lastAge <= LAST_ATTACKER_MILLIS;
        // Login settlement death for a player-killed combat-logout NPC also counts.
        boolean settlementKill = npcService.consumeSettlementKill(victim.getUniqueId());
        boolean playerKill = byKiller || byLastAttacker || settlementKill;
        if (playerKill) {
            noBack.add(victim.getUniqueId());
            noDback.add(victim.getUniqueId());
            deathLocation.put(victim.getUniqueId(), victim.getLocation().clone());
        } else {
            noDback.remove(victim.getUniqueId());
        }
        plugin.getLogger().info("[BACK-DEBUG] death victim=" + victim.getName()
                + " killer=" + (killer == null ? "null" : killer.getName())
                + " lastAttacker=" + (last == null ? "null" : last.attackerName())
                + " lastAttackAgeMs=" + lastAge
                + " cancelled=" + event.isCancelled()
                + " playerKill=" + playerKill
                + " noBack=" + noBack.contains(victim.getUniqueId())
                + " noDback=" + noDback.contains(victim.getUniqueId()));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRespawn(PlayerRespawnEvent event) {
        guard(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        guard(event.getPlayer());
    }

    private void guard(Player player) {
        teleportGuardUntil.put(player.getUniqueId(), System.currentTimeMillis() + GUARD_MILLIS);
    }

    /**
     * Second line of defence: /back and /dback ultimately teleport the player
     * to (near) the death location. If the command event was bypassed (the
     * Bedrock-killer case), cancel that teleport itself. Teleports elsewhere
     * are untouched and clear the /back block once the respawn guard expired;
     * respawn teleports do not land near the death spot and are never blocked.
     */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        Player player = event.getPlayer();
        UUID uuid = player.getUniqueId();
        // Safe-zone eject is not a /back; never block it or clear flags for it.
        if (WorldGuardBorderListener.isEjecting(uuid)) return;
        boolean flagged = noBack.contains(uuid) || noDback.contains(uuid);
        Location death = deathLocation.get(uuid);
        Location to = event.getTo();
        PlayerTeleportEvent.TeleportCause cause = event.getCause();
        boolean commandLike = cause == PlayerTeleportEvent.TeleportCause.COMMAND
                || cause == PlayerTeleportEvent.TeleportCause.PLUGIN;
        double distSq = -1;
        if (death != null && to != null && death.getWorld() != null
                && death.getWorld().equals(to.getWorld())) {
            distSq = death.distanceSquared(to);
        }
        // /back returns to the exact death spot, so only block teleports landing
        // within 1.5 blocks of it. The old 8-block radius also caught admin
        // /tp <player> <player> teleports to someone standing near the death spot.
        boolean nearDeath = distSq >= 0 && distSq < 2.25; // within 1.5 blocks
        if (flagged) {
            plugin.getLogger().info("[BACK-DEBUG] teleport player=" + player.getName()
                    + " cause=" + cause
                    + " noBack=" + noBack.contains(uuid)
                    + " noDback=" + noDback.contains(uuid)
                    + " distSq=" + distSq
                    + " blocked=" + (commandLike && nearDeath));
        }
        if (flagged && commandLike && nearDeath) {
            event.setCancelled(true);
            player.sendMessage(Text.color(config.message(
                    noBack.contains(uuid) ? "back-blocked" : "dback-blocked",
                    noBack.contains(uuid)
                            ? "&8[&4✖&8] &c你被玩家擊殺，無法使用 /back 回到死亡地點。"
                            : "&8[&4✖&8] &c你被玩家擊殺，無法使用 /dback 回到死亡地點。")));
            return; // still flagged; a blocked back-teleport must not clear noBack
        }
        Long guardUntil = teleportGuardUntil.get(uuid);
        if (guardUntil == null || System.currentTimeMillis() > guardUntil) {
            noBack.remove(uuid);
        }
    }

    // LOWEST + ignoreCancelled=false: run before other plugins can swallow
    // the command (1.0.3 log showed the block never triggered for Bedrock).
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = false)
    public void onCommand(PlayerCommandPreprocessEvent event) {
        String command = normalize(event.getMessage());
        Player player = event.getPlayer();
        if (command.equals("back") || command.equals("cmi back")
                || command.equals("dback") || command.equals("cmi dback")) {
            plugin.getLogger().info("[BACK-DEBUG] command=" + command
                    + " player=" + player.getName()
                    + " noBack=" + noBack.contains(player.getUniqueId())
                    + " noDback=" + noDback.contains(player.getUniqueId()));
        }
        if ((command.equals("back") || command.equals("cmi back"))
                && noBack.contains(player.getUniqueId())) {
            event.setCancelled(true);
            player.sendMessage(Text.color(config.message("back-blocked",
                    "&8[&4✖&8] &c你被玩家擊殺，無法使用 /back 回到死亡地點。")));
        } else if ((command.equals("dback") || command.equals("cmi dback"))
                && noDback.contains(player.getUniqueId())) {
            event.setCancelled(true);
            player.sendMessage(Text.color(config.message("dback-blocked",
                    "&8[&4✖&8] &c你被玩家擊殺，無法使用 /dback 回到死亡地點。")));
        }
    }

    /** "/cmi:back foo" / "/CMI Back" -> "cmi back" style first one/two words, lower case. */
    private static String normalize(String message) {
        String text = message == null ? "" : message.trim();
        if (text.startsWith("/")) text = text.substring(1).trim();
        String[] parts = text.toLowerCase(Locale.ROOT).split("\\s+");
        if (parts.length == 0 || parts[0].isEmpty()) return "";
        String first = stripNamespace(parts[0]);
        if (first.equals("cmi") && parts.length > 1) return "cmi " + stripNamespace(parts[1]);
        return first;
    }

    private static String stripNamespace(String word) {
        int colon = word.indexOf(':');
        return colon >= 0 ? word.substring(colon + 1) : word;
    }
}
