package me.tsukieru.raidpvp.listener;

import me.tsukieru.raidpvp.RaidPvPPlugin;
import me.tsukieru.raidpvp.combat.CombatManager;
import me.tsukieru.raidpvp.combat.IndirectAttribution;
import me.tsukieru.raidpvp.combat.IndirectAttribution.Attacker;
import me.tsukieru.raidpvp.config.PluginConfig;
import me.tsukieru.raidpvp.npc.CombatNpcService;
import me.tsukieru.raidpvp.util.Text;
import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.entity.AreaEffectCloud;
import org.bukkit.entity.Egg;
import org.bukkit.entity.EnderPearl;
import org.bukkit.entity.FishHook;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Snowball;
import org.bukkit.entity.ThrownPotion;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.AreaEffectCloudApplyEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityPotionEffectEvent;
import org.bukkit.event.entity.EntityResurrectEvent;
import org.bukkit.event.entity.PotionSplashEvent;
import org.bukkit.event.entity.ProjectileLaunchEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerGameModeChangeEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerItemConsumeEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.player.PlayerToggleFlightEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.inventory.ItemStack;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.potion.PotionType;

import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public final class CombatListener implements Listener {
    /** Teleports that are blocked while in combat; portals, bed exits, dismounts... are left alone. */
    private static final Set<PlayerTeleportEvent.TeleportCause> BLOCKED_TELEPORT_CAUSES = EnumSet.of(
            PlayerTeleportEvent.TeleportCause.ENDER_PEARL,
            PlayerTeleportEvent.TeleportCause.CHORUS_FRUIT,
            PlayerTeleportEvent.TeleportCause.COMMAND,
            PlayerTeleportEvent.TeleportCause.PLUGIN,
            PlayerTeleportEvent.TeleportCause.SPECTATE
    );

    private static final Set<PotionEffectType> HARMFUL_EFFECTS = Set.of(
            PotionEffectType.SLOWNESS,
            PotionEffectType.MINING_FATIGUE,
            PotionEffectType.NAUSEA,
            PotionEffectType.INSTANT_DAMAGE,
            PotionEffectType.POISON,
            PotionEffectType.WITHER,
            PotionEffectType.WEAKNESS,
            PotionEffectType.BLINDNESS,
            PotionEffectType.HUNGER,
            PotionEffectType.LEVITATION,
            PotionEffectType.DARKNESS,
            PotionEffectType.UNLUCK
    );

    private enum Verdict { IGNORE, DENY, ALLOW }

    private final CombatManager combat;
    private final PluginConfig config;
    private final CombatNpcService npcService;
    private final IndirectAttribution attribution;
    /** Throttles the teleport-blocked message so repeated teleport attempts
     *  (e.g. another plugin retrying) cannot spam the player. */
    private final java.util.Map<java.util.UUID, Long> lastTeleportMessageAt =
            new java.util.concurrent.ConcurrentHashMap<>();

    public CombatListener(RaidPvPPlugin plugin, CombatManager combat, PluginConfig config,
                          IndirectAttribution attribution) {
        this.combat = combat;
        this.config = config;
        this.npcService = plugin.getCombatNpcService();
        this.attribution = attribution;
    }

    // ------------------------------------------------------------------ damage

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onDamage(EntityDamageEvent event) {
        if (!(event.getEntity() instanceof Player victim)) return;
        // A tombstoned orphan (destroy unconfirmed, already settled and stripped) takes no damage
        // at all, so it can never be killed for drops or a second settlement.
        if (npcService.isTombstonedNpc(victim)) {
            event.setCancelled(true);
            return;
        }
        if (!config.isPvPWorld(victim.getWorld())) return;
        if (combat.isRespawnProtected(victim.getUniqueId())) {
            event.setCancelled(true);
            return;
        }
        if (config.newbieProtectFromEverything()
                && combat.isNewbie(victim.getUniqueId())
                && !victim.hasPermission("raidpvp.bypass.newbie")) {
            event.setCancelled(true);
            return;
        }
        // Tracked lava (and the burning it causes) is PvP by its placer: same
        // PvP-off / newbie rules and combat tagging as a direct hit, including
        // against a combat-logout NPC. Natural/untracked lava stays environmental.
        EntityDamageEvent.DamageCause cause = event.getCause();
        if (cause == EntityDamageEvent.DamageCause.LAVA
                || cause == EntityDamageEvent.DamageCause.FIRE
                || cause == EntityDamageEvent.DamageCause.FIRE_TICK) {
            Attacker attacker = attribution.lavaAttacker(victim);
            if (attacker == null || attacker.id().equals(victim.getUniqueId())) return;
            if (attacker.online() != null && npcService.isCombatNpc(attacker.online())) return;
            // Remember the burn even when the damage is denied below, so the
            // following fire ticks are judged by the same attribution.
            attribution.noteBurning(victim, attacker);
            if (npcService.isCombatNpc(victim)) {
                // The owner's own lava is environmental for their NPC, exactly as
                // it would be for the owner standing in it: no immunity shield.
                java.util.Map.Entry<java.util.UUID, String> owner = npcService.npcOwner(victim);
                if (owner != null && owner.getKey().equals(attacker.id())) return;
                Verdict verdict = evaluateAgainstNpc(attacker, victim, true);
                if (verdict == Verdict.DENY) {
                    event.setCancelled(true);
                } else if (verdict == Verdict.ALLOW) {
                    tagAttackerAgainstNpc(attacker, victim);
                    npcService.noteNpcAttacked(victim, attacker.id(), attacker.name());
                }
                return;
            }
            Verdict verdict = evaluate(attacker, victim, true);
            if (verdict == Verdict.DENY) {
                event.setCancelled(true);
            } else if (verdict == Verdict.ALLOW) {
                tagBoth(attacker, victim);
            }
        }
    }

    /**
     * Single place that decides whether {@code attacker} may hurt {@code victim}:
     * disabled worlds and bypass permissions are ignored, /pvp off and newbie protection deny.
     * The attacker may be an offline indirect attacker (wolf owner, dispenser/lava
     * placer): their PvP toggle and bypass permission cannot be read offline, so
     * they count as PvP-enabled and non-bypass; newbie state is tracked by UUID
     * and still applies.
     */
    private Verdict evaluate(Attacker attacker, Player victim, boolean notify) {
        if (attacker == null || victim == null || attacker.id().equals(victim.getUniqueId())) return Verdict.IGNORE;
        if (!config.isPvPWorld(victim.getWorld())) return Verdict.IGNORE;
        Player online = attacker.online();
        if (online != null && !onlineInPvPWorld(online)) return Verdict.IGNORE;
        if ((online != null && onlineHasBypass(online))
                || victim.hasPermission("raidpvp.bypass.combat")) return Verdict.IGNORE;

        if ((online != null && !onlinePvpEnabled(online)) || !combat.getPvpEnabled(victim)) return Verdict.DENY;

        boolean attackerNewbie = config.newbieProtectFromPvp() && combat.isNewbie(attacker.id());
        boolean victimNewbie = config.newbieProtectFromPvp() && combat.isNewbie(victim.getUniqueId());
        if (attackerNewbie || victimNewbie) {
            if (notify && online != null) {
                if (attackerNewbie) combat.send(online, config.newbieProtectedMessage());
                if (victimNewbie) {
                    combat.send(online, Text.replace(
                            config.message("on-attack-newbie", "&e%player% &f目前有新手保護。"),
                            "%player%", victim.getName()));
                }
            }
            return Verdict.DENY;
        }
        return Verdict.ALLOW;
    }

    /**
     * Whether {@code attacker} may hurt a combat-logout NPC. The NPC stands in for its offline
     * owner, so the same rules as PvP apply on the attacker's side: PvP-off and newbie attackers
     * are denied (damage cancelled, not just untagged — otherwise they could kill the NPC with
     * zero risk). The owner's side needs no check: they were combat-tagged at logout, which is
     * only possible with PvP on and without newbie protection, and neither can change offline.
     * DENY = cancel the damage, IGNORE = let it through untagged (disabled world / bypass),
     * ALLOW = damage plus combat tag against the owner.
     */
    private Verdict evaluateAgainstNpc(Attacker attacker, Player npcVictim, boolean notify) {
        if (npcService.isTombstonedNpc(npcVictim)) return Verdict.DENY;
        java.util.Map.Entry<java.util.UUID, String> owner = npcService.npcOwner(npcVictim);
        if (owner != null && owner.getKey().equals(attacker.id())) return Verdict.DENY;
        if (!config.isPvPWorld(npcVictim.getWorld())) return Verdict.IGNORE;
        Player online = attacker.online();
        if (online != null && !onlineInPvPWorld(online)) return Verdict.IGNORE;
        if (online != null && onlineHasBypass(online)) return Verdict.IGNORE;
        if (online != null && !onlinePvpEnabled(online)) {
            if (notify) {
                combat.send(online, config.message("pvp-off-attack",
                        "&8[&7⚔&8] &e你的 PvP 已關閉，無法攻擊戰鬥登出 NPC。"));
            }
            return Verdict.DENY;
        }
        if (config.newbieProtectFromPvp() && combat.isNewbie(attacker.id())) {
            if (notify && online != null) combat.send(online, config.newbieProtectedMessage());
            return Verdict.DENY;
        }
        return Verdict.ALLOW;
    }

    // An indirect attacker may be online in a different Folia region than the
    // victim; reading their world/permission/PDC from here must never break the
    // damage event. On any failure they count as PvP-world, non-bypass, PvP-on.
    private boolean onlineInPvPWorld(Player online) {
        try {
            return config.isPvPWorld(online.getWorld());
        } catch (Throwable ignored) {
            return true;
        }
    }

    private boolean onlineHasBypass(Player online) {
        try {
            return online.hasPermission("raidpvp.bypass.combat");
        } catch (Throwable ignored) {
            return false;
        }
    }

    private boolean onlinePvpEnabled(Player online) {
        try {
            return combat.getPvpEnabled(online);
        } catch (Throwable ignored) {
            return true;
        }
    }

    /** Tags victim against the (possibly offline) attacker, and the attacker too when online. */
    private void tagBoth(Attacker attacker, Player victim) {
        if (attacker.online() != null && !npcService.isCombatNpc(attacker.online())) {
            combat.tag(attacker.online(), victim);
        }
        combat.tagAgainst(victim, attacker.id(), attacker.name());
    }

    /** Tags an online attacker against a combat-logout NPC's offline owner. */
    private void tagAttackerAgainstNpc(Attacker attacker, Player npcVictim) {
        if (attacker.online() == null || npcService.isCombatNpc(attacker.online())) return;
        java.util.Map.Entry<java.util.UUID, String> owner = npcService.npcOwner(npcVictim);
        if (owner != null) combat.tagAgainst(attacker.online(), owner.getKey(), owner.getValue());
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPvPDamage(EntityDamageByEntityEvent event) {
        if (!(event.getEntity() instanceof Player victim)) return;
        if (npcService.isTombstonedNpc(event.getDamager())) {
            event.setCancelled(true);
            return;
        }
        if (npcService.isCombatNpc(event.getDamager())) return;

        // Direct hits, projectile shooters, tamed animals (wolf -> owner),
        // dispenser projectiles (-> placer) and TNT sources all resolve to the
        // player behind the damage, online or not.
        Attacker attacker = attribution.resolveDamager(event.getDamager());
        if (attacker == null) {
            // End crystals, TNT cannons and other indirect sources.
            attacker = attribution.resolveDamager(event.getDamageSource().getCausingEntity());
        }
        if (attacker == null) {
            attacker = attribution.resolveDamager(event.getDamageSource().getDirectEntity());
        }
        if (attacker != null && attacker.online() != null
                && npcService.isTombstonedNpc(attacker.online())) {
            event.setCancelled(true);
            return;
        }
        if (attacker == null || (attacker.online() != null && npcService.isCombatNpc(attacker.online()))) {
            // No player attacker: environmental/indirect damage to a tombstone is still blocked
            // (onDamage covers the generic case; this keeps the by-entity path explicit).
            if (npcService.isTombstonedNpc(victim)) event.setCancelled(true);
            return;
        }

        // Hitting a combat-logout NPC is PvP against its (offline) owner: the attacker enters combat,
        // and PvP-off / newbie attackers cannot hurt it at all.
        if (npcService.isCombatNpc(victim)) {
            Verdict verdict = evaluateAgainstNpc(attacker, victim, true);
            if (verdict == Verdict.DENY) {
                event.setCancelled(true);
                return;
            }
            if (verdict == Verdict.ALLOW && !isHarmlessProjectile(event.getDamager())) {
                tagAttackerAgainstNpc(attacker, victim);
                // Remember the attack: if the owner reconnects while the NPC
                // stands, they re-enter combat (relog guard) instead of washing it.
                if (event.getDamage() > 0.0D) {
                    npcService.noteNpcAttacked(victim, attacker.id(), attacker.name());
                }
            }
            return;
        }

        Verdict verdict = evaluate(attacker, victim, true);
        if (verdict == Verdict.DENY) {
            event.setCancelled(true);
            return;
        }
        if (verdict == Verdict.ALLOW && !isHarmlessProjectile(event.getDamager())) {
            tagBoth(attacker, victim);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPotionSplash(PotionSplashEvent event) {
        ThrownPotion potion = event.getPotion();
        // Player-thrown and dispenser-thrown (-> placer) potions alike.
        Attacker thrower = attribution.resolveSource(potion.getShooter(), potion);
        if (thrower == null) {
            for (LivingEntity affected : new ArrayList<>(event.getAffectedEntities())) {
                if (npcService.isTombstonedNpc(affected)) event.setIntensity(affected, 0.0D);
            }
            return;
        }
        if (thrower.online() != null && npcService.isCombatNpc(thrower.online())) {
            for (LivingEntity affected : new ArrayList<>(event.getAffectedEntities())) {
                event.setIntensity(affected, 0.0D);
            }
            return;
        }
        if (!isHarmful(potion.getEffects())) {
            // Even a "harmless" splash must not touch a tombstoned orphan.
            for (LivingEntity affected : new ArrayList<>(event.getAffectedEntities())) {
                if (npcService.isTombstonedNpc(affected)) event.setIntensity(affected, 0.0D);
            }
            return;
        }

        for (LivingEntity affected : new ArrayList<>(event.getAffectedEntities())) {
            if (!(affected instanceof Player victim)) continue;
            if (npcService.isCombatNpc(victim)) {
                // Splashing a combat-logout NPC is PvP against its owner: PvP-off / newbie
                // throwers get zero intensity instead of a risk-free kill.
                Verdict npcVerdict = evaluateAgainstNpc(thrower, victim, true);
                if (npcVerdict == Verdict.DENY) {
                    event.setIntensity(victim, 0.0D);
                } else if (npcVerdict == Verdict.ALLOW) {
                    tagAttackerAgainstNpc(thrower, victim);
                    npcService.noteNpcAttacked(victim, thrower.id(), thrower.name());
                }
                continue;
            }
            Verdict verdict = evaluate(thrower, victim, true);
            if (verdict == Verdict.DENY) {
                event.setIntensity(victim, 0.0D);
            } else if (verdict == Verdict.ALLOW) {
                tagBoth(thrower, victim);
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onCloudApply(AreaEffectCloudApplyEvent event) {
        AreaEffectCloud cloud = event.getEntity();
        Attacker thrower = attribution.resolveSource(cloud.getSource(), cloud);
        if (thrower == null) {
            event.getAffectedEntities().removeIf(affected -> npcService.isTombstonedNpc(affected));
            return;
        }
        if (thrower.online() != null && npcService.isCombatNpc(thrower.online())) {
            event.getAffectedEntities().clear();
            return;
        }

        List<PotionEffect> effects = new ArrayList<>(cloud.getCustomEffects());
        PotionType base = cloud.getBasePotionType();
        if (base != null) effects.addAll(base.getPotionEffects());
        if (!isHarmful(effects)) {
            event.getAffectedEntities().removeIf(affected -> npcService.isTombstonedNpc(affected));
            return;
        }

        for (LivingEntity affected : new ArrayList<>(event.getAffectedEntities())) {
            if (!(affected instanceof Player victim)) continue;
            if (npcService.isCombatNpc(victim)) {
                Verdict npcVerdict = evaluateAgainstNpc(thrower, victim, false);
                if (npcVerdict == Verdict.DENY) {
                    event.getAffectedEntities().remove(victim);
                } else if (npcVerdict == Verdict.ALLOW) {
                    tagAttackerAgainstNpc(thrower, victim);
                    npcService.noteNpcAttacked(victim, thrower.id(), thrower.name());
                }
                continue;
            }
            Verdict verdict = evaluate(thrower, victim, false); // clouds tick repeatedly: no chat spam
            if (verdict == Verdict.DENY) {
                event.getAffectedEntities().remove(victim);
            } else if (verdict == Verdict.ALLOW) {
                tagBoth(thrower, victim);
            }
        }
    }

    // ------------------------------------------------------------------ commands / teleport / gamemode

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onCommand(PlayerCommandPreprocessEvent event) {
        Player player = event.getPlayer();

        // Newbie protection: only whitelisted commands (msg / r / newbie by default).
        if (combat.isNewbie(player.getUniqueId()) && !player.hasPermission("raidpvp.bypass.newbie")) {
            java.util.List<String> allowed = config.newbieAllowedCommands();
            if (!allowed.isEmpty()) {
                String raw = event.getMessage().trim();
                if (raw.startsWith("/")) raw = raw.substring(1).trim();
                String head = raw.split(" ", 2)[0].toLowerCase(Locale.ROOT);
                int colon = head.indexOf(':');
                if (colon >= 0) head = head.substring(colon + 1);
                if (!allowed.contains(head)) {
                    event.setCancelled(true);
                    combat.send(player, config.message("newbie-command-blocked",
                            "&8[&2🛡&8] &c新手保護期間只能使用 /msg 與 /r。"));
                    return;
                }
            }
        }

        if (!combat.isInCombat(player) || player.hasPermission("raidpvp.bypass.command") || !config.blockCommandsInCombat()) return;

        String line = event.getMessage().trim();
        if (line.startsWith("/")) line = line.substring(1);
        line = line.trim();

        // "/minecraft:tp" and "/essentials:spawn" are the same commands as "/tp" and "/spawn".
        int space = line.indexOf(' ');
        String head = space < 0 ? line : line.substring(0, space);
        String tail = space < 0 ? "" : line.substring(space);
        int colon = head.indexOf(':');
        if (colon >= 0) head = head.substring(colon + 1);
        String lower = (head + tail).toLowerCase(Locale.ROOT);

        boolean listed = config.commandList().stream()
                .anyMatch(command -> lower.equals(command) || lower.startsWith(command + " "));
        boolean blocked = config.commandWhitelistMode() ? !listed : listed;
        if (blocked) {
            event.setCancelled(true);
            combat.send(player, config.message("command-blocked", "&c戰鬥中不能使用這個指令。"));
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        Player player = event.getPlayer();
        // Our own safe-zone eject teleport must go through; blocking it left
        // the player inside and spammed "戰鬥中禁止傳送" on every retry.
        if (WorldGuardBorderListener.isEjecting(player.getUniqueId())) return;
        if (!combat.isInCombat(player) || player.hasPermission("raidpvp.bypass.teleport")) return;
        if (!config.blockTeleport()) return;
        // Pearl / chorus teleports follow their own switches: allowing the item
        // must also allow the teleport it causes, or it would be useless.
        if (event.getCause() == PlayerTeleportEvent.TeleportCause.ENDER_PEARL && !config.blockEnderPearl()) return;
        if (event.getCause() == PlayerTeleportEvent.TeleportCause.CHORUS_FRUIT && !config.blockChorusFruit()) return;
        if (!BLOCKED_TELEPORT_CAUSES.contains(event.getCause())) return;
        // Short same-world PLUGIN teleports are corrections, not escapes:
        // anti-cheat setbacks, fake-wall rubber-banding, NPC pinning and
        // our own eject all look like this. Blocking them looped the
        // "戰鬥中禁止傳送" message. Real escapes (spawn/home) go far
        // or change world and are still blocked below.
        if (event.getCause() == PlayerTeleportEvent.TeleportCause.PLUGIN
                && event.getFrom().getWorld() != null
                && event.getFrom().getWorld().equals(event.getTo().getWorld())
                && event.getFrom().distanceSquared(event.getTo()) <= 256) return;
        event.setCancelled(true);
        long now = System.currentTimeMillis();
        Long last = lastTeleportMessageAt.get(player.getUniqueId());
        if (last == null || now - last >= 1_000L) {
            lastTeleportMessageAt.put(player.getUniqueId(), now);
            combat.send(player, config.message("teleport-blocked", "&c戰鬥中禁止傳送。"));
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onGameModeChange(PlayerGameModeChangeEvent event) {
        Player player = event.getPlayer();
        if (!combat.isInCombat(player) || player.hasPermission("raidpvp.bypass.combat")) return;
        if (config.blockSpectate() && event.getNewGameMode() == GameMode.SPECTATOR) {
            event.setCancelled(true);
            combat.send(player, config.message("spectate-blocked", "&c戰鬥中禁止進入觀察者模式。"));
            return;
        }
        if (config.disableGamemode()
                && (event.getNewGameMode() == GameMode.CREATIVE || event.getNewGameMode() == GameMode.SPECTATOR)) {
            event.setCancelled(true);
            combat.send(player, config.message("gamemode-blocked", "&c戰鬥中禁止切換到此遊戲模式。"));
        }
    }

    // ------------------------------------------------------------------ items / interaction

    /**
     * Not {@code ignoreCancelled}: a right click into the air is "cancelled" for the block part from the very
     * start, so an ignoreCancelled handler would never see ender pearls, rockets or tridents used in mid air.
     */
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onInteract(PlayerInteractEvent event) {
        Action action = event.getAction();
        if (action == Action.PHYSICAL) return;
        Player player = event.getPlayer();
        if (!combat.isInCombat(player) || player.hasPermission("raidpvp.bypass.item")) return;

        boolean rightClick = action == Action.RIGHT_CLICK_AIR || action == Action.RIGHT_CLICK_BLOCK;
        ItemStack item = event.getItem();
        Material material = item == null ? null : item.getType();
        Block clickedBlock = event.getClickedBlock();

        if (rightClick && material != null) {
            if (material == Material.ENDER_PEARL && config.blockEnderPearl()) {
                event.setCancelled(true);
                combat.send(player, config.message("pearl-blocked", "&c戰鬥中禁止使用終界珍珠。"));
                return;
            }
            if (material == Material.FIREWORK_ROCKET && config.blockFirework()) {
                event.setCancelled(true);
                combat.send(player, config.message("firework-blocked", "&8[&4✖&8] &c戰鬥中禁止使用煙火。"));
                return;
            }
            if (material == Material.CHORUS_FRUIT && config.blockChorusFruit()) {
                event.setCancelled(true);
                combat.send(player, config.message("chorus-blocked", "&c戰鬥中禁止使用歌萊果。"));
                return;
            }
            if (config.blockedItems().contains(material)) {
                event.setCancelled(true);
                combat.send(player, config.message("item-blocked", "&c戰鬥中不能使用這個物品。"));
                return;
            }
        }

        // blocked-items also covers using the block itself (ender chest, respawn anchor...).
        if (action == Action.RIGHT_CLICK_BLOCK && clickedBlock != null && config.blockedItems().contains(clickedBlock.getType())) {
            event.setCancelled(true);
            combat.send(player, config.message("item-blocked", "&c戰鬥中不能使用這個物品。"));
            return;
        }

        if (config.blockInteract() && clickedBlock != null) {
            Material clicked = clickedBlock.getType();
            boolean onlyListed = !config.blockedInteractMaterials().isEmpty();
            if (!onlyListed || config.blockedInteractMaterials().contains(clicked)) {
                event.setCancelled(true);
                combat.send(player, config.message("interact-blocked", "&c戰鬥中不能互動。"));
                return;
            }
        }

        // Cooldowns only for real item use (right click) that nobody else has already denied.
        if (rightClick && event.useItemInHand() != Event.Result.DENY) {
            applyItemCooldown(player, material, event);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onProjectileLaunch(ProjectileLaunchEvent event) {
        if (!(event.getEntity() instanceof EnderPearl pearl) || !(pearl.getShooter() instanceof Player player)) return;
        if (!combat.isInCombat(player) || !config.blockEnderPearl() || player.hasPermission("raidpvp.bypass.item")) return;
        event.setCancelled(true);
        combat.send(player, config.message("pearl-blocked", "&c戰鬥中禁止使用終界珍珠。"));
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onConsume(PlayerItemConsumeEvent event) {
        Player player = event.getPlayer();
        if (!combat.isInCombat(player) || player.hasPermission("raidpvp.bypass.item")) return;
        Material material = event.getItem().getType();

        if (material == Material.CHORUS_FRUIT && config.blockChorusFruit()) {
            event.setCancelled(true);
            combat.send(player, config.message("chorus-blocked", "&c戰鬥中禁止使用歌萊果。"));
            return;
        }
        if (config.blockedItems().contains(material)) {
            event.setCancelled(true);
            combat.send(player, config.message("item-blocked", "&c戰鬥中不能使用這個物品。"));
            return;
        }
        applyItemCooldown(player, material, event);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onInventoryOpen(InventoryOpenEvent event) {
        if (!(event.getPlayer() instanceof Player player)) return;
        if (!combat.isInCombat(player) || player.hasPermission("raidpvp.bypass.item") || !config.blockContainerOpen()) return;
        InventoryType type = event.getInventory().getType();
        if (type == InventoryType.CRAFTING || type == InventoryType.PLAYER) return;
        event.setCancelled(true);
        combat.send(player, config.message("container-blocked", "&c戰鬥中不能開啟容器。"));
    }

    /**
     * Totems never save a combat-logout NPC (its inventory is settled from actual remaining
     * contents, and a resurrect would refund the totem), a tombstoned orphan, or an owner in
     * the middle of a login-settlement death. Not ignoreCancelled: this must win over any
     * other plugin un-cancelling resurrection.
     */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onResurrect(EntityResurrectEvent event) {
        if (!(event.getEntity() instanceof Player player)) return;
        if (npcService.isCombatNpc(player) || npcService.isSettlementPending(player.getUniqueId())) {
            event.setCancelled(true);
            return;
        }
        if (combat.isInCombat(player) && config.preventTotem() && !player.hasPermission("raidpvp.bypass.item")) {
            event.setCancelled(true);
            combat.send(player, config.message("totem-blocked", "&c戰鬥中禁止使用不死圖騰。"));
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent event) {
        Player player = event.getPlayer();
        if (combat.isInCombat(player) && config.blockPlace() && !player.hasPermission("raidpvp.bypass.build")) {
            event.setCancelled(true);
            combat.send(player, config.message("build-blocked", "&c戰鬥中不能放置或破壞方塊。"));
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent event) {
        Player player = event.getPlayer();
        if (combat.isInCombat(player) && config.blockBreak() && !player.hasPermission("raidpvp.bypass.build")) {
            event.setCancelled(true);
            combat.send(player, config.message("build-blocked", "&c戰鬥中不能放置或破壞方塊。"));
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onFlight(PlayerToggleFlightEvent event) {
        Player player = event.getPlayer();
        if (combat.isInCombat(player) && config.disableFly() && event.isFlying() && !player.hasPermission("raidpvp.bypass.combat")) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPotion(EntityPotionEffectEvent event) {
        if (!(event.getEntity() instanceof Player player)) return;
        if (!combat.isInCombat(player) || !config.disableInvisibility() || player.hasPermission("raidpvp.bypass.combat")) return;
        if (event.getNewEffect() != null && event.getNewEffect().getType().equals(PotionEffectType.INVISIBILITY)) {
            event.setCancelled(true);
        }
    }

    // ------------------------------------------------------------------ helpers

    private void applyItemCooldown(Player player, Material material, org.bukkit.event.Cancellable event) {
        if (material == null) return;
        Long cooldownNanos = config.itemCooldownNanos().get(material);
        if (cooldownNanos == null || cooldownNanos <= 0L) return;

        if (player.hasCooldown(material)) {
            event.setCancelled(true);
            combat.send(player, Text.replace(
                    config.message("item-cooldown", "&c這個物品冷卻中：&f%time% 秒。"),
                    "%time%", String.valueOf(Math.max(1, (player.getCooldown(material) + 19) / 20))));
            return;
        }
        int ticks = (int) Math.min(Integer.MAX_VALUE, Math.max(1L, (long) Math.ceil(cooldownNanos / 50_000_000.0D)));
        player.setCooldown(material, ticks);
    }

    private boolean isHarmful(Collection<PotionEffect> effects) {
        for (PotionEffect effect : effects) {
            if (HARMFUL_EFFECTS.contains(effect.getType())) return true;
        }
        return false;
    }

    private boolean isHarmlessProjectile(org.bukkit.entity.Entity entity) {
        return entity instanceof Snowball || entity instanceof Egg || entity instanceof FishHook;
    }
}
