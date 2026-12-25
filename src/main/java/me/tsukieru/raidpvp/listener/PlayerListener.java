package me.tsukieru.raidpvp.listener;

import me.tsukieru.raidpvp.RaidPvPPlugin;
import me.tsukieru.raidpvp.combat.CombatManager;
import me.tsukieru.raidpvp.config.PluginConfig;
import me.tsukieru.raidpvp.npc.CombatNpcService;
import me.tsukieru.raidpvp.util.Text;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import io.papermc.paper.event.entity.EntityKnockbackEvent;
import org.bukkit.event.player.PlayerVelocityEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.util.Vector;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerKickEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public final class PlayerListener implements Listener {
    private final RaidPvPPlugin plugin;
    private final CombatManager combat;
    private final CombatNpcService npcService;
    private final PluginConfig config;
    /** Players kicked for a reason that must not count as combat logging; their quit event is not punished either. */
    private final Set<UUID> exemptQuits = ConcurrentHashMap.newKeySet();

    public PlayerListener(RaidPvPPlugin plugin, CombatManager combat, CombatNpcService npcService, PluginConfig config) {
        this.plugin = plugin;
        this.combat = combat;
        this.npcService = npcService;
        this.config = config;
    }

    /** Combat-logout NPCs must never move: cancel knockback and velocity changes. */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onNpcKnockback(EntityKnockbackEvent event) {
        if (npcService.isCombatNpc(event.getEntity())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onNpcVelocity(PlayerVelocityEvent event) {
        if (npcService.isCombatNpc(event.getPlayer())) event.setCancelled(true);
    }

    /** Belt and braces: a combat-logout NPC must not change position at all (rotation still allowed). */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onNpcMove(PlayerMoveEvent event) {
        if (!npcService.isCombatNpc(event.getPlayer())) return;
        if (event.getFrom().getX() == event.getTo().getX()
                && event.getFrom().getY() == event.getTo().getY()
                && event.getFrom().getZ() == event.getTo().getZ()) return;
        org.bukkit.Location locked = event.getFrom().clone();
        locked.setYaw(event.getTo().getYaw());
        locked.setPitch(event.getTo().getPitch());
        event.setTo(locked);
        event.getPlayer().setVelocity(new Vector(0, 0, 0));
    }

    /**
     * Damage must not push the NPC. Knockback velocity is applied after the
     * damage event, so re-pin immediately (same tick) and again next tick on
     * the entity scheduler, on top of the per-tick pin task. Covers
     * EntityDamageByEntityEvent too (it is a subclass).
     */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onNpcDamage(EntityDamageEvent event) {
        org.bukkit.entity.Entity entity = event.getEntity();
        if (npcService.isTombstonedNpc(entity)) {
            // Already settled and stripped orphan: no damage, no death, no drops, ever.
            event.setCancelled(true);
            return;
        }
        if (!npcService.isCombatNpc(entity)) return;
        npcService.rePin(entity);
        entity.getScheduler().runDelayed(plugin, task -> npcService.rePin(entity), null, 1L);
        // Citizens NPCs do not always fire Entity/PlayerDeathEvent. If this hit is lethal,
        // check next tick and run the NPC-death cleanup ourselves (idempotent).
        if (entity instanceof org.bukkit.entity.LivingEntity living
                && event.getFinalDamage() >= living.getHealth() + living.getAbsorptionAmount()) {
            org.bukkit.entity.Entity killer = event instanceof org.bukkit.event.entity.EntityDamageByEntityEvent byEntity
                    ? byEntity.getDamager() : null;
            entity.getScheduler().runDelayed(plugin, task -> {
                if (entity.isDead() || !entity.isValid()
                        || (entity instanceof org.bukkit.entity.LivingEntity l && l.getHealth() <= 0.0D)) {
                    npcService.handleNpcKilled(entity, killer);
                }
            }, null, 1L);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onPreLogin(AsyncPlayerPreLoginEvent event) {
        if (config.blockLoginWhileNpc() && npcService.hasActiveNpc(event.getUniqueId())) {
            event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER,
                    Text.color(config.message("npc-login-blocked")));
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        exemptQuits.remove(player.getUniqueId());
        npcService.handleJoin(player);       // returns items held for an expired / removed combat-logout NPC
        // Relog guard: their NPC was attacked before they reconnected, so they go
        // straight back into combat synchronously. Logging out again inside the
        // guard window is a combat logout (fresh NPC, current inventory/health
        // settled as usual) — reconnecting cannot wash the fight. Applied before
        // applyPendingRestore so a delayed flight/game-mode restore cannot undo it.
        CombatNpcService.RelogGuard guard = npcService.consumeRelogGuard(player.getUniqueId());
        boolean guarded = guard != null
                && combat.applyRelogGuard(player, guard.attackerId(), guard.attackerName());
        combat.applyPendingRestore(player);  // flight / game mode that could not be restored on death or logout
        if (!player.hasPlayedBefore()) combat.startNewbie(player);
        else combat.restoreNewbie(player);
        if (!guarded && combat.isInCombat(player)) combat.endCombat(player.getUniqueId(), false);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPickup(EntityPickupItemEvent event) {
        if (!(event.getEntity() instanceof Player player)) return;
        // A combat NPC's inventory is settled from its actual contents: it must never gain items.
        if (npcService.isCombatNpc(player)) {
            event.setCancelled(true);
            return;
        }
        if (combat.isNewbie(player.getUniqueId()) && config.newbieBlockPickup() && !player.hasPermission("raidpvp.bypass.newbie")) {
            event.setCancelled(true);
        }
    }

    /** A combat NPC must never gain experience either; pending exp is settled as recorded. */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onNpcExpChange(org.bukkit.event.player.PlayerExpChangeEvent event) {
        if (npcService.isCombatNpc(event.getPlayer())) event.setAmount(0);
    }

    /**
     * A combat-logout NPC is a player entity, so Citizens may report its death as a PlayerDeathEvent. That event
     * has its own handler list and never reaches the EntityDeathEvent handler below, so it is handled here, early
     * enough that the drops can still be changed.
     */
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onNpcPlayerDeath(PlayerDeathEvent event) {
        Player dying = event.getEntity();
        if (npcService.isCombatNpc(dying)) {
            npcService.handleNpcDeath(event);
        } else {
            boolean keep = npcService.consumeKeepOnDeath(dying.getUniqueId());
            boolean settlement = npcService.consumeSettlementDeath(dying.getUniqueId());
            if (settlement) {
                // Died on login because the combat-logout NPC was killed: the kill was
                // already broadcast when the NPC died, so no second death message here.
                event.deathMessage(null);
            }
            if (keep) {
                // Keep whatever the NPC did not drop.
                event.setKeepInventory(true);
                event.getDrops().clear();
                event.setKeepLevel(true);
                event.setDroppedExp(0);
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDeath(PlayerDeathEvent event) {
        Player victim = event.getEntity();
        if (victim.hasMetadata("NPC")) return; // Citizens NPC (combat-logout NPC), not a real player

        // MONITOR + not cancelled: the settlement death really happened. Only now is the
        // killed flag cleared (BackBlockListener's MONITOR handler runs after this one and
        // can still consume the settlement-kill flag from the retained attempt record).
        npcService.confirmSettlementDeath(victim);
        combat.clearCombatOnDeath(victim);
        // A combat logout is not a kill and must never feed the anti kill-abuse counter.
        if (combat.isLogoutDeath(victim.getUniqueId())) return;

        Player killer = victim.getKiller();
        if (killer != null && killer != victim && !killer.hasMetadata("NPC")) {
            combat.recordKill(killer, victim.getUniqueId());
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onNpcDeath(EntityDeathEvent event) {
        npcService.handleNpcDeath(event);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRespawn(PlayerRespawnEvent event) {
        npcService.handleRespawn(event.getPlayer()); // escrowed kept totems from settlement death
        combat.clearCombatOnDeath(event.getPlayer());
        combat.startRespawnProtection(event.getPlayer());
        combat.applyPendingRestore(event.getPlayer());
    }

    /**
     * Runs at MONITOR so the kick is final (not cancelled by another plugin). Kicks by admins, restarts, bans,
     * plugins... are not the player's fault and are not punished (see combat-log.kick-exempt-causes).
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onKick(PlayerKickEvent event) {
        Player player = event.getPlayer();
        if (!combat.isInCombat(player)) return;

        boolean exempt = !config.punishOnKick()
                || plugin.getServer().isStopping()
                || config.kickExemptCauses().contains(event.getCause().name());
        if (exempt) {
            exemptQuits.add(player.getUniqueId());
            return;
        }
        combat.punishCombatLogout(player);
        announceCombatLogout(player);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        // Escrowed settlement totems go back to pending; an unconfirmed settlement death
        // stays owed and is retried on the next login.
        npcService.handleSettlementQuit(player);
        combat.handleQuit(player);

        if (!combat.isInCombat(player)) {
            exemptQuits.remove(player.getUniqueId());
            return;
        }
        if (exemptQuits.remove(player.getUniqueId()) || plugin.getServer().isStopping()) {
            combat.releaseCombat(player);
            return;
        }
        combat.punishCombatLogout(player);
        announceCombatLogout(player);
    }

    private void announceCombatLogout(Player player) {
        if (!config.combatLogBroadcast()) return;
        String message = Text.replace(config.combatLogBroadcastMessage(), "%player%", player.getName());
        Bukkit.getServer().getGlobalRegionScheduler().execute(plugin, () -> Bukkit.getServer().sendMessage(Text.color(message)));
    }
}
