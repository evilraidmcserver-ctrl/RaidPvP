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
