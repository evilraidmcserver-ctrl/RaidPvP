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
 */
public final class CitizensCombatNpcService implements CombatNpcService {
    private final Plugin plugin;
    private final PluginConfig config;
    private final NPCRegistry registry;
    private final NamespacedKey ownerKey;
    private final File dataFile;
    private final Object fileLock = new Object();
    private final Map<UUID, ActiveNpc> active = new ConcurrentHashMap<>();
    /** Position-pin tasks by NPC entity id; cancelled when the NPC dies, expires or is removed. */
    private final Map<UUID, ScheduledTask> pinTasks = new ConcurrentHashMap<>();
    private final Map<UUID, PendingEntry> pending = new ConcurrentHashMap<>();
    private final Map<String, Integer> ticketRefs = new ConcurrentHashMap<>();
    /** Owners whose NPC was killed while they were offline: they die on their next login. */
    private final Set<UUID> killed = ConcurrentHashMap.newKeySet();
    /** Owners that die on login and keep what the NPC did not drop (consumed by the death event). */
    private final Set<UUID> keepOnDeath = ConcurrentHashMap.newKeySet();
    /** Owners dying on login as settlement for a killed NPC: suppress the vanilla death message
     *  (the kill was already broadcast when the NPC died). Consumed by the death event. */
    private final Set<UUID> settlementDeaths = ConcurrentHashMap.newKeySet();
    /** Settlement deaths that count as player kills for /back-/dback blocking; consumed by BackBlockListener. */
    private final Set<UUID> settlementKills = ConcurrentHashMap.newKeySet();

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
        this.dataFile = new File(plugin.getDataFolder(), "pending.yml");
        loadPending();
    }

    @Override public boolean isAvailable() { return true; }
    @Override public boolean hasActiveNpc(UUID playerId) { return active.containsKey(playerId); }

    @Override
    public boolean isCombatNpc(Entity entity) {
        return activeNpcOf(entity) != null;
    }

    /**
     * Finds the active record for an NPC entity. Primary key is the PDC owner
     * tag written at spawn; falls back to scanning active entity ids in case
     * Citizens recreates the entity and the PDC tag is lost.
     */
    private ActiveNpc activeNpcOf(Entity entity) {
        if (entity == null) return null;
        UUID owner = ownerOf(entity);
        if (owner != null) {
            ActiveNpc npc = active.get(owner);
            if (npc != null && npc.entityId().equals(entity.getUniqueId())) return npc;
        }
        for (ActiveNpc npc : active.values()) {
            if (npc.entityId().equals(entity.getUniqueId())) return npc;
        }
        return null;
    }

    @Override
    public Map.Entry<UUID, String> npcOwner(Entity entity) {
        ActiveNpc npc = activeNpcOf(entity);
        return npc == null ? null : Map.entry(npc.owner(), npc.ownerName());
    }

    @Override
    public Location pinLocation(Entity entity) {
        ActiveNpc npc = activeNpcOf(entity);
        return npc == null ? null : npc.spawnLocation().clone();
    }

    @Override
    public void rePin(Entity entity) {
        ActiveNpc npc = activeNpcOf(entity);
        if (npc == null || entity.isDead() || !entity.isValid()) return;
        try {
            entity.setVelocity(new Vector(0, 0, 0));
            Location pin = npc.spawnLocation();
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
        String raw = entity.getPersistentDataContainer().get(ownerKey, PersistentDataType.STRING);
        if (raw == null) return null;
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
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
        // Leftovers of an earlier NPC must never be overwritten.
        restorePending(player, false);

        ItemStack[] contents = player.getInventory().getContents();
        PendingEntry entry = new PendingEntry();
        for (int slot = 0; slot < contents.length; slot++) {
            ItemStack item = contents[slot];
            if (item != null && !item.getType().isAir() && item.getAmount() > 0) entry.items.put(slot, item.clone());
        }
        entry.exp = Math.max(0, player.getTotalExperience());
        entry.health = Math.max(1.0D, player.getHealth());

        NPC npc = null;
        ActiveNpc created = null;
        try {
            Location location = player.getLocation().clone();
            SpawnedNpc spawnedNpc = createAndSpawn(player, location);
            npc = spawnedNpc.npc();
            Entity entity = spawnedNpc.entity();
            Player npcPlayer = spawnedNpc.playerEntity();
            npcDebug(player, "spawned name=" + spawnedNpc.nameUsed());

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

            entity.getPersistentDataContainer().set(ownerKey, PersistentDataType.STRING, owner.toString());
            npcPlayer.getInventory().setContents(contents.clone());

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
            created = new ActiveNpc(owner, player.getName(), npc, entity.getUniqueId(), location, ticket);
            active.put(owner, created);
            try {
                npcDebug(player, "pinTask");
                startPinTask(owner, npcPlayer, location);
                npcDebug(player, "pinTask done");
            } catch (Throwable throwable) {
                plugin.getLogger().log(Level.WARNING,
                        "[NPC-DEBUG] pinTask failed for " + player.getName() + " (continuing)", throwable);
            }

            // Persist first, then wipe the player's own data, so nothing can be lost in between.
            pending.put(owner, entry);
            savePending();
            clearPlayerState(player);

            final UUID entityId = entity.getUniqueId();
            // Global scheduler on purpose: an entity scheduler task is dropped when the NPC's chunk unloads,
            // which would leave the player locked out of the server forever.
            plugin.getServer().getGlobalRegionScheduler().runDelayed(plugin,
                    task -> expire(owner, entityId), config.npcDespawnSeconds() * 20L);
        } catch (Throwable throwable) {
            plugin.getLogger().log(Level.WARNING,
                    "Could not create combat NPC for " + player.getName(), throwable);
            if (created != null) {
                active.remove(owner, created);
                cancelPinTask(created.entityId());
                releaseTicket(created);
            }
            pending.remove(owner);
            savePending();
            if (npc != null) {
                try { npc.destroy(); } catch (Throwable ignored) { }
            }
            if (!player.isDead()) player.setHealth(0.0D);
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
     * NPC is dead, expired or removed.
     */
    private void startPinTask(UUID owner, Player npcPlayer, Location spawnLocation) {
        Location pin = spawnLocation.clone();
        UUID entityId = npcPlayer.getUniqueId();
        ScheduledTask task = npcPlayer.getScheduler().runAtFixedRate(plugin, scheduled -> {
            try {
                ActiveNpc current = active.get(owner);
                if (current == null || !current.entityId().equals(entityId)) {
                    scheduled.cancel();
                    pinTasks.remove(entityId, scheduled);
                    return;
                }
                if (npcPlayer.isDead() || !npcPlayer.isValid() || npcPlayer.getHealth() <= 0.0D) {
                    // Death event never arrived (Citizens): clean up as a kill.
                    scheduled.cancel();
                    pinTasks.remove(entityId, scheduled);
                    handleNpcKilled(npcPlayer, npcPlayer.getKiller());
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
        Object store = null;
        String accessor = null;
        for (String method : new String[] {"data", "getData"}) {
            try {
                store = npc.getClass().getMethod(method).invoke(npc);
                if (store != null) {
                    accessor = "npc." + method + "()";
                    break;
                }
            } catch (Throwable ignored) {
                // accessor absent on this Citizens build; try the next one
            }
        }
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
            plugin.getLogger().info("[NPC-DEBUG] knockback metadata disabled via " + accessor
                    + " + NPC.Metadata.KNOCKBACK=false player=" + player.getName());
            return;
        } catch (Throwable ignored) {
            // enum or typed set() absent; fall through to the string key
        }
        try {
            store.getClass().getMethod("set", String.class, Object.class)
                    .invoke(store, "knockback", Boolean.FALSE);
            plugin.getLogger().info("[NPC-DEBUG] knockback metadata disabled via " + accessor
                    + " + \"knockback\"=false player=" + player.getName());
        } catch (Throwable throwable) {
            plugin.getLogger().log(Level.WARNING,
                    "[NPC-DEBUG] knockback metadata failed via " + accessor
                            + " player=" + player.getName() + " (continuing)", throwable);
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

    private void expire(UUID owner, UUID entityId) {
        ActiveNpc npc = active.get(owner);
        if (npc == null || !npc.entityId().equals(entityId)) return;
        if (!active.remove(owner, npc)) return;
        // The NPC survived: its owner gets the held items back on the next join (see pending.yml),
        // together with the health the NPC had left.
        LiveState live = captureLive(npc);
        PendingEntry entry = pending.get(owner);
        if (live != null && entry != null) {
            entry.health = Math.max(1.0D, live.health());
            savePending();
        }
        cancelPinTask(npc.entityId());
        releaseTicket(npc);
        destroyNpc(npc);
    }

    // ------------------------------------------------------------------ death

    @Override
    public void handleNpcDeath(EntityDeathEvent event) {
        Entity entity = event.getEntity();
        // Look up by active record (entity id), not only the PDC owner tag:
        // Citizens can recreate the entity and lose the tag, which previously
        // made this handler return early and left pending/killed untouched.
        ActiveNpc npc = activeNpcOf(entity);
        if (npc == null) return;
        if (!active.remove(npc.owner(), npc)) return; // already handled

        event.getDrops().clear();
        event.setDroppedExp(0);
        if (event instanceof PlayerDeathEvent playerDeath) {
            // Do NOT suppress the death message: the vanilla one (localized,
            // with the weapon name) is exactly what should show when the NPC
            // is killed. The owner's login settlement death stays suppressed
            // via settlementDeaths, so it only shows once, right now.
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
     * The NPC was killed: owner is marked dead for next login, pending items/exp
     * drop per config (anything not dropped stays reserved), pending.yml saved.
     * Caller must already have removed the active record.
     */
    private void processKilled(ActiveNpc npc, Location location, Entity killer, EntityDeathEvent event,
                               Entity entity, boolean notifyNow) {
        UUID owner = npc.owner();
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
        // The owner's login settlement death is suppressed via settlementDeaths,
        // and callers remove the active record first, so it shows exactly once.
        if (notifyNow && !(event instanceof PlayerDeathEvent)) {
            broadcastVanillaDeathMessage(npc, killer, event, entity);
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
        savePending();

        cancelPinTask(npc.entityId());
        releaseTicket(npc);
        try {
            npc.npc().destroy();
        } catch (Throwable throwable) {
            plugin.getLogger().warning("Could not remove combat NPC: " + throwable.getMessage());
        }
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

    // ------------------------------------------------------------------ join

    @Override
    public void handleJoin(Player player) {
        UUID id = player.getUniqueId();

        // The owner is back while the NPC still stands: they simply take its place.
        ActiveNpc npc = active.remove(id);
        LiveState live = null;
        if (npc != null && isNpcDead(npc)) {
            // NPC was killed but its death was never processed: do not restore
            // the owner at the NPC position; treat as killed (dies on login).
            processKilled(npc, npc.spawnLocation(), null, null, null, false);
        } else if (npc != null) {
            live = captureLive(npc);
            cancelPinTask(npc.entityId());
            releaseTicket(npc);
            destroyNpc(npc);
        }

        if (killed.remove(id)) {
            savePending();
            PendingEntry entry = pending.get(id);
            // Anything the NPC did not drop (drop-inventory / drop-experience disabled) is kept on death.
            boolean keep = entry != null && !entry.isEmpty();
            restorePending(player, false);
            if (keep) keepOnDeath.add(id);
            // Kill was already broadcast when the NPC died: no second death message on login.
            settlementDeaths.add(id);
            settlementKills.add(id);
            player.sendMessage(Text.color(config.message("npc-killed")));
            // Die immediately on join (death screen, then respawn point) instead of
            // flashing alive at the NPC position for a couple of ticks first.
            if (!player.isDead()) player.setHealth(0.0D);
            if (!player.isDead()) {
                // Join-time death did not take (e.g. spawn protection): retry next tick.
                player.getScheduler().runDelayed(plugin, task -> {
                    if (player.isOnline() && !player.isDead()) player.setHealth(0.0D);
                }, null, 1L);
            }
            return;
        }

        restorePending(player, true);
        if (live != null) applyLive(player, live);
    }

    @Override
    public boolean consumeKeepOnDeath(UUID playerId) {
        return keepOnDeath.remove(playerId);
    }

    @Override
    public boolean consumeSettlementDeath(UUID playerId) {
        return settlementDeaths.remove(playerId);
    }

    @Override
    public boolean consumeSettlementKill(UUID playerId) {
        return settlementKills.remove(playerId);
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
            Object spawned = npc.npc().getClass().getMethod("isSpawned").invoke(npc.npc());
            return Boolean.FALSE.equals(spawned);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Health, absorption and position of a still living NPC. Best effort: null if it cannot be read. */
    private LiveState captureLive(ActiveNpc npc) {
        try {
            Entity entity = npc.npc().getEntity();
            if (entity instanceof Player npcPlayer && !npcPlayer.isDead()) {
                return new LiveState(npcPlayer.getHealth(), npcPlayer.getAbsorptionAmount(), npcPlayer.getLocation().clone());
            }
        } catch (Throwable ignored) {
            // e.g. the NPC's chunk is unloaded or Folia refuses the cross-thread read
        }
        return null;
    }

    private void applyLive(Player player, LiveState live) {
        double maxHealth = player.getMaxHealth();
        player.setHealth(Math.max(1.0D, Math.min(maxHealth, live.health())));
        player.setAbsorptionAmount(live.absorption());
        if (live.location() != null && live.location().getWorld() != null) {
            player.teleportAsync(live.location());
        }
    }

    /** Returns held items, experience and health to the player. Must run on the player's thread. */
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

    // ------------------------------------------------------------------ NPC / chunk helpers

    private void destroyNpc(ActiveNpc npc) {
        cancelPinTask(npc.entityId());
        Runnable destroy = () -> {
            try {
                npc.npc().destroy();
            } catch (Throwable throwable) {
                plugin.getLogger().warning("Could not remove combat NPC: " + throwable.getMessage());
            }
        };
        Location location = npc.spawnLocation();
        if (location.getWorld() == null) {
            destroy.run();
            return;
        }
        plugin.getServer().getRegionScheduler().execute(plugin, location, destroy);
    }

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

    /** Releases the ticket of the chunk the NPC was spawned in (not wherever it wandered off to). */
    private void releaseTicket(ActiveNpc npc) {
        if (!npc.ticketHeld()) return;
        World world = npc.spawnLocation().getWorld();
        if (world == null) return;
        int chunkX = npc.spawnLocation().getBlockX() >> 4;
        int chunkZ = npc.spawnLocation().getBlockZ() >> 4;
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
        if (root == null) return;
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
        for (String raw : yaml.getStringList("killed")) {
            try {
                killed.add(UUID.fromString(raw));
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
        for (ActiveNpc npc : new ArrayList<>(active.values())) {
            cancelPinTask(npc.entityId());
            releaseTicket(npc);
            try {
                npc.npc().destroy();
            } catch (Throwable ignored) {
                // best effort while shutting down
            }
        }
        active.clear();
        for (ScheduledTask task : new ArrayList<>(pinTasks.values())) {
            try { task.cancel(); } catch (Throwable ignored) { }
        }
        pinTasks.clear();
        ticketRefs.clear();
        savePending();
    }

    private record ActiveNpc(UUID owner, String ownerName, NPC npc, UUID entityId, Location spawnLocation, boolean ticketHeld) { }

    private record SpawnedNpc(NPC npc, Entity entity, Player playerEntity, String nameUsed) { }

    private record LiveState(double health, double absorption, Location location) { }

    private static final class PendingEntry {
        final Map<Integer, ItemStack> items = new LinkedHashMap<>();
        int exp;
        /** Health to give back; negative = leave the player's own value. */
        double health = -1.0D;

        boolean isEmpty() { return items.isEmpty() && exp <= 0; }
    }
}
