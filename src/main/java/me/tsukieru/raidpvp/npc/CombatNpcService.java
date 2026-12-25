package me.tsukieru.raidpvp.npc;

import me.tsukieru.raidpvp.combat.CombatState;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

public interface CombatNpcService {
    boolean isAvailable();
    boolean hasActiveNpc(java.util.UUID playerId);
    boolean isCombatNpc(Entity entity);

    /** Pin (spawn) location of a combat NPC entity, or null if it is not one. */
    default org.bukkit.Location pinLocation(Entity entity) { return null; }

    /** Zeroes velocity and teleports a combat NPC back to its pin location if displaced. */
    default void rePin(Entity entity) { }
    void handleCombatLogout(Player player, CombatState state);
    void handleNpcDeath(org.bukkit.event.entity.EntityDeathEvent event);

    /** Owner (UUID + name) of a combat NPC entity, or null if it is not one. */
    default java.util.Map.Entry<java.util.UUID, String> npcOwner(Entity entity) { return null; }

    /**
     * Records that a combat-logout NPC was attacked by a player (directly or
     * indirectly). If the owner reconnects while that NPC still stands, they
     * re-enter combat for the relog-guard window instead of washing the fight
     * by logging straight back out.
     */
    default void noteNpcAttacked(Entity npcEntity, java.util.UUID attackerId, String attackerName) { }

    /** Who attacked the owner's NPC before they reconnected; the guard opponent. */
    record RelogGuard(java.util.UUID attackerId, String attackerName) { }

    /**
     * The relog guard captured by {@link #handleJoin(Player)} for this owner, or
     * null when their NPC was never attacked (or already expired / was killed,
     * which settle through the normal paths). Consumed once; call immediately
     * after handleJoin, on the player's thread.
     */
    default RelogGuard consumeRelogGuard(java.util.UUID playerId) { return null; }

    /** Fallback death handling when Citizens does not fire a death event for the NPC. Idempotent. */
    default void handleNpcKilled(Entity entity, Entity killer) { }

    /**
     * Called when a player joins: hands back inventory / experience that was held for a combat-logout NPC
     * which expired, was removed or whose server restarted. Must run on the player's own thread.
     */
    void handleJoin(Player player);

    /**
     * True once if this player is dying because their combat-logout NPC was killed and they keep what the NPC
     * did not drop; the death event must then keep inventory and level.
     */
    boolean consumeKeepOnDeath(java.util.UUID playerId);

    /**
     * True once if this player is dying on login because their combat-logout NPC was killed;
     * the kill was already broadcast when the NPC died, so the death event must not
     * broadcast a second death message.
     */
    default boolean consumeSettlementDeath(java.util.UUID playerId) { return false; }

    /** True once if this death is a login settlement for a player-killed NPC (counts as a player kill for back blocking). */
    default boolean consumeSettlementKill(java.util.UUID playerId) { return false; }

    /**
     * True if this entity is a combat-logout NPC orphan whose destruction could not be confirmed
     * (or a stamped orphan with no record): it must not deal/take damage, resurrect, or drop items.
     */
    default boolean isTombstonedNpc(Entity entity) { return false; }

    /** True while a login-settlement death attempt for this player is in flight and unexpired. */
    default boolean isSettlementPending(java.util.UUID playerId) { return false; }

    /**
     * The settlement death event actually happened (MONITOR, not cancelled). Only now may the
     * killed flag be cleared; escrowed totems are dropped or held for respawn.
     */
    default void confirmSettlementDeath(Player player) { }

    /** Hands back anything escrowed for a confirmed settlement death (e.g. kept totems). */
    default void handleRespawn(Player player) { }

    /** Parks escrowed settlement items and ends the attempt; an unconfirmed death stays owed. */
    default void handleSettlementQuit(Player player) { }

    void shutdown();

    static CombatNpcService create(Plugin plugin, me.tsukieru.raidpvp.config.PluginConfig config) {
        if (plugin.getServer().getPluginManager().isPluginEnabled("Citizens")) {
            try {
                return new CitizensCombatNpcService(plugin, config);
            } catch (Throwable throwable) {
                plugin.getLogger().warning("Citizens NPC integration failed; using KILL fallback: " + throwable.getClass().getSimpleName());
            }
        }
        return new NoopCombatNpcService(plugin);
    }
}
