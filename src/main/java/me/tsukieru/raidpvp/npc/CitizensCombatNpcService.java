package me.tsukieru.raidpvp.npc;

import com.destroystokyo.paper.profile.ProfileProperty;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import me.tsukieru.raidpvp.combat.CombatState;
import me.tsukieru.raidpvp.config.PluginConfig;
import me.tsukieru.raidpvp.util.Text;
import net.citizensnpcs.api.CitizensAPI;
import net.citizensnpcs.api.npc.NPC;
import net.citizensnpcs.api.npc.NPCRegistry;
import net.citizensnpcs.trait.SkinTrait;
import net.kyori.adventure.text.Component;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.damage.DamageSource;
import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.World;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.util.Vector;
import org.bukkit.plugin.Plugin;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;

/**
 * Combat-logout NPCs backed by Citizens.
 *
 * <p>The logged-out player's inventory and experience are written to {@code pending.yml} <em>before</em> the
 * player data is cleared. The NPC stands still (no knockback). Then:
 * <ul>
 *   <li>the owner logs in while the NPC lives: the NPC is removed and the owner takes its place, with the NPC's
 *       current health and position, and gets everything back;</li>
 *   <li>the NPC is killed: its drops follow {@code drop-inventory} / {@code drop-experience}, and the owner
 *       <b>dies</b> on the next login (keeping whatever was not dropped);</li>
 *   <li>the NPC expires, or the server restarts / crashes: the owner gets everything back on the next login.</li>
 * </ul>
 *
 * <p>Anti-duplication invariants (security audit fixes):
 * <ul>
 *   <li>Pending items are only handed back after the NPC has been stripped of its inventory and synchronously
 *       destroyed <em>and confirmed gone</em>. If destruction cannot be confirmed, a tombstone record stays
 *       behind: the orphan is stripped, damage-proof, drops nothing on death, and destruction is retried.</li>
 *   <li>An entity is only recognised as the active NPC when it matches by entity id, or by Citizens NPC id
 *       <em>plus</em> the PDC owner/token stamp (Citizens may recreate the entity with a new UUID). An orphan
 *       from an earlier logout can therefore never be mistaken for a newer NPC of the same owner.</li>
 *   <li>Player snapshot, pending record and NPC inventory are three independent deep copies; settlement
 *       (join / expire / kill) is reconciled from the NPC's <em>actual</em> remaining inventory, so durability
 *       loss and consumed items are never refunded. NPC resurrection (totem) is cancelled outright.</li>
 *   <li>Login settlement death is a single timed attempt: totems are escrowed before the kill, the
 *       keep-inventory / death-message / back-block flags belong to that attempt and expire with it, and
 *       {@code killed} is only cleared once the death event is confirmed. A failed attempt leaves the owner
 *       marked killed for the next login instead of leaking keep-inventory into an unrelated later death.</li>
 * </ul>
 *
 * <p>Citizens binary compatibility: the server's Citizens 2.0.45 has no {@code NPC.data()} and no
 * {@code Navigator.setPaused(boolean)} (the compile-time stub is newer). Every Citizens accessor beyond
 * create/spawn/getEntity/destroy/setProtected/getOrAddTrait is therefore probed reflectively inside
 * {@code try/catch (Throwable)}.
 */
public final class CitizensCombatNpcService implements CombatNpcService {
    /** How long one login-settlement attempt may take before its flags expire (killed itself does not). */
    private static final long SETTLEMENT_TIMEOUT_MILLIS = 15_000L;
    /** Tombstone destroy retries before giving up retrying (the tombstone itself never expires). */
    private static final int TOMBSTONE_MAX_RETRIES = 30;

    private final Plugin plugin;
    private final PluginConfig config;
    private final NPCRegistry registry;
    private final NamespacedKey ownerKey;
    private final NamespacedKey npcIdKey;
    private final NamespacedKey tokenKey;
    private final File dataFile;
    private final Object fileLock = new Object();
    private final Map<UUID, ActiveNpc> active = new ConcurrentHashMap<>();
    /** Orphans whose destruction could not be confirmed, by spawn token. Never handed items again. */
    private final Map<UUID, Tombstone> tombstones = new ConcurrentHashMap<>();
    /** Position-pin tasks by NPC entity id; cancelled when the NPC dies, expires or is removed. */
    private final Map<UUID, ScheduledTask> pinTasks = new ConcurrentHashMap<>();
    private final Map<UUID, PendingEntry> pending = new ConcurrentHashMap<>();
    private final Map<String, Integer> ticketRefs = new ConcurrentHashMap<>();
    /** Owners whose NPC was killed while they were offline: they die on their next login.
     *  Cleared only when that settlement death is confirmed (see confirmSettlementDeath). */
    private final Set<UUID> killed = ConcurrentHashMap.newKeySet();
    /** Owners that keep what the NPC did not drop when the settlement death happens. Persisted with killed. */
    private final Set<UUID> killedKeep = ConcurrentHashMap.newKeySet();
    /** The one in-flight login-settlement attempt per owner, if any. */
    private final Map<UUID, Settlement> settlements = new ConcurrentHashMap<>();
    /**
     * Last player attack on each owner's active NPC, keyed by owner and bound to
     * that NPC's spawn token. If the owner reconnects while the NPC still stands,
     * this becomes a relog guard: they re-enter combat, so logging straight back
     * out spawns a fresh NPC instead of washing the fight. Cleared when the NPC
     * expires, is killed, or a new NPC replaces it. In-memory only: a restart
     * settles the NPC through pending.yml as before, without a guard.
     */
    private final Map<UUID, NpcAttack> npcAttacks = new ConcurrentHashMap<>();
    /** Relog guards captured during handleJoin, consumed immediately by the join listener. */
    private final Map<UUID, PendingRelogGuard> pendingRelogGuards = new ConcurrentHashMap<>();

    public CitizensCombatNpcService(Plugin plugin, PluginConfig config) {
        this.plugin = plugin;
        this.config = config;
        NPCRegistry cached = null;
        try {
            cached = CitizensAPI.getNPCRegistry();
        } catch (Throwable ignored) {
            // Citizens may be absent or binary-incompatible; a fresh registry is fetched at logout time.
        }
        this.registry = cached;
        this.ownerKey = new NamespacedKey(plugin, "combat-npc-owner");
        this.npcIdKey = new NamespacedKey(plugin, "combat-npc-citizens-id");
        this.tokenKey = new NamespacedKey(plugin, "combat-npc-token");
        this.dataFile = new File(plugin.getDataFolder(), "pending.yml");
        loadPending();
        // A crash/restart can leave a Citizens NPC from before the restart standing with a copy of the
        // owner's inventory while pending.yml also holds it. Sweep stamped orphans once Citizens has
        // finished loading; owners still get everything back from pending on join.
        try {
            plugin.getServer().getGlobalRegionScheduler().runDelayed(plugin,
                    task -> scanOrphans(null), 100L);
        } catch (Throwable ignored) {
            // scheduler unavailable during enable; the join-time sweep still covers each owner
        }
    }

    @Override public boolean isAvailable() { return true; }
    @Override public boolean hasActiveNpc(UUID playerId) { return active.containsKey(playerId); }

    @Override
    public boolean isCombatNpc(Entity entity) {
        if (entity == null) return false;
        return activeNpcOf(entity) != null || tombstoneOf(entity) != null || ownerOf(entity) != null;
    }

    @Override
    public boolean isTombstonedNpc(Entity entity) {
        if (entity == null) return false;
        if (activeNpcOf(entity) != null) return false;
        // Tombstoned orphan, or a stamped orphan we have no record of at all: either way it must
        // never deal/take damage or drop the copied inventory.
        return tombstoneOf(entity) != null || ownerOf(entity) != null;
    }

    /**
     * Finds the active record for an NPC entity. Matching is deliberately strict so an orphan from an
     * earlier logout is never confused with the owner's current NPC:
     * <ul>
     *   <li>same entity UUID (and no contradicting PDC owner/token stamp), or</li>
     *   <li>Citizens recreated the entity: PDC owner matches <em>and</em> (spawn token matches, or the
     *       Citizens NPC id resolved through the registry matches the recorded id).</li>
     * </ul>
     * A recreated entity that matches is adopted (the record's entity id is updated) so pin/death
     * handling keeps working instead of leaving an untracked, droppable copy behind.
     */
    private ActiveNpc activeNpcOf(Entity entity) {
        if (entity == null) return null;
        UUID entityId = entity.getUniqueId();
        UUID stampedOwner = ownerOf(entity);
        UUID stampedToken = tokenOf(entity);
        for (ActiveNpc npc : active.values()) {
            if (!npc.entityId().equals(entityId)) continue;
            if (stampedOwner != null && !stampedOwner.equals(npc.owner())) return null;
            if (stampedToken != null && !stampedToken.equals(npc.token())) return null;
            return npc;
        }
        if (stampedOwner == null) return null;
        ActiveNpc npc = active.get(stampedOwner);
        if (npc == null) return null;
        boolean tokenMatches = stampedToken != null && stampedToken.equals(npc.token());
        boolean citizensIdMatches = npc.citizensId() >= 0 && npc.citizensId() == citizensIdOf(entity);
        if (!tokenMatches && !citizensIdMatches) return null;
        ActiveNpc adopted = npc.withEntityId(entityId);
        if (active.replace(stampedOwner, npc, adopted)) {
            plugin.getLogger().info("[NPC-DEBUG] adopted recreated NPC entity owner=" + npc.ownerName()
                    + " citizensId=" + npc.citizensId());
            return adopted;
        }
        ActiveNpc current = active.get(stampedOwner);
        return current != null && current.token().equals(npc.token()) ? current : null;
    }

    /** Finds the tombstone for an orphan entity (entity id, spawn token, or Citizens id + PDC owner). */
    private Tombstone tombstoneOf(Entity entity) {
        if (entity == null || tombstones.isEmpty()) return null;
        UUID entityId = entity.getUniqueId();
        UUID stampedOwner = ownerOf(entity);
        UUID stampedToken = tokenOf(entity);
        if (stampedToken != null) {
            Tombstone byToken = tombstones.get(stampedToken);
            if (byToken != null) return byToken;
        }
        int citizensId = -1;
        boolean citizensIdResolved = false;
        for (Tombstone tombstone : tombstones.values()) {
            if (entityId.equals(tombstone.entityId)) return tombstone;
            if (stampedOwner != null && stampedOwner.equals(tombstone.owner) && tombstone.citizensId >= 0) {
                if (!citizensIdResolved) {
                    citizensId = citizensIdOf(entity);
                    citizensIdResolved = true;
                }
                if (citizensId == tombstone.citizensId) return tombstone;
            }
        }
        return null;
    }

    @Override
    public Map.Entry<UUID, String> npcOwner(Entity entity) {
        ActiveNpc npc = activeNpcOf(entity);
        if (npc != null) return Map.entry(npc.owner(), npc.ownerName());
        Tombstone tombstone = tombstoneOf(entity);
        if (tombstone != null) return Map.entry(tombstone.owner, tombstone.ownerName);
        UUID stampedOwner = ownerOf(entity);
        return stampedOwner == null ? null : Map.entry(stampedOwner, entity.getName());
    }

    @Override
    public void noteNpcAttacked(Entity npcEntity, UUID attackerId, String attackerName) {
        if (attackerId == null) return;
        ActiveNpc npc = activeNpcOf(npcEntity);
        if (npc == null || attackerId.equals(npc.owner())) return;
        npcAttacks.put(npc.owner(), new NpcAttack(npc.token(), attackerId,
                attackerName == null || attackerName.isBlank() ? "玩家" : attackerName,
                System.currentTimeMillis()));
    }

    @Override
    public RelogGuard consumeRelogGuard(UUID playerId) {
        PendingRelogGuard pending = pendingRelogGuards.remove(playerId);
        if (pending == null || System.currentTimeMillis() > pending.expiresAtMillis()) return null;
        return pending.guard();
    }

    /** Drops the attack record for an NPC that is gone (expired/killed/replaced), token-checked. */
    private void clearNpcAttack(UUID owner, UUID token) {
        NpcAttack attack = npcAttacks.get(owner);
        if (attack != null && (token == null || attack.token().equals(token))) {
            npcAttacks.remove(owner, attack);
        }
    }

    @Override
    public Location pinLocation(Entity entity) {
        ActiveNpc npc = activeNpcOf(entity);
        if (npc != null) return npc.spawnLocation().clone();
        Tombstone tombstone = tombstoneOf(entity);
        return tombstone == null || tombstone.spawnLocation == null ? null : tombstone.spawnLocation.clone();
    }

    @Override
    public void rePin(Entity entity) {
        Location pin = pinLocation(entity);
        if (pin == null || entity.isDead() || !entity.isValid()) return;
        try {
            entity.setVelocity(new Vector(0, 0, 0));
            Location at = entity.getLocation();
            if (pin.getWorld() != null && (at.getWorld() == null || !at.getWorld().equals(pin.getWorld())
                    || at.distanceSquared(pin) > 0.0001D)) {
                entity.teleport(pin.clone());
                entity.setVelocity(new Vector(0, 0, 0));
            }
        } catch (Throwable throwable) {
            plugin.getLogger().log(Level.WARNING, "[NPC-DEBUG] rePin failed (continuing)", throwable);
        }
    }

    private UUID ownerOf(Entity entity) {
        if (entity == null) return null;
        try {
            String raw = entity.getPersistentDataContainer().get(ownerKey, PersistentDataType.STRING);
            return raw == null ? null : UUID.fromString(raw);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private UUID tokenOf(Entity entity) {
        if (entity == null) return null;
        try {
            String raw = entity.getPersistentDataContainer().get(tokenKey, PersistentDataType.STRING);
            return raw == null ? null : UUID.fromString(raw);
        } catch (Throwable ignored) {
            return null;
        }
    }

    // ------------------------------------------------- reflective Citizens access (2.0.45-safe)

    /** Citizens NPC id of an NPC object, or -1 when this Citizens build does not expose it. */
    private int citizensIdOf(NPC npc) {
        if (npc == null) return -1;
        try {
            Object id = npc.getClass().getMethod("getId").invoke(npc);
            return id instanceof Number number ? number.intValue() : -1;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    /** Citizens NPC id of an entity, resolved through the registry; -1 when unknown. */
    private int citizensIdOf(Entity entity) {
        NPC npc = citizensNpcOf(entity);
        return npc == null ? -1 : citizensIdOf(npc);
    }

    /** The Citizens NPC wrapping an entity, via registry.getNPC(entity) reflectively; null when unknown. */
    private NPC citizensNpcOf(Entity entity) {
        if (entity == null) return null;
        try {
            Object fresh = CitizensAPI.class.getMethod("getNPCRegistry").invoke(null);
            Object use = fresh != null ? fresh : registry;
            if (use == null) return null;
            Object npc = use.getClass().getMethod("getNPC", Entity.class).invoke(use, entity);
            return npc instanceof NPC citizensNpc ? citizensNpc : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** The Citizens NPC with the given id, via registry.getById(int) reflectively; null when unknown. */
    private NPC citizensNpcById(int citizensId) {
        if (citizensId < 0) return null;
        try {
            Object fresh = CitizensAPI.class.getMethod("getNPCRegistry").invoke(null);
            Object use = fresh != null ? fresh : registry;
            if (use == null) return null;
            Object npc = use.getClass().getMethod("getById", int.class).invoke(use, citizensId);
            return npc instanceof NPC citizensNpc ? citizensNpc : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** NPC.isSpawned() reflectively; null when this Citizens build does not expose it. */
    private Boolean isSpawned(NPC npc) {
        if (npc == null) return null;
        try {
            Object spawned = npc.getClass().getMethod("isSpawned").invoke(npc);
            return spawned instanceof Boolean value ? value : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Writes a string entry into the NPC's Citizens metadata store, reflectively. Never calls
     * NPC.data() directly: the server's Citizens 2.0.45 has no such method (NoSuchMethodError);
     * whichever accessor this build actually has (data()/getData()) is probed instead.
     */
    private void setNpcMetadata(NPC npc, String key, Object value) {
        Object store = metadataStore(npc);
        if (store == null) return;
        try {
            store.getClass().getMethod("set", String.class, Object.class).invoke(store, key, value);
        } catch (Throwable ignored) {
            // metadata is a best-effort orphan marker; the PDC stamp is the primary one
        }
    }

    private Object getNpcMetadata(NPC npc, String key) {
        Object store = metadataStore(npc);
        if (store == null) return null;
        try {
            return store.getClass().getMethod("get", String.class).invoke(store, key);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private Object metadataStore(NPC npc) {
        if (npc == null) return null;
        for (String method : new String[] {"data", "getData"}) {
            try {
                Object store = npc.getClass().getMethod(method).invoke(npc);
                if (store != null) return store;
            } catch (Throwable ignored) {
                // accessor absent on this Citizens build; try the next one
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ logout

    @Override
    public void handleCombatLogout(Player player, CombatState state) {
        if (!"NPC".equals(config.combatLogMode())) {
            if (!player.isDead()) player.setHealth(0.0D);
            return;
        }
        if (player.isDead()) return;

        UUID owner = player.getUniqueId();

        // A settlement death is still owed: never spawn a fresh NPC (or hand items back) on top of it.
        if (killed.contains(owner)) {
            plugin.getLogger().warning("[NPC-DEBUG] combat logout while settlement death owed owner="
                    + player.getName() + "; killing directly");
            stripTotemsIntoEscrow(player, settlements.get(owner));
            if (!player.isDead()) player.setHealth(0.0D);
            return;
        }

        // An earlier NPC of this owner must be fully settled before a new one is created: overwriting
        // the active record would orphan the old NPC with a droppable copy of the inventory.
        ActiveNpc previous = active.get(owner);
        if (previous != null && active.remove(owner, previous)) {
            settlePreviousNpc(previous);
        }
        if (killed.contains(owner)) {
            // The previous NPC turned out to have been killed: settlement death is owed and
            // must not be escaped by spawning a fresh NPC on top of it.
            plugin.getLogger().warning("[NPC-DEBUG] previous NPC was killed owner=" + player.getName()
                    + "; settlement death instead of a new NPC");
            stripTotemsIntoEscrow(player, settlements.get(owner));
            if (!player.isDead()) player.setHealth(0.0D);
            return;
        }
        // The fresh NPC below starts unattacked: an earlier NPC's attack record
        // (and any unconsumed relog guard) must not carry over to it.
        npcAttacks.remove(owner);
        pendingRelogGuards.remove(owner);
        // Leftovers of an earlier NPC (pending) are merged back into the player before the snapshot,
        // but only now that any old NPC has been stripped/destroyed or tombstoned.
        restorePending(player, false);

        // Three independent deep copies from here on: player snapshot / pending record / NPC inventory
        // must never share an ItemStack, or totem consumption and durability loss would leak between them.
        ItemStack[] snapshot = deepCloneContents(player.getInventory().getContents());
        PendingEntry entry = new PendingEntry();
        for (int slot = 0; slot < snapshot.length; slot++) {
            ItemStack item = snapshot[slot];
            if (item != null && !item.getType().isAir() && item.getAmount() > 0) entry.items.put(slot, item.clone());
        }
        entry.exp = Math.max(0, player.getTotalExperience());
        entry.health = Math.max(1.0D, player.getHealth());

        UUID token = UUID.randomUUID();
        NPC npc = null;
        ActiveNpc created = null;
        boolean committed = false;
        try {
            Location location = player.getLocation().clone();
            SpawnedNpc spawnedNpc = createAndSpawn(player, location);
            npc = spawnedNpc.npc();
            Entity entity = spawnedNpc.entity();
            Player npcPlayer = spawnedNpc.playerEntity();
            int citizensId = citizensIdOf(npc);
            npcDebug(player, "spawned name=" + spawnedNpc.nameUsed() + " citizensId=" + citizensId);

            // Stamp identity first, before anything that can fail: PDC owner + Citizens id + spawn token
            // on the entity, and the same markers in Citizens metadata (survives entity recreation).
            entity.getPersistentDataContainer().set(ownerKey, PersistentDataType.STRING, owner.toString());
            entity.getPersistentDataContainer().set(tokenKey, PersistentDataType.STRING, token.toString());
            if (citizensId >= 0) {
                entity.getPersistentDataContainer().set(npcIdKey, PersistentDataType.INTEGER, citizensId);
            }
            setNpcMetadata(npc, "raidpvp-owner", owner.toString());
            setNpcMetadata(npc, "raidpvp-token", token.toString());

            try {
                npcDebug(player, "applySkin");
                applySkin(npc, player);
                npcDebug(player, "applySkin done");
            } catch (Throwable throwable) {
                plugin.getLogger().log(Level.WARNING,
                        "[NPC-DEBUG] applySkin failed for " + player.getName() + " (continuing)", throwable);
            }
            try {
                npcDebug(player, "setProtected");
                npc.setProtected(false);
                npcDebug(player, "setProtected done");
            } catch (Throwable throwable) {
                plugin.getLogger().log(Level.WARNING,
                        "[NPC-DEBUG] setProtected failed for " + player.getName() + " (continuing)", throwable);
            }
            // NOTE: never call NPC.data() directly here. The server's Citizens
            // 2.0.45 has no such method (the compile-time stub is newer), so a
            // direct call throws NoSuchMethodError. Drops are handled manually
            // on NPC death. Knockback metadata is set reflectively instead:
            // whichever accessor this Citizens build actually has is used.
            disableKnockbackMetadata(npc, player);

            npcPlayer.getInventory().setContents(deepCloneContents(snapshot));

            // Keep the player's real health: logging out must not heal.
            double maxHealth = player.getMaxHealth();
            npcPlayer.setMaxHealth(maxHealth);
            npcPlayer.setHealth(Math.max(1.0D, Math.min(maxHealth, player.getHealth())));
            npcPlayer.setAbsorptionAmount(player.getAbsorptionAmount());
            npcPlayer.setFallDistance(0.0F);

            // The NPC must stay where the player logged out: full knockback resistance.
            try {
                Attribute knockback = Registry.ATTRIBUTE.get(NamespacedKey.minecraft("knockback_resistance"));
                AttributeInstance resistance = knockback == null ? null : npcPlayer.getAttribute(knockback);
                if (resistance != null) {
                    resistance.setBaseValue(1.0D);
                    plugin.getLogger().info("[NPC-DEBUG] knockback_resistance base="
                            + resistance.getBaseValue() + " player=" + player.getName());
                } else {
                    plugin.getLogger().warning("[NPC-DEBUG] knockback_resistance unavailable attribute="
                            + knockback + " player=" + player.getName());
                }
            } catch (Throwable throwable) {
                plugin.getLogger().log(Level.WARNING,
                        "[NPC-DEBUG] knockback_resistance failed for " + player.getName() + " (continuing)", throwable);
            }

            // Freeze the NPC in place: cancel Citizens navigation if possible and
            // zero all motion. A repeating pin task (started below) plus
            // PlayerListener's knockback/velocity/move cancellation keep it put.
            try {
                npcDebug(player, "freeze");
                freezeNpc(npc, npcPlayer);
                npcDebug(player, "freeze done");
            } catch (Throwable throwable) {
                plugin.getLogger().log(Level.WARNING,
                        "[NPC-DEBUG] freeze failed for " + player.getName() + " (continuing)", throwable);
            }

            boolean ticket = config.npcKeepChunkLoaded() && acquireTicket(location);
            created = new ActiveNpc(owner, player.getName(), npc, entity.getUniqueId(), citizensId, token, location, ticket);
            if (active.putIfAbsent(owner, created) != null) {
                // Lost a race with another logout: never overwrite the winner's record.
                throw new IllegalStateException("active NPC already present for " + player.getName());
            }
            try {
                npcDebug(player, "pinTask");
                startPinTask(created, npcPlayer);
                npcDebug(player, "pinTask done");
            } catch (Throwable throwable) {
                plugin.getLogger().log(Level.WARNING,
                        "[NPC-DEBUG] pinTask failed for " + player.getName() + " (continuing)", throwable);
            }

            // Persist first, then wipe the player's own data, so nothing can be lost in between.
            if (pending.putIfAbsent(owner, entry) != null) {
                throw new IllegalStateException("pending record already present for " + player.getName());
            }
            savePending();
            committed = true;
            clearPlayerState(player);

            // Global scheduler on purpose: an entity scheduler task is dropped when the NPC's chunk unloads,
            // which would leave the player locked out of the server forever.
            scheduleExpire(created);
        } catch (Throwable throwable) {
            plugin.getLogger().log(Level.WARNING,
                    "Could not create combat NPC for " + player.getName(), throwable);
            if (committed) {
                // NPC + pending are already the source of truth and the player data is wiped:
                // keep both, just make sure expiry is scheduled. Killing the (empty) player here
                // would only lose the pending record.
                if (created != null) scheduleExpire(created);
                return;
            }
            if (created != null) {
                active.remove(owner, created);
                cancelPinTask(created.entityId());
                destroyAndConfirm(created);
            } else if (npc != null) {
                destroyAndConfirm(owner, player.getName(), npc, citizensIdOf(npc), token,
                        player.getLocation().clone(), false);
            }
            if (pending.get(owner) == entry) {
                pending.remove(owner, entry);
                savePending();
            }
            if (!player.isDead()) player.setHealth(0.0D);
        }
    }

    /**
     * Settles a still-active NPC of an owner who is logging out again: a dead one counts as killed,
     * a live one is reconciled into pending and stripped/destroyed (or tombstoned) before the caller
     * merges pending back into the player and snapshots a fresh NPC.
     */
    private void settlePreviousNpc(ActiveNpc previous) {
        if (isNpcDead(previous)) {
            processKilled(previous, previous.spawnLocation(), null, null, null, false);
            return;
        }
        LiveState live = captureLive(previous);
        if (live != null) syncPendingFromActual(previous, live);
        cancelPinTask(previous.entityId());
        destroyAndConfirm(previous);
    }

    private void scheduleExpire(ActiveNpc npc) {
        try {
            plugin.getServer().getGlobalRegionScheduler().runDelayed(plugin,
                    task -> expire(npc.owner(), npc.token()), config.npcDespawnSeconds() * 20L);
        } catch (Throwable throwable) {
            plugin.getLogger().log(Level.WARNING, "[NPC-DEBUG] could not schedule NPC expiry owner="
                    + npc.ownerName(), throwable);
        }
    }

    /**
     * Creates and spawns the NPC, trying the player's original name first
     * (including the Bedrock "." prefix, e.g. .Assssa9330). If Citizens rejects
     * it, the failed NPC is destroyed and creation is retried once with the
     * sanitized underscore name (_Assssa9330).
     */
    private SpawnedNpc createAndSpawn(Player player, Location location) {
        String primary = Text.replace(config.npcName(), "%player%", player.getName());
        if (primary.length() > 16) primary = primary.substring(0, 16);
        if (primary.isBlank()) primary = "CombatNPC";
        String fallback = primary.replaceAll("[^A-Za-z0-9_]", "_");
        if (fallback.isBlank()) fallback = "CombatNPC";

        List<String> candidates = primary.equals(fallback)
                ? List.of(primary)
                : List.of(primary, fallback);
        Throwable lastFailure = null;
        for (String name : candidates) {
            NPC npc = null;
            try {
                // Fetch fresh: a registry cached at enable time may predate
                // CitizensEnableEvent and return null from createNPC.
                NPCRegistry fresh = null;
                try {
                    fresh = CitizensAPI.getNPCRegistry();
                } catch (Throwable ignored) {
                    // fall through to the cached registry
                }
                NPCRegistry use = fresh != null ? fresh : registry;
                if (use == null) throw new IllegalStateException("Citizens registry unavailable");
                npcDebug(player, "createNPC registry=" + (fresh != null ? "fresh" : "cached")
                        + " name=" + name);
                npc = use.createNPC(EntityType.PLAYER, name);
                npcDebug(player, "createNPC done npc=" + npc);
                if (npc == null) throw new IllegalStateException("Citizens createNPC returned null for name " + name);
                npcDebug(player, "spawn at " + location);
                boolean spawned = npc.spawn(location);
                npcDebug(player, "spawn done spawned=" + spawned);
                if (!spawned) throw new IllegalStateException("Citizens failed to spawn the combat NPC");
                Entity entity = npc.getEntity();
                npcDebug(player, "getEntity done entity=" + entity);
                if (!(entity instanceof Player npcPlayer)) {
                    throw new IllegalStateException("Citizens did not create a player NPC");
                }
                return new SpawnedNpc(npc, entity, npcPlayer, name);
            } catch (Throwable throwable) {
                lastFailure = throwable;
                plugin.getLogger().log(Level.WARNING,
                        "[NPC-DEBUG] name attempt failed name=" + name
                                + " player=" + player.getName(), throwable);
                if (npc != null) {
                    // No inventory was given yet, but destroy-and-confirm anyway so a failed
                    // attempt never leaves a stray player-shaped orphan behind.
                    try {
                        Entity entity = npc.getEntity();
                        if (entity instanceof Player npcPlayer) stripInventory(npcPlayer);
                    } catch (Throwable ignored) { }
                    try { npc.destroy(); } catch (Throwable ignored) { }
                }
            }
        }
        if (lastFailure instanceof RuntimeException runtime) throw runtime;
        if (lastFailure instanceof Error error) throw error;
        throw new IllegalStateException("Could not create combat NPC", lastFailure);
    }

    /**
     * Pins the NPC to its spawn location: every tick, zero its velocity and
     * teleport it back if Citizens navigation (or anything else) moved it.
     * Runs on the entity scheduler (Folia-safe) and cancels itself once the
     * NPC is dead, expired or removed. If Citizens recreates the entity, the
     * pin moves to the new entity instead of mistaking the old one for a kill.
     */
    private void startPinTask(ActiveNpc npc, Player npcPlayer) {
        Location pin = npc.spawnLocation().clone();
        UUID owner = npc.owner();
        UUID token = npc.token();
        UUID entityId = npcPlayer.getUniqueId();
        ScheduledTask task = npcPlayer.getScheduler().runAtFixedRate(plugin, scheduled -> {
            try {
                ActiveNpc current = active.get(owner);
                if (current == null || !current.token().equals(token)) {
                    scheduled.cancel();
                    pinTasks.remove(entityId, scheduled);
                    return;
                }
                if (npcPlayer.isDead() || !npcPlayer.isValid() || npcPlayer.getHealth() <= 0.0D) {
                    scheduled.cancel();
                    pinTasks.remove(entityId, scheduled);
                    Entity replacement = null;
                    try {
                        replacement = current.npc().getEntity();
                    } catch (Throwable ignored) { }
                    if (replacement instanceof Player replacementPlayer
                            && !replacement.getUniqueId().equals(entityId)
                            && !replacementPlayer.isDead() && replacementPlayer.isValid()
                            && replacementPlayer.getHealth() > 0.0D) {
                        // Citizens recreated the entity: adopt it and keep pinning, do not kill.
                        ActiveNpc adopted = current.withEntityId(replacement.getUniqueId());
                        if (active.replace(owner, current, adopted)) {
                            startPinTask(adopted, replacementPlayer);
                        }
                        return;
                    }
                    if (npcPlayer.getHealth() <= 0.0D || npcPlayer.isDead()) {
                        // Death event never arrived (Citizens): clean up as a kill.
                        handleNpcKilled(npcPlayer, npcPlayer.getKiller());
                    }
                    // Otherwise the chunk unloaded: expiry / join handling owns the NPC from here.
                    return;
                }
                npcPlayer.setVelocity(new Vector(0, 0, 0));
                Location at = npcPlayer.getLocation();
                if (at.getWorld() == null || !at.getWorld().equals(pin.getWorld())
                        || at.distanceSquared(pin) > 0.0001D) {
                    npcPlayer.teleport(pin);
                    npcPlayer.setVelocity(new Vector(0, 0, 0));
                }
            } catch (Throwable throwable) {
                plugin.getLogger().log(Level.WARNING,
                        "[NPC-DEBUG] pin task failed (continuing)", throwable);
            }
        }, () -> pinTasks.remove(entityId), 1L, 1L);
        if (task != null) {
            ScheduledTask previous = pinTasks.put(entityId, task);
            if (previous != null) previous.cancel();
        } else {
            plugin.getLogger().warning("[NPC-DEBUG] pin task could not be scheduled for " + npcPlayer.getName());
        }
    }

    private void cancelPinTask(UUID entityId) {
        if (entityId == null) return;
        ScheduledTask task = pinTasks.remove(entityId);
        if (task != null) {
            try { task.cancel(); } catch (Throwable ignored) { }
        }
    }

    /**
     * Turns off Citizens' own knockback handling for this NPC, reflectively.
     * The compile-time stub's NPC.data() does not exist on the server's
     * Citizens 2.0.45, so accessors are probed at runtime in order:
     * npc.data(), npc.getData(), then the metadata store is written with the
     * NPC.Metadata.KNOCKBACK enum constant if present, else a "knockback"
     * string key. Every step is isolated; failure only logs.
     */
    private void disableKnockbackMetadata(NPC npc, Player player) {
        Object store = metadataStore(npc);
        if (store == null) {
            plugin.getLogger().warning("[NPC-DEBUG] knockback metadata failed: no data()/getData() accessor"
                    + " player=" + player.getName());
            return;
        }
        // Preferred key: NPC.Metadata.KNOCKBACK enum constant.
        try {
            Class<?> metadataClass = Class.forName("net.citizensnpcs.api.npc.NPC$Metadata");
            @SuppressWarnings({"unchecked", "rawtypes"})
            Object knockbackKey = Enum.valueOf((Class<Enum>) metadataClass, "KNOCKBACK");
            store.getClass().getMethod("set", metadataClass, Object.class)
                    .invoke(store, knockbackKey, Boolean.FALSE);
            plugin.getLogger().info("[NPC-DEBUG] knockback metadata disabled + NPC.Metadata.KNOCKBACK=false player="
                    + player.getName());
            return;
        } catch (Throwable ignored) {
            // enum or typed set() absent; fall through to the string key
        }
        try {
            store.getClass().getMethod("set", String.class, Object.class)
                    .invoke(store, "knockback", Boolean.FALSE);
            plugin.getLogger().info("[NPC-DEBUG] knockback metadata disabled + \"knockback\"=false player="
                    + player.getName());
        } catch (Throwable throwable) {
            plugin.getLogger().log(Level.WARNING,
                    "[NPC-DEBUG] knockback metadata failed player=" + player.getName() + " (continuing)", throwable);
        }
    }

    /**
     * Stops Citizens navigation and all entity motion so the NPC cannot wander
     * or be pushed. Never calls Navigator.setPaused: the server's Citizens
     * 2.0.45 has no such method (NoSuchMethodError). Each step is isolated.
     */
    private void freezeNpc(NPC npc, Player npcPlayer) {
        try {
            Object navigator = npc.getClass().getMethod("getNavigator").invoke(npc);
            if (navigator != null) {
                try {
                    navigator.getClass().getMethod("cancelNavigation").invoke(navigator);
                } catch (Throwable throwable) {
                    plugin.getLogger().log(Level.WARNING,
                            "[NPC-DEBUG] cancelNavigation failed (continuing)", throwable);
                }
            }
        } catch (Throwable throwable) {
            plugin.getLogger().log(Level.WARNING,
                    "[NPC-DEBUG] getNavigator failed (continuing)", throwable);
        }
        npcPlayer.setVelocity(new Vector(0, 0, 0));
        npcPlayer.setGravity(false);
        npcPlayer.setWalkSpeed(0.0F);
        npcPlayer.setFlySpeed(0.0F);
        npcPlayer.setFallDistance(0.0F);
    }

    private void npcDebug(Player player, String step) {
        plugin.getLogger().info("[NPC-DEBUG] step=" + step + " player=" + player.getName());
    }

    private void applySkin(NPC npc, Player player) {
        SkinTrait skin = npc.getOrAddTrait(SkinTrait.class);
        try {
            for (ProfileProperty property : player.getPlayerProfile().getProperties()) {
                if ("textures".equals(property.getName()) && property.getSignature() != null) {
                    skin.setSkinPersistent(player.getName(), property.getSignature(), property.getValue());
                    return;
                }
            }
        } catch (Throwable ignored) {
            // fall through to the name based lookup
        }
        skin.setSkinName(player.getName());
    }

    private void clearPlayerState(Player player) {
        player.getInventory().clear();
        player.setExp(0.0F);
        player.setLevel(0);
        player.setTotalExperience(0);
    }

    /** Per-slot deep copy: ItemStack.clone() copies meta/durability, unlike an array clone. */
    private static ItemStack[] deepCloneContents(ItemStack[] contents) {
        if (contents == null) return new ItemStack[0];
        ItemStack[] copy = new ItemStack[contents.length];
        for (int slot = 0; slot < contents.length; slot++) {
            ItemStack item = contents[slot];
            copy[slot] = item == null ? null : item.clone();
        }
        return copy;
    }

    /** Empties an NPC inventory completely so an orphan has nothing left to drop or hand out. */
    private void stripInventory(Player npcPlayer) {
        try {
            npcPlayer.getInventory().clear();
            npcPlayer.getInventory().setArmorContents(new ItemStack[4]);
            npcPlayer.getInventory().setItemInOffHand(null);
            npcPlayer.getInventory().setItemInMainHand(null);
        } catch (Throwable throwable) {
            plugin.getLogger().log(Level.WARNING, "[NPC-DEBUG] strip NPC inventory failed", throwable);
        }
    }

    private void expire(UUID owner, UUID token) {
        ActiveNpc npc = active.get(owner);
        if (npc == null || !npc.token().equals(token)) return;
        if (!active.remove(owner, npc)) return; // claimed by join/death handling
        if (isNpcDead(npc)) {
            // Killed but the death was never processed: expiry must not refund the owner.
            processKilled(npc, npc.spawnLocation(), null, null, null, false);
            return;
        }
        // The NPC survived its full despawn window: the owner waited it out
        // offline, so no relog guard applies when they eventually return.
        clearNpcAttack(owner, token);
        // Reconcile pending from what the NPC actually still holds (durability,
        // consumed items), then strip + synchronously destroy and confirm before the owner can
        // ever be handed the items back on join.
        LiveState live = captureLive(npc);
        if (live != null) syncPendingFromActual(npc, live);
        cancelPinTask(npc.entityId());
        destroyAndConfirm(npc);
    }

    // ------------------------------------------------- synchronous destroy + tombstones

    private boolean destroyAndConfirm(ActiveNpc npc) {
        return destroyAndConfirm(npc.owner(), npc.ownerName(), npc.npc(), npc.citizensId(), npc.token(),
                npc.spawnLocation(), npc.ticketHeld());
    }

    /**
     * Strips the NPC inventory, destroys the NPC on the current thread, and verifies it is actually
     * gone (entity dead/invalid and Citizens no longer reporting it spawned). Callers must only hand
     * pending items back after this returns, whether it confirmed or not: on failure a tombstone is
     * left behind that makes the stripped orphan damage-proof and drop-proof, and destruction is
     * retried on the NPC's region thread. Returns true only when disappearance is confirmed.
     */
    private boolean destroyAndConfirm(UUID owner, String ownerName, NPC npc, int citizensId, UUID token,
                                      Location spawnLocation, boolean ticketHeld) {
        Entity entity = null;
        try {
            entity = npc == null ? null : npc.getEntity();
        } catch (Throwable ignored) { }
        if (entity instanceof Player npcPlayer) stripInventory(npcPlayer);
        cancelPinTask(entity == null ? null : entity.getUniqueId());

        boolean gone = tryDestroy(npc, entity);
        if (gone) {
            tombstones.remove(token);
            if (ticketHeld) releaseTicket(spawnLocation);
            return true;
        }
        Tombstone tombstone = new Tombstone(owner, ownerName, npc, citizensId, token,
                entity == null ? null : entity.getUniqueId(), entity,
                spawnLocation == null ? null : spawnLocation.clone(), ticketHeld);
        tombstones.put(token, tombstone);
        plugin.getLogger().warning("[NPC-DEBUG] NPC destroy not confirmed owner=" + ownerName
                + " citizensId=" + citizensId + "; tombstone retained, orphan stripped and drop-proof");
        scheduleTombstoneRetry(tombstone, 20L);
        return false;
    }

    /** One destroy attempt plus disappearance verification. Never throws. */
    private boolean tryDestroy(NPC npc, Entity entity) {
        if (entity instanceof Player npcPlayer) stripInventory(npcPlayer);
        try {
            if (npc != null) npc.destroy();
        } catch (Throwable throwable) {
            plugin.getLogger().warning("Could not remove combat NPC: " + throwable.getMessage());
        }
        if (isGone(npc, entity)) return true;
        // Citizens destroy did not take (or there is no NPC object): remove the entity directly.
        try {
            if (entity != null && entity.isValid()) entity.remove();
        } catch (Throwable ignored) { }
        return isGone(npc, entity);
    }

    private boolean isGone(NPC npc, Entity entity) {
        try {
            Entity current = entity;
            if (npc != null) {
                Entity fromNpc = null;
                try {
                    fromNpc = npc.getEntity();
                } catch (Throwable ignored) { }
                if (fromNpc != null) current = fromNpc;
            }
            if (current != null && current.isValid() && !current.isDead()) return false;
            Boolean spawned = isSpawned(npc);
            // Citizens still reports it spawned and we have no dead/invalid entity to prove
            // otherwise (e.g. entity momentarily unavailable): not confirmed gone.
            if (Boolean.TRUE.equals(spawned) && current == null) return false;
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void scheduleTombstoneRetry(Tombstone tombstone, long delayTicks) {
        Runnable retry = () -> retryTombstone(tombstone);
        try {
            Location location = tombstone.spawnLocation;
            if (location != null && location.getWorld() != null) {
                plugin.getServer().getRegionScheduler().runDelayed(plugin, location,
                        task -> retry.run(), delayTicks);
            } else {
                plugin.getServer().getGlobalRegionScheduler().runDelayed(plugin,
                        task -> retry.run(), delayTicks);
            }
        } catch (Throwable ignored) {
            // tombstone still intercepts damage/drops even if retries cannot be scheduled
        }
    }

    private void retryTombstone(Tombstone tombstone) {
        if (tombstones.get(tombstone.token) != tombstone) return; // already resolved
        NPC npc = tombstone.npc != null ? tombstone.npc : citizensNpcById(tombstone.citizensId);
        Entity entity = tombstone.entity;
        try {
            if (npc != null && npc.getEntity() != null) entity = npc.getEntity();
        } catch (Throwable ignored) { }
        if (entity != null && tombstone.entityId == null) tombstone.entityId = entity.getUniqueId();
        if (tryDestroy(npc, entity)) {
            tombstones.remove(tombstone.token, tombstone);
            if (tombstone.ticketHeld) releaseTicket(tombstone.spawnLocation);
            plugin.getLogger().info("[NPC-DEBUG] tombstoned NPC finally destroyed owner=" + tombstone.ownerName);
            return;
        }
        if (++tombstone.retries <= TOMBSTONE_MAX_RETRIES) {
            scheduleTombstoneRetry(tombstone, 100L);
        } else {
            plugin.getLogger().severe("[NPC-DEBUG] tombstoned NPC still present after "
                    + TOMBSTONE_MAX_RETRIES + " retries owner=" + tombstone.ownerName
                    + " citizensId=" + tombstone.citizensId + "; tombstone retained indefinitely");
        }
    }

    /**
     * Sweeps Citizens NPCs carrying our owner stamp that are neither active nor already tombstoned
     * (restart/crash leftovers, failed destroys from before this run). Each is stripped and
     * destroyed-and-confirmed, or tombstoned. With {@code onlyOwner} set, only that owner's
     * orphans are touched (join-time sweep before pending is handed back).
     */
    private void scanOrphans(UUID onlyOwner) {
        Object registryObject;
        try {
            Object fresh = CitizensAPI.class.getMethod("getNPCRegistry").invoke(null);
            registryObject = fresh != null ? fresh : registry;
        } catch (Throwable ignored) {
            registryObject = registry;
        }
        if (!(registryObject instanceof Iterable<?> iterable)) return;
        List<NPC> snapshot = new ArrayList<>();
        try {
            for (Object candidate : iterable) {
                if (candidate instanceof NPC npc) snapshot.add(npc);
            }
        } catch (Throwable ignored) {
            return;
        }
        for (NPC npc : snapshot) {
            try {
                Entity entity = null;
                try {
                    entity = npc.getEntity();
                } catch (Throwable ignored) { }
                UUID stampedOwner = ownerOf(entity);
                UUID stampedToken = tokenOf(entity);
                if (stampedOwner == null) {
                    Object metaOwner = getNpcMetadata(npc, "raidpvp-owner");
                    if (metaOwner instanceof String raw) {
                        try {
                            stampedOwner = UUID.fromString(raw);
                        } catch (IllegalArgumentException ignored) { }
                    }
                }
                if (stampedToken == null) {
                    Object metaToken = getNpcMetadata(npc, "raidpvp-token");
                    if (metaToken instanceof String raw) {
                        try {
                            stampedToken = UUID.fromString(raw);
                        } catch (IllegalArgumentException ignored) { }
                    }
                }
                if (stampedOwner == null) continue;
                if (onlyOwner != null && !onlyOwner.equals(stampedOwner)) continue;
                ActiveNpc current = active.get(stampedOwner);
                if (current != null && (current.npc() == npc
                        || (stampedToken != null && stampedToken.equals(current.token()))
                        || (current.citizensId() >= 0 && current.citizensId() == citizensIdOf(npc)))) {
                    continue; // the live NPC, not an orphan
                }
                if (stampedToken != null && tombstones.containsKey(stampedToken)) continue;
                Location location = entity != null ? entity.getLocation().clone()
                        : current == null ? null : current.spawnLocation().clone();
                plugin.getLogger().warning("[NPC-DEBUG] sweeping orphan combat NPC owner=" + stampedOwner
                        + " citizensId=" + citizensIdOf(npc));
                destroyAndConfirm(stampedOwner, entity == null ? "?" : entity.getName(), npc,
                        citizensIdOf(npc), stampedToken == null ? UUID.randomUUID() : stampedToken,
                        location, false);
            } catch (Throwable throwable) {
                plugin.getLogger().log(Level.WARNING, "[NPC-DEBUG] orphan sweep failed for one NPC", throwable);
            }
        }
    }

    // ------------------------------------------------------------------ death

    @Override
    public void handleNpcDeath(EntityDeathEvent event) {
        Entity entity = event.getEntity();
        ActiveNpc npc = activeNpcOf(entity);
        if (npc == null) {
            // Tombstoned/unknown orphan: it was already settled and stripped, so its death must
            // drop nothing. Clear drops, finish destroying it, keep the tombstone until confirmed.
            if (isTombstonedNpc(entity)) {
                event.getDrops().clear();
                event.setDroppedExp(0);
                if (event instanceof PlayerDeathEvent playerDeath) {
                    playerDeath.setKeepInventory(false);
                    playerDeath.setKeepLevel(false);
                    playerDeath.deathMessage(null);
                }
                if (entity instanceof Player npcPlayer) stripInventory(npcPlayer);
                Tombstone tombstone = tombstoneOf(entity);
                NPC citizensNpc = tombstone != null && tombstone.npc != null
                        ? tombstone.npc : citizensNpcOf(entity);
                if (tryDestroy(citizensNpc, entity) && tombstone != null) {
                    tombstones.remove(tombstone.token, tombstone);
                    if (tombstone.ticketHeld) releaseTicket(tombstone.spawnLocation);
                }
            }
            return;
        }
        if (!active.remove(npc.owner(), npc)) return; // already handled

        event.getDrops().clear();
        event.setDroppedExp(0);
        if (event instanceof PlayerDeathEvent playerDeath) {
            // Do NOT suppress the death message: the vanilla one (localized,
            // with the weapon name) is exactly what should show when the NPC
            // is killed. The owner's login settlement death stays suppressed
            // via the settlement attempt, so it only shows once, right now.
            playerDeath.setKeepInventory(false);
            playerDeath.setKeepLevel(false);
        }
        Entity killer = entity instanceof org.bukkit.entity.LivingEntity living ? living.getKiller() : null;
        processKilled(npc, entity.getLocation(), killer, event, entity, true);
    }

    /** Fallback when no death event fires for the NPC (lethal-damage check / pin task / join check). */
    @Override
    public void handleNpcKilled(Entity entity, Entity killer) {
        ActiveNpc npc = activeNpcOf(entity);
        if (npc == null) return;
        if (!active.remove(npc.owner(), npc)) return; // already handled
        processKilled(npc, entity.getLocation(), killer, null, entity, true);
    }

    /**
     * The NPC was killed: owner is marked dead for next login, the NPC's actual remaining
     * inventory/exp drop per config (anything not dropped stays reserved), pending.yml saved.
     * Caller must already have removed the active record.
     */
    private void processKilled(ActiveNpc npc, Location location, Entity killer, EntityDeathEvent event,
                               Entity entity, boolean notifyNow) {
        UUID owner = npc.owner();
        // Killed NPCs settle through the login death, not a relog guard.
        clearNpcAttack(owner, npc.token());
        killed.add(owner);
        plugin.getLogger().info("[NPC-DEBUG] npc death owner=" + npc.ownerName()
                + " (" + owner + ") killer=" + (killer == null ? "null" : killer.getName())
                + " via=" + (event == null ? "fallback" : event.getClass().getSimpleName()));
        // Kill notification = the VANILLA death message, shown when the NPC dies:
        // - PlayerDeathEvent: its deathMessage component is left untouched in
        //   handleNpcDeath, so the server broadcasts the vanilla message itself.
        // - No player death event (plain EntityDeathEvent, or the Citizens
        //   fallback where no death event fires at all): broadcast a vanilla
        //   translatable death component built from the DamageSource, so the
        //   text/weapon/localization still come from vanilla, not from us.
        // The owner's login settlement death is suppressed via the settlement attempt,
        // and callers remove the active record first, so it shows exactly once.
        if (notifyNow && !(event instanceof PlayerDeathEvent)) {
            broadcastVanillaDeathMessage(npc, killer, event, entity);
        }

        // Reconcile from the NPC's actual remaining inventory first: durability loss and any
        // consumed item (e.g. a totem, if resurrection somehow happened) must not be refunded
        // through the pending record or the drops.
        Entity npcEntity = entity;
        if (npcEntity == null) {
            try {
                npcEntity = npc.npc().getEntity();
            } catch (Throwable ignored) { }
        }
        if (npcEntity instanceof Player npcPlayer) {
            syncPendingFromActual(npc, captureLive(npc, npcPlayer));
            stripInventory(npcPlayer);
        }

        PendingEntry entry = pending.get(owner);
        if (entry != null) {
            if (config.npcDropInventory()) {
                dropItems(entry, location);
                entry.items.clear();
            }
            if (config.npcDropExperience()) {
                if (event != null) {
                    event.setDroppedExp(entry.exp);
                } else if (entry.exp > 0 && location.getWorld() != null) {
                    location.getWorld().spawn(location, org.bukkit.entity.ExperienceOrb.class)
                            .setExperience(entry.exp);
                }
                entry.exp = 0;
            }
            // Whatever was not dropped stays reserved for the owner.
            if (entry.isEmpty()) pending.remove(owner);
        }
        PendingEntry remaining = pending.get(owner);
        if (remaining != null && !remaining.isEmpty()) killedKeep.add(owner);
        else killedKeep.remove(owner);
        savePending();

        cancelPinTask(npc.entityId());
        destroyAndConfirm(npc);
    }

    /**
     * Broadcasts the vanilla death message for an NPC death that produced no
     * PlayerDeathEvent (so the server will not show one itself). The component
     * is the vanilla translatable death message for the actual DamageSource
     * (e.g. death.attack.player / death.attack.player.item with the named
     * weapon), rendered in each client's language -- no custom text.
     */
    private void broadcastVanillaDeathMessage(ActiveNpc npc, Entity killer,
                                              EntityDeathEvent event, Entity entity) {
        try {
            DamageSource source = event != null ? event.getDamageSource() : null;
            if (source == null && entity != null && entity.getLastDamageCause() != null) {
                source = entity.getLastDamageCause().getDamageSource();
            }
            Entity resolved = killer;
            if (resolved == null && source != null) resolved = source.getCausingEntity();
            if (resolved instanceof org.bukkit.entity.Projectile projectile
                    && projectile.getShooter() instanceof Entity shooter) {
                resolved = shooter;
            }
            if (resolved != null && resolved.getUniqueId().equals(npc.entityId())) resolved = null;

            String key = source != null && source.getDamageType() != null
                    ? source.getDamageType().getTranslationKey()
                    : "death.attack.generic";
            Component victim = Component.text(npc.ownerName());
            Component message;
            if (resolved == null) {
                // Vanilla environmental deaths only take the victim argument.
                message = Component.translatable(key, victim);
            } else {
                Component weapon = namedWeapon(resolved);
                if (weapon != null) {
                    message = Component.translatable(key + ".item",
                            victim, Component.text(resolved.getName()), weapon);
                } else {
                    message = Component.translatable(key,
                            victim, Component.text(resolved.getName()));
                }
            }
            plugin.getServer().getGlobalRegionScheduler().execute(plugin,
                    () -> plugin.getServer().sendMessage(message));
        } catch (Throwable throwable) {
            plugin.getLogger().warning("[NPC-DEBUG] vanilla death message failed: "
                    + throwable.getMessage());
        }
    }

    /** The killer's held item name component if it has a custom name (vanilla ".item" variant), else null. */
    private Component namedWeapon(Entity killer) {
        try {
            if (!(killer instanceof org.bukkit.entity.LivingEntity living)) return null;
            ItemStack hand = living.getEquipment() == null ? null
                    : living.getEquipment().getItemInMainHand();
            if (hand == null || hand.getType().isAir() || !hand.hasItemMeta()) return null;
            return hand.getItemMeta().hasDisplayName() ? hand.getItemMeta().displayName() : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void dropItems(PendingEntry entry, Location location) {
        if (location.getWorld() == null) return;
        for (ItemStack item : entry.items.values()) {
            if (item != null && !item.getType().isAir() && item.getAmount() > 0) {
                location.getWorld().dropItemNaturally(location, item.clone());
            }
        }
    }

    // ------------------------------------------------------------------ join / settlement

    @Override
    public void handleJoin(Player player) {
        UUID id = player.getUniqueId();

        // Destroy stamped orphans of this owner (restart leftovers etc.) before anything is handed back.
        scanOrphans(id);

        // The owner is back while the NPC still stands: they simply take its place.
        ActiveNpc npc = active.remove(id);
        LiveState live = null;
        if (npc != null && !isNpcDead(npc)) {
            // Relog guard: if this NPC was attacked, reconnecting must not wash
            // the fight. The join listener consumes this and puts the owner back
            // into combat synchronously, so an immediate re-logout spawns a
            // fresh NPC with their current inventory/health. A killed NPC takes
            // the settlement-death path below instead (no guard), and an expired
            // NPC was already cleared by expire().
            NpcAttack attack = npcAttacks.remove(id);
            if (attack != null && attack.token().equals(npc.token())) {
                pendingRelogGuards.put(id, new PendingRelogGuard(
                        new RelogGuard(attack.attackerId(), attack.attackerName()),
                        System.currentTimeMillis() + 30_000L));
                plugin.getLogger().info("[NPC-DEBUG] relog guard armed owner=" + player.getName()
                        + " attacker=" + attack.attackerName());
            }
        } else {
            npcAttacks.remove(id);
        }
        if (npc != null && isNpcDead(npc)) {
            // NPC was killed but its death was never processed: do not restore
            // the owner at the NPC position; treat as killed (dies on login).
            processKilled(npc, npc.spawnLocation(), null, null, null, false);
        } else if (npc != null) {
            live = captureLive(npc);
            if (live != null) syncPendingFromActual(npc, live);
            cancelPinTask(npc.entityId());
            // Synchronous strip + destroy + confirm BEFORE pending is restored. If confirmation
            // fails, the tombstone keeps the stripped orphan damage/drop-proof, so restoring
            // pending still cannot duplicate anything.
            destroyAndConfirm(npc);
        }

        if (killed.contains(id)) {
            startSettlement(player);
            return;
        }

        restorePending(player, true);
        if (live != null) applyLive(player, live);
    }

    /**
     * Starts the single timed settlement attempt for an owner whose NPC was killed.
     * {@code killed} stays set until the death is confirmed; the attempt's flags expire with it,
     * so keep-inventory can never leak into a later, unrelated death.
     */
    private void startSettlement(Player player) {
        UUID id = player.getUniqueId();
        PendingEntry entry = pending.get(id);
        boolean keep = killedKeep.contains(id) || (entry != null && !entry.isEmpty());
        Settlement settlement = new Settlement(UUID.randomUUID(), keep,
                System.currentTimeMillis() + SETTLEMENT_TIMEOUT_MILLIS);
        settlements.put(id, settlement);

        // Anything the NPC did not drop is restored first (keep-on-death then protects it),
        // then every totem is escrowed so resurrection cannot cancel the settlement death.
        restorePending(player, false);
        settlement.escrow.addAll(stripTotems(player));

        player.sendMessage(Text.color(config.message("npc-killed")));
        // Die immediately on join (death screen, then respawn point) instead of
        // flashing alive at the NPC position for a couple of ticks first.
        attemptSettlementKill(player, settlement);
        scheduleSettlementRetry(player, settlement, 1L);
    }

    private void attemptSettlementKill(Player player, Settlement settlement) {
        if (settlement.deathConfirmed || player.isDead() || !player.isOnline()) return;
        // Totems acquired mid-attempt (friend, chest, cursor) are escrowed too.
        settlement.escrow.addAll(stripTotems(player));
        player.setHealth(0.0D);
    }

    private void scheduleSettlementRetry(Player player, Settlement settlement, long delayTicks) {
        try {
            player.getScheduler().runDelayed(plugin, task -> {
                if (settlements.get(player.getUniqueId()) != settlement || settlement.deathConfirmed) return;
                if (!player.isOnline()) {
                    abandonSettlement(player.getUniqueId(), settlement, "owner went offline");
                    return;
                }
                if (System.currentTimeMillis() > settlement.deadlineMillis) {
                    abandonSettlement(player.getUniqueId(), settlement, "attempt timed out");
                    return;
                }
                attemptSettlementKill(player, settlement);
                if (!settlement.deathConfirmed) scheduleSettlementRetry(player, settlement, 5L);
            }, () -> abandonSettlement(player.getUniqueId(), settlement, "owner entity retired"), delayTicks);
        } catch (Throwable throwable) {
            plugin.getLogger().log(Level.WARNING, "[NPC-DEBUG] could not schedule settlement retry owner="
                    + player.getName(), throwable);
        }
    }

    /**
     * Ends an attempt without a confirmed death: flags die with the attempt, escrowed totems go
     * back into pending (never lost, never duplicated), and {@code killed} remains set so the next
     * login starts a fresh attempt.
     */
    private void abandonSettlement(UUID owner, Settlement settlement, String reason) {
        if (settlement.deathConfirmed) return;
        if (!settlements.remove(owner, settlement)) return;
        mergeItemsToPending(owner, settlement.escrow);
        settlement.escrow.clear();
        plugin.getLogger().warning("[NPC-DEBUG] settlement attempt abandoned owner=" + owner
                + " reason=" + reason + "; killed flag retained for next login");
    }

    /** Removes every totem of undying from the player's inventory/cursor; returns them for escrow. */
    private List<ItemStack> stripTotems(Player player) {
        List<ItemStack> removed = new ArrayList<>();
        try {
            PlayerInventory inventory = player.getInventory();
            ItemStack[] contents = inventory.getContents();
            boolean changed = false;
            for (int slot = 0; slot < contents.length; slot++) {
                ItemStack item = contents[slot];
                if (item != null && item.getType() == Material.TOTEM_OF_UNDYING) {
                    removed.add(item.clone());
                    contents[slot] = null;
                    changed = true;
                }
            }
            if (changed) inventory.setContents(contents);
            ItemStack cursor = player.getItemOnCursor();
            if (cursor != null && cursor.getType() == Material.TOTEM_OF_UNDYING) {
                removed.add(cursor.clone());
                player.setItemOnCursor(null);
            }
        } catch (Throwable throwable) {
            plugin.getLogger().log(Level.WARNING, "[NPC-DEBUG] strip totems failed owner="
                    + player.getName(), throwable);
        }
        return removed;
    }

    private void stripTotemsIntoEscrow(Player player, Settlement settlement) {
        List<ItemStack> removed = stripTotems(player);
        if (settlement != null && !settlement.deathConfirmed) settlement.escrow.addAll(removed);
        else mergeItemsToPending(player.getUniqueId(), removed);
    }

    /** Parks items in pending.yml (overflow slots) so they survive logout/restart exactly once. */
    private void mergeItemsToPending(UUID owner, List<ItemStack> items) {
        if (items == null || items.isEmpty()) return;
        PendingEntry entry = pending.computeIfAbsent(owner, ignored -> new PendingEntry());
        int slot = 1000;
        for (ItemStack item : items) {
            if (item == null || item.getType().isAir() || item.getAmount() <= 0) continue;
            while (entry.items.containsKey(slot)) slot++;
            entry.items.put(slot++, item.clone());
        }
        savePending();
    }

    @Override
    public boolean isSettlementPending(UUID playerId) {
        Settlement settlement = settlements.get(playerId);
        return settlement != null && !settlement.deathConfirmed
                && System.currentTimeMillis() <= settlement.deadlineMillis;
    }

    @Override
    public boolean consumeKeepOnDeath(UUID playerId) {
        Settlement settlement = settlements.get(playerId);
        if (settlement == null) return false;
        // Idempotent within the attempt: if another plugin cancels this death event, the retry's
        // death event must see the same flags. Once the death is confirmed they stop applying
        // immediately, so they can never leak into a later unrelated death.
        return settlement.keep && !settlement.deathConfirmed
                && System.currentTimeMillis() <= settlement.deadlineMillis;
    }

    @Override
    public boolean consumeSettlementDeath(UUID playerId) {
        Settlement settlement = settlements.get(playerId);
        return settlement != null && !settlement.deathConfirmed
                && System.currentTimeMillis() <= settlement.deadlineMillis;
    }

    @Override
    public boolean consumeSettlementKill(UUID playerId) {
        Settlement settlement = settlements.get(playerId);
        if (settlement == null) return false;
        if (settlement.deathConfirmed) {
            if (settlement.killConsumed) return false;
            settlement.killConsumed = true;
            return true;
        }
        return System.currentTimeMillis() <= settlement.deadlineMillis;
    }

    /**
     * The settlement death event actually happened (MONITOR, not cancelled): only now is
     * {@code killed} cleared. Escrowed totems drop at the death location when inventory is not
     * kept, or are handed back on respawn when it is.
     */
    @Override
    public void confirmSettlementDeath(Player player) {
        UUID id = player.getUniqueId();
        Settlement settlement = settlements.get(id);
        if (settlement == null || settlement.deathConfirmed) return;
        if (System.currentTimeMillis() > settlement.deadlineMillis) return; // unrelated late death
        settlement.deathConfirmed = true;
        killed.remove(id);
        killedKeep.remove(id);
        savePending();
        if (!settlement.keep && !settlement.escrow.isEmpty()) {
            Location at = player.getLocation();
            if (at.getWorld() != null) {
                for (ItemStack item : settlement.escrow) {
                    at.getWorld().dropItemNaturally(at, item.clone());
                }
            }
            settlement.escrow.clear();
        }
        // Keep the record briefly so BackBlockListener (MONITOR, registered after PlayerListener)
        // can still consume the settlement-kill flag; escrow awaiting respawn keeps it longer.
        scheduleSettlementCleanup(id, settlement, settlement.escrow.isEmpty() ? 2L : 600L);
    }

    private void scheduleSettlementCleanup(UUID owner, Settlement settlement, long delayTicks) {
        try {
            plugin.getServer().getGlobalRegionScheduler().runDelayed(plugin, task -> {
                if (settlements.get(owner) != settlement) return;
                if (!settlement.escrow.isEmpty()) {
                    // Respawn never came (death-screen quit is handled on quit; this is the backstop).
                    mergeItemsToPending(owner, settlement.escrow);
                    settlement.escrow.clear();
                }
                settlements.remove(owner, settlement);
            }, delayTicks);
        } catch (Throwable ignored) {
            // record is inert once deathConfirmed and killConsumed; quit/respawn also clear it
        }
    }

    @Override
    public void handleRespawn(Player player) {
        Settlement settlement = settlements.get(player.getUniqueId());
        if (settlement == null) return;
        if (!settlement.deathConfirmed) {
            // Respawned while a settlement death is still owed (e.g. joined dead): keep trying
            // within the attempt window instead of letting the respawn cancel the settlement.
            if (System.currentTimeMillis() <= settlement.deadlineMillis) {
                scheduleSettlementRetry(player, settlement, 1L);
            }
            return;
        }
        settlements.remove(player.getUniqueId(), settlement);
        for (ItemStack item : settlement.escrow) {
            for (ItemStack left : player.getInventory().addItem(item.clone()).values()) {
                player.getWorld().dropItemNaturally(player.getLocation(), left);
            }
        }
        settlement.escrow.clear();
    }

    @Override
    public void handleSettlementQuit(Player player) {
        Settlement settlement = settlements.get(player.getUniqueId());
        if (settlement == null) return;
        settlements.remove(player.getUniqueId(), settlement);
        if (!settlement.escrow.isEmpty()) {
            // Totems are parked in pending: returned on next join (and re-escrowed if a
            // settlement death is still owed), never lost and never duplicated.
            mergeItemsToPending(player.getUniqueId(), settlement.escrow);
            settlement.escrow.clear();
        }
        if (!settlement.deathConfirmed) {
            plugin.getLogger().warning("[NPC-DEBUG] owner quit during settlement attempt owner="
                    + player.getName() + "; killed flag retained for next login");
        }
    }

    /** True if the NPC entity is gone/dead. Unknown (chunk unloaded) counts as alive. */
    private boolean isNpcDead(ActiveNpc npc) {
        try {
            Entity entity = npc.npc().getEntity();
            if (entity != null) {
                return entity.isDead() || !entity.isValid()
                        || (entity instanceof org.bukkit.entity.LivingEntity living && living.getHealth() <= 0.0D);
            }
            // No entity: only dead if Citizens says it is not spawned.
            return Boolean.FALSE.equals(isSpawned(npc.npc()));
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Health, absorption, position and actual remaining inventory of the NPC. Null if unreadable. */
    private LiveState captureLive(ActiveNpc npc) {
        try {
            Entity entity = npc.npc().getEntity();
            if (entity instanceof Player npcPlayer) return captureLive(npc, npcPlayer);
        } catch (Throwable ignored) {
            // e.g. the NPC's chunk is unloaded or Folia refuses the cross-thread read
        }
        return null;
    }

    private LiveState captureLive(ActiveNpc npc, Player npcPlayer) {
        try {
            return new LiveState(npcPlayer.getHealth(), npcPlayer.getAbsorptionAmount(),
                    npcPlayer.getLocation().clone(),
                    deepCloneContents(npcPlayer.getInventory().getContents()));
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Reconciles the pending record with what the NPC actually still holds, so durability loss,
     * consumed totems/items and anything else the NPC used up are settled from reality instead
     * of refunding the original snapshot. Experience stays as recorded (NPCs gain none: pickup
     * and exp-change are blocked for combat NPCs).
     */
    private void syncPendingFromActual(ActiveNpc npc, LiveState live) {
        if (live == null || live.contents() == null) return;
        boolean hasItems = false;
        for (ItemStack item : live.contents()) {
            if (item != null && !item.getType().isAir() && item.getAmount() > 0) {
                hasItems = true;
                break;
            }
        }
        PendingEntry entry = pending.get(npc.owner());
        if (entry == null && !hasItems) return;
        if (entry == null) {
            entry = new PendingEntry();
            pending.put(npc.owner(), entry);
        }
        entry.items.clear();
        for (int slot = 0; slot < live.contents().length; slot++) {
            ItemStack item = live.contents()[slot];
            if (item != null && !item.getType().isAir() && item.getAmount() > 0) {
                entry.items.put(slot, item.clone());
            }
        }
        if (live.health() > 0.0D) entry.health = Math.max(1.0D, live.health());
        savePending();
    }

    private void applyLive(Player player, LiveState live) {
        double maxHealth = player.getMaxHealth();
        player.setHealth(Math.max(1.0D, Math.min(maxHealth, live.health())));
        player.setAbsorptionAmount(live.absorption());
        if (live.location() != null && live.location().getWorld() != null) {
            player.teleportAsync(live.location());
        }
    }

    /** Returns held items, experience and health to the player. Must run on the player's thread.
     *  Callers must have stripped/destroyed (or tombstoned) any NPC copy first. */
    private void restorePending(Player player, boolean notify) {
        PendingEntry entry = pending.remove(player.getUniqueId());
        if (entry == null) return;
        savePending();

        PlayerInventory inventory = player.getInventory();
        for (Map.Entry<Integer, ItemStack> slotItem : entry.items.entrySet()) {
            ItemStack item = slotItem.getValue();
            int slot = slotItem.getKey();
            ItemStack current = slot >= 0 && slot < inventory.getSize() ? inventory.getItem(slot) : null;
            if (slot >= 0 && slot < inventory.getSize() && (current == null || current.getType().isAir())) {
                inventory.setItem(slot, item);
                continue;
            }
            for (ItemStack left : inventory.addItem(item).values()) {
                player.getWorld().dropItemNaturally(player.getLocation(), left);
            }
        }
        if (entry.exp > 0) player.giveExp(entry.exp, false);
        if (entry.health > 0.0D) {
            player.setHealth(Math.max(1.0D, Math.min(player.getMaxHealth(), entry.health)));
        }
        if (notify) player.sendMessage(Text.color(config.message("npc-returned")));
    }

    // ------------------------------------------------------------------ chunk tickets

    private String ticketKey(World world, int chunkX, int chunkZ) {
        return world.getUID() + ":" + chunkX + ":" + chunkZ;
    }

    private boolean acquireTicket(Location location) {
        World world = location.getWorld();
        if (world == null) return false;
        int chunkX = location.getBlockX() >> 4;
        int chunkZ = location.getBlockZ() >> 4;
        try {
            ticketRefs.merge(ticketKey(world, chunkX, chunkZ), 1, Integer::sum);
            world.addPluginChunkTicket(chunkX, chunkZ, plugin);
            return true;
        } catch (Throwable throwable) {
            return false;
        }
    }

    /** Releases the ticket of the chunk the NPC was spawned in (not wherever it wandered off to).
     *  Only called once destruction is confirmed, so a tombstoned orphan's chunk stays loaded. */
    private void releaseTicket(Location spawnLocation) {
        if (spawnLocation == null) return;
        World world = spawnLocation.getWorld();
        if (world == null) return;
        int chunkX = spawnLocation.getBlockX() >> 4;
        int chunkZ = spawnLocation.getBlockZ() >> 4;
        ticketRefs.compute(ticketKey(world, chunkX, chunkZ), (key, count) -> {
            if (count == null) return null;
            if (count <= 1) {
                try {
                    world.removePluginChunkTicket(chunkX, chunkZ, plugin);
                } catch (Throwable ignored) {
                    // chunk ticket removal is best effort
                }
                return null;
            }
            return count - 1;
        });
    }

    // ------------------------------------------------------------------ persistence

    private void loadPending() {
        if (!dataFile.isFile()) return;
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(dataFile);
        ConfigurationSection root = yaml.getConfigurationSection("pending");
        if (root != null) {
            for (String key : root.getKeys(false)) {
                UUID id;
                try {
                    id = UUID.fromString(key);
                } catch (IllegalArgumentException ignored) {
                    continue;
                }
                ConfigurationSection section = root.getConfigurationSection(key);
                if (section == null) continue;
                PendingEntry entry = new PendingEntry();
                entry.exp = Math.max(0, section.getInt("exp", 0));
                entry.health = section.getDouble("health", -1.0D);
                ConfigurationSection items = section.getConfigurationSection("items");
                if (items != null) {
                    for (String slotKey : items.getKeys(false)) {
                        ItemStack item = items.getItemStack(slotKey);
                        if (item == null || item.getType().isAir()) continue;
                        try {
                            entry.items.put(Integer.parseInt(slotKey), item);
                        } catch (NumberFormatException ignored) {
                            // skip corrupt slot
                        }
                    }
                }
                if (!entry.isEmpty()) pending.put(id, entry);
            }
        }
        for (String raw : yaml.getStringList("killed")) {
            try {
                killed.add(UUID.fromString(raw));
            } catch (IllegalArgumentException ignored) {
                // skip corrupt id
            }
        }
        for (String raw : yaml.getStringList("killed-keep")) {
            try {
                killedKeep.add(UUID.fromString(raw));
            } catch (IllegalArgumentException ignored) {
                // skip corrupt id
            }
        }
        if (!pending.isEmpty()) {
            plugin.getLogger().info("Loaded " + pending.size() + " pending combat-logout inventory record(s); they are returned on the owners' next login.");
        }
    }

    private void savePending() {
        synchronized (fileLock) {
            YamlConfiguration yaml = new YamlConfiguration();
            for (Map.Entry<UUID, PendingEntry> record : new ArrayList<>(pending.entrySet())) {
                String base = "pending." + record.getKey();
                yaml.set(base + ".exp", record.getValue().exp);
                yaml.set(base + ".health", record.getValue().health);
                for (Map.Entry<Integer, ItemStack> item : record.getValue().items.entrySet()) {
                    yaml.set(base + ".items." + item.getKey(), item.getValue());
                }
            }
            List<String> killedIds = new ArrayList<>();
            for (UUID id : killed) killedIds.add(id.toString());
            yaml.set("killed", killedIds);
            List<String> killedKeepIds = new ArrayList<>();
            for (UUID id : killedKeep) killedKeepIds.add(id.toString());
            yaml.set("killed-keep", killedKeepIds);
            try {
                File folder = dataFile.getParentFile();
                if (folder != null && !folder.exists() && !folder.mkdirs()) {
                    throw new IOException("Could not create " + folder);
                }
                File temp = new File(folder, dataFile.getName() + ".tmp");
                yaml.save(temp);
                Files.move(temp.toPath(), dataFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException exception) {
                plugin.getLogger().severe("Could not save pending.yml: " + exception.getMessage());
            }
        }
    }

    // ------------------------------------------------------------------ shutdown

    @Override
    public void shutdown() {
        // pending.yml already holds every item; the owners get them back on their next login.
        // Strip before destroying so a Citizens NPC that survives the restart holds nothing.
        for (ActiveNpc npc : new ArrayList<>(active.values())) {
            cancelPinTask(npc.entityId());
            try {
                Entity entity = npc.npc().getEntity();
                if (entity instanceof Player npcPlayer) stripInventory(npcPlayer);
            } catch (Throwable ignored) { }
            try {
                npc.npc().destroy();
            } catch (Throwable ignored) {
                // best effort while shutting down; the startup orphan sweep is the backstop
            }
        }
        active.clear();
        for (Tombstone tombstone : new ArrayList<>(tombstones.values())) {
            try {
                if (tombstone.entity instanceof Player npcPlayer) stripInventory(npcPlayer);
                if (tombstone.npc != null) tombstone.npc.destroy();
            } catch (Throwable ignored) { }
        }
        tombstones.clear();
        for (Map.Entry<UUID, Settlement> record : new ArrayList<>(settlements.entrySet())) {
            mergeItemsToPending(record.getKey(), record.getValue().escrow);
            record.getValue().escrow.clear();
        }
        settlements.clear();
        for (ScheduledTask task : new ArrayList<>(pinTasks.values())) {
            try { task.cancel(); } catch (Throwable ignored) { }
        }
        pinTasks.clear();
        ticketRefs.clear();
        npcAttacks.clear();
        pendingRelogGuards.clear();
        savePending();
    }

    private record ActiveNpc(UUID owner, String ownerName, NPC npc, UUID entityId, int citizensId,
                             UUID token, Location spawnLocation, boolean ticketHeld) {
        ActiveNpc withEntityId(UUID newEntityId) {
            return new ActiveNpc(owner, ownerName, npc, newEntityId, citizensId, token, spawnLocation, ticketHeld);
        }
    }

    private record SpawnedNpc(NPC npc, Entity entity, Player playerEntity, String nameUsed) { }

    /** Last player attack on an active NPC, bound to that NPC's spawn token. */
    private record NpcAttack(UUID token, UUID attackerId, String attackerName, long atMillis) { }

    /** A relog guard captured at join, waiting for the join listener to consume it. */
    private record PendingRelogGuard(RelogGuard guard, long expiresAtMillis) { }

    private record LiveState(double health, double absorption, Location location, ItemStack[] contents) { }

    /** An NPC whose destruction could not be confirmed: stripped, damage/drop-proof, retried. */
    private static final class Tombstone {
        final UUID owner;
        final String ownerName;
        final NPC npc;
        final int citizensId;
        final UUID token;
        UUID entityId;
        final Entity entity;
        final Location spawnLocation;
        final boolean ticketHeld;
        int retries;

        Tombstone(UUID owner, String ownerName, NPC npc, int citizensId, UUID token,
                  UUID entityId, Entity entity, Location spawnLocation, boolean ticketHeld) {
            this.owner = owner;
            this.ownerName = ownerName;
            this.npc = npc;
            this.citizensId = citizensId;
            this.token = token;
            this.entityId = entityId;
            this.entity = entity;
            this.spawnLocation = spawnLocation;
            this.ticketHeld = ticketHeld;
        }
    }

    /** One login-settlement attempt: flags and totem escrow live and die with it. */
    private static final class Settlement {
        final UUID token;
        final boolean keep;
        final long deadlineMillis;
        final List<ItemStack> escrow = new ArrayList<>();
        volatile boolean deathConfirmed;
        volatile boolean killConsumed;

        Settlement(UUID token, boolean keep, long deadlineMillis) {
            this.token = token;
            this.keep = keep;
            this.deadlineMillis = deadlineMillis;
        }
    }

    private static final class PendingEntry {
        final Map<Integer, ItemStack> items = new LinkedHashMap<>();
        int exp;
        /** Health to give back; negative = leave the player's own value. */
        double health = -1.0D;

        boolean isEmpty() { return items.isEmpty() && exp <= 0; }
    }
}
