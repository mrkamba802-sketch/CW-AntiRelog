package ru.clacyworld.cwantirelog;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.boss.BarColor;
import org.bukkit.boss.BarStyle;
import org.bukkit.boss.BossBar;
import org.bukkit.entity.ExperienceOrb;
import org.bukkit.entity.AreaEffectCloud;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.entity.ThrownPotion;
import org.bukkit.entity.TNTPrimed;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.AreaEffectCloudApplyEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.PotionSplashEvent;
import org.bukkit.event.entity.ProjectileLaunchEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.entity.ProjectileHitEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerItemConsumeEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.player.PlayerToggleFlightEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scoreboard.Team;
import org.bukkit.scheduler.BukkitTask;

public final class CWAntiRelog extends JavaPlugin implements Listener {

    private static final LegacyComponentSerializer AMPERSAND =
            LegacyComponentSerializer.legacyAmpersand();
    private static final LegacyComponentSerializer SECTION =
            LegacyComponentSerializer.legacySection();

    private final Map<UUID, CombatState> combat = new HashMap<>();
    private final Map<UUID, Map<String, Long>> cooldownNoticeExpiry = new HashMap<>();
    private final Map<ProjectileTarget, Long> blockedProjectileTargets = new HashMap<>();
    private BukkitTask combatTask;
    private int combatDurationSeconds;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        migrateConfiguration();
        combatDurationSeconds = Math.max(1, getConfig().getInt("combat.duration-seconds", 30));

        getServer().getPluginManager().registerEvents(this, this);
        combatTask = getServer().getScheduler().runTaskTimer(this, this::tickCombat, 20L, 20L);

        getLogger().info("CW-AntiRelog enabled.");
    }

    private void migrateConfiguration() {
        String defaultStart = "&bPvP &8» &fВы вошли в &bPvP &fрежим. Не выходите с сервера.";
        String defaultEnd = "&bPvP &8» &fРежим &bPvP &fокончен. Можно выходить.";
        String defaultCooldown = "&bPvP &8» &fПредмет {предмет} будет доступен через &b{время}.";

        if (!getConfig().isSet("messages.combat-started")) {
            getConfig().set("messages.combat-started", defaultStart);
        }

        String previousEnd = getConfig().getString("messages.combat-ended", "");
        if (previousEnd.isBlank() || previousEnd.equals("&aРежим PvP завершён.")) {
            getConfig().set("messages.combat-ended", defaultEnd);
        }

        if (!getConfig().isSet("messages.item-cooldown")
                || getConfig().getString("messages.item-cooldown", "").isBlank()) {
            getConfig().set("messages.item-cooldown", defaultCooldown);
        }

        // Old builds used a generic cooldown message. It is no longer used.
        getConfig().set("messages.cooldown", null);
        saveConfig();
    }

    @Override
    public void onDisable() {
        if (combatTask != null) {
            combatTask.cancel();
        }

        for (Map.Entry<UUID, CombatState> entry : combat.entrySet()) {
            Player player = Bukkit.getPlayer(entry.getKey());
            entry.getValue().bossBar.removeAll();
            if (player != null && player.isOnline() && entry.getValue().hadAllowFlight
                    && isSurvivalLike(player) && !player.isDead()) {
                player.setAllowFlight(true);
            }
        }
        combat.clear();
        cooldownNoticeExpiry.clear();
        blockedProjectileTargets.clear();
    }

    private void enterCombat(Player first, Player second) {
        tagPlayer(first);
        tagPlayer(second);
    }

    private void tagPlayer(Player player) {
        long now = System.currentTimeMillis();
        long expiresAt = now + combatDurationSeconds * 1_000L;
        CombatState state = combat.get(player.getUniqueId());

        if (state != null && state.expiresAtMillis <= now) {
            clearCombat(player.getUniqueId(), false);
            state = null;
        }

        if (state == null) {
            boolean hadAllowFlight = isSurvivalLike(player) && player.getAllowFlight();
            BossBar bossBar = Bukkit.createBossBar(
                    bossBarTitle(combatDurationSeconds),
                    readBarColor(),
                    readBarStyle()
            );
            bossBar.setVisible(true);
            bossBar.addPlayer(player);

            state = new CombatState(expiresAt, bossBar, hadAllowFlight);
            combat.put(player.getUniqueId(), state);
            sendMessage(player, "combat-started");
        } else {
            state.expiresAtMillis = expiresAt;
        }

        enforceFlight(player, state);
        updateBossBar(state, expiresAt - System.currentTimeMillis());
    }

    private void tickCombat() {
        long now = System.currentTimeMillis();
        blockedProjectileTargets.entrySet().removeIf(entry -> entry.getValue() <= now);

        for (Map.Entry<UUID, CombatState> entry : Map.copyOf(combat).entrySet()) {
            UUID uuid = entry.getKey();
            CombatState state = entry.getValue();
            Player player = Bukkit.getPlayer(uuid);

            if (player == null || !player.isOnline()) {
                clearCombat(uuid, false);
                continue;
            }

            long remainingMillis = state.expiresAtMillis - now;
            if (remainingMillis <= 0L) {
                clearCombat(uuid, true);
                sendMessage(player, "combat-ended");
                continue;
            }

            enforceFlight(player, state);
            updateBossBar(state, remainingMillis);
        }
    }

    private void updateBossBar(CombatState state, long remainingMillis) {
        long seconds = Math.max(1L, (remainingMillis + 999L) / 1_000L);
        state.bossBar.setTitle(bossBarTitle(seconds));

        double progress = remainingMillis / (combatDurationSeconds * 1_000.0);
        state.bossBar.setProgress(Math.max(0.0, Math.min(1.0, progress)));
    }

    private String bossBarTitle(long seconds) {
        String title = getConfig().getString(
                "bossbar.title",
                "&fДо окончания PvP &8- &b%seconds% секунд"
        );
        return color(title.replace("%seconds%", Long.toString(seconds)));
    }

    private void clearCombat(UUID uuid, boolean restoreFlight) {
        CombatState state = combat.remove(uuid);
        if (state == null) {
            return;
        }

        state.bossBar.removeAll();

        Player player = Bukkit.getPlayer(uuid);
        if (restoreFlight && player != null && player.isOnline() && !player.isDead()
                && state.hadAllowFlight && isSurvivalLike(player)) {
            player.setAllowFlight(true);
        }
    }

    private void enforceFlight(Player player, CombatState state) {
        if (!isSurvivalLike(player) || player.isGliding() || !player.getAllowFlight()) {
            return;
        }

        if (player.isFlying()) {
            player.setFlying(false);
        }
        player.setAllowFlight(false);

        if (!state.flightWarningSent) {
            sendMessage(player, "flight-disabled");
            state.flightWarningSent = true;
        }
    }

    private boolean isSurvivalLike(Player player) {
        return player.getGameMode() == GameMode.SURVIVAL
                || player.getGameMode() == GameMode.ADVENTURE;
    }

    private boolean isInCombat(Player player) {
        CombatState state = combat.get(player.getUniqueId());
        return state != null && state.expiresAtMillis > System.currentTimeMillis();
    }

    private boolean canUseCommands(Player player) {
        if (player.isOp()) {
            return true;
        }

        String permission = getConfig().getString("bypass.permission", "cwantirelog.bypass");
        return permission != null && !permission.isBlank() && player.hasPermission(permission);
    }

    private boolean canStartCombat(Player attacker, Player victim) {
        if (attacker.getUniqueId().equals(victim.getUniqueId())
                || !victim.getWorld().getPVP()) {
            return false;
        }

        Team attackerTeam = getPlayerTeam(attacker);
        Team victimTeam = getPlayerTeam(victim);

        return attackerTeam == null || victimTeam == null
                || !attackerTeam.getName().equalsIgnoreCase(victimTeam.getName())
                || attackerTeam.allowFriendlyFire();
    }

    private Team getPlayerTeam(Player player) {
        Team team = player.getScoreboard().getEntryTeam(player.getName());
        if (team != null) {
            return team;
        }

        if (Bukkit.getScoreboardManager() == null) {
            return null;
        }
        return Bukkit.getScoreboardManager().getMainScoreboard()
                .getEntryTeam(player.getName());
    }

    private Player findResponsiblePlayer(Entity entity) {
        if (entity instanceof Player player) {
            return player;
        }
        if (entity instanceof Projectile projectile
                && projectile.getShooter() instanceof Player shooter) {
            return shooter;
        }
        if (entity instanceof TNTPrimed tnt && tnt.getSource() instanceof Player shooter) {
            return shooter;
        }
        return null;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerDamage(EntityDamageByEntityEvent event) {
        if (!(event.getEntity() instanceof Player victim) || event.getFinalDamage() <= 0.0) {
            return;
        }

        Player attacker = findResponsiblePlayer(event.getDamageSource().getCausingEntity());
        if (attacker == null) {
            attacker = findResponsiblePlayer(event.getDamager());
        }

        if (attacker == null || event.getFinalDamage() <= 0.0
                || !canStartCombat(attacker, victim)) {
            return;
        }

        enterCombat(attacker, victim);

        if (event.getDamager() == attacker
                && attacker.getInventory().getItemInMainHand().getType() == Material.MACE
                && isInCombat(attacker)
                && !attacker.hasCooldown(Material.MACE)) {
            applyCooldown(attacker, "mace", attacker.getInventory().getItemInMainHand());
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onMaceCooldownGuard(EntityDamageByEntityEvent event) {
        if (!(event.getEntity() instanceof Player)) {
            return;
        }

        if (!(event.getDamager() instanceof Player attacker)
                || !isInCombat(attacker)
                || attacker.getInventory().getItemInMainHand().getType() != Material.MACE) {
            return;
        }

        if (attacker.hasCooldown(Material.MACE)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void rememberCancelledProjectileDamage(EntityDamageByEntityEvent event) {
        if (!(event.getEntity() instanceof Player victim)
                || !(event.getDamager() instanceof Projectile projectile)) {
            return;
        }

        ProjectileTarget target = new ProjectileTarget(
                projectile.getUniqueId(),
                victim.getUniqueId()
        );

        if (event.isCancelled()) {
            blockedProjectileTargets.put(target, System.currentTimeMillis() + 30_000L);
        } else {
            blockedProjectileTargets.remove(target);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onProjectileHit(ProjectileHitEvent event) {
        Entity hitEntity = event.getHitEntity();
        if (!(hitEntity instanceof Player victim)) {
            return;
        }

        Projectile projectile = event.getEntity();
        if (!(projectile.getShooter() instanceof Player attacker)) {
            return;
        }

        ProjectileTarget target = new ProjectileTarget(
                projectile.getUniqueId(),
                victim.getUniqueId()
        );
        Long blockedUntil = blockedProjectileTargets.remove(target);
        if (blockedUntil != null && blockedUntil > System.currentTimeMillis()) {
            return;
        }

        if (!canStartCombat(attacker, victim)) {
            return;
        }

        enterCombat(attacker, victim);
    }

    @EventHandler(ignoreCancelled = true)
    public void onPotionSplash(PotionSplashEvent event) {
        if (!(event.getPotion().getShooter() instanceof Player attacker)) {
            return;
        }

        for (org.bukkit.entity.LivingEntity affected : event.getAffectedEntities()) {
            if (affected instanceof Player victim && canStartCombat(attacker, victim)) {
                enterCombat(attacker, victim);
            }
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onLingeringPotionApply(AreaEffectCloudApplyEvent event) {
        AreaEffectCloud cloud = event.getEntity();
        if (!(cloud.getSource() instanceof Player attacker)) {
            return;
        }

        for (org.bukkit.entity.LivingEntity affected : event.getAffectedEntities()) {
            if (affected instanceof Player victim && canStartCombat(attacker, victim)) {
                enterCombat(attacker, victim);
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onCommand(PlayerCommandPreprocessEvent event) {
        Player player = event.getPlayer();
        if (!isInCombat(player) || canUseCommands(player)) {
            return;
        }

        event.setCancelled(true);
        sendMessage(player, "command-blocked");
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onToggleFlight(PlayerToggleFlightEvent event) {
        Player player = event.getPlayer();
        if (!event.isFlying() || !isInCombat(player) || !isSurvivalLike(player)
                || player.isGliding()) {
            return;
        }

        event.setCancelled(true);
        player.setAllowFlight(false);

        CombatState state = combat.get(player.getUniqueId());
        if (state != null && !state.flightWarningSent) {
            sendMessage(player, "flight-disabled");
            state.flightWarningSent = true;
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onCombatMovement(PlayerMoveEvent event) {
        Player player = event.getPlayer();
        if (!player.getAllowFlight() || !isInCombat(player) || !isSurvivalLike(player)
                || player.isGliding()) {
            return;
        }

        CombatState state = combat.get(player.getUniqueId());
        if (state != null) {
            enforceFlight(player, state);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        Player player = event.getPlayer();
        if (!isInCombat(player)) {
            return;
        }

        String cause = event.getCause().name();
        if ("ENDER_PEARL".equals(cause) || "CHORUS_FRUIT".equals(cause)) {
            return;
        }

        event.setCancelled(true);
        sendMessage(player, "teleport-blocked");
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onItemUse(PlayerInteractEvent event) {
        Player player = event.getPlayer();
        if (!isInCombat(player)) {
            return;
        }

        Action action = event.getAction();
        if (event.getHand() != EquipmentSlot.HAND
                || (action != Action.RIGHT_CLICK_AIR && action != Action.RIGHT_CLICK_BLOCK)) {
            return;
        }

        ItemStack item = event.getItem();
        if (item == null || item.getType().isAir()) {
            return;
        }

        Material usedMaterial = item.getType();
        String cooldownKey = cooldownKey(usedMaterial);
        if (cooldownKey == null) {
            return;
        }

        if (usedMaterial == Material.FIREWORK_ROCKET && !player.isGliding()) {
            return;
        }

        if (hasCooldown(player, cooldownKey)) {
            event.setCancelled(true);
            notifyBlockedCooldownOnce(player, cooldownKey, item);
            return;
        }

        // Food, chorus fruit and drinkable potions only receive cooldown after
        // PlayerItemConsumeEvent confirms that the consumption finished.
        if (isConsumeOnFinish(usedMaterial)) {
            return;
        }

        // Fireworks boost Elytra immediately on right-click; other launch-based
        // items are handled by ProjectileLaunchEvent to avoid premature cooldowns.
        if (usedMaterial == Material.FIREWORK_ROCKET && player.isGliding()) {
            applyCooldown(player, cooldownKey, item);
        }
    }

    private boolean isConsumeOnFinish(Material material) {
        return material == Material.GOLDEN_APPLE
                || material == Material.ENCHANTED_GOLDEN_APPLE
                || material == Material.CHORUS_FRUIT
                || material == Material.POTION;
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onItemConsume(PlayerItemConsumeEvent event) {
        Player player = event.getPlayer();
        if (!isInCombat(player)) {
            return;
        }

        ItemStack consumedItem = event.getItem();
        String key = cooldownKey(consumedItem.getType());
        if (!isConsumeOnFinish(consumedItem.getType()) || key == null) {
            return;
        }

        if (hasCooldown(player, key)) {
            event.setCancelled(true);
            notifyBlockedCooldownOnce(player, key, consumedItem);
            return;
        }

        applyCooldown(player, key, consumedItem);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onProjectileLaunch(ProjectileLaunchEvent event) {
        Projectile projectile = event.getEntity();
        if (!(projectile.getShooter() instanceof Player player) || !isInCombat(player)) {
            return;
        }

        Material usedMaterial = null;
        if (projectile instanceof ThrownPotion thrownPotion) {
            usedMaterial = thrownPotion.getItem().getType();
        } else {
            usedMaterial = switch (projectile.getType()) {
                case ENDER_PEARL -> Material.ENDER_PEARL;
                case TRIDENT -> Material.TRIDENT;
                case WIND_CHARGE -> Material.WIND_CHARGE;
                default -> null;
            };
        }

        if (usedMaterial == null) {
            return;
        }

        String key = cooldownKey(usedMaterial);
        if (key == null) {
            return;
        }

        ItemStack usedItem = new ItemStack(usedMaterial);
        if (hasCooldown(player, key)) {
            event.setCancelled(true);
            notifyBlockedCooldownOnce(player, key, usedItem);
            return;
        }

        applyCooldown(player, key, usedItem);
    }

    private String cooldownKey(Material material) {
        return switch (material) {
            case GOLDEN_APPLE -> "golden-apple";
            case ENCHANTED_GOLDEN_APPLE -> "enchanted-golden-apple";
            case CHORUS_FRUIT -> "chorus-fruit";
            case POTION, SPLASH_POTION, LINGERING_POTION -> "potion";
            case ENDER_PEARL -> "ender-pearl";
            case FIREWORK_ROCKET -> "firework-rocket";
            case TRIDENT -> "trident";
            case WIND_CHARGE -> "wind-charge";
            default -> null;
        };
    }

    private boolean hasCooldown(Player player, String key) {
        if ("potion".equals(key)) {
            return player.hasCooldown(Material.POTION)
                    || player.hasCooldown(Material.SPLASH_POTION)
                    || player.hasCooldown(Material.LINGERING_POTION);
        }
        Material material = cooldownMaterial(key);
        return material != null && player.hasCooldown(material);
    }

    private void applyCooldown(Player player, String key, ItemStack usedItem) {
        int seconds = Math.max(0, getConfig().getInt("cooldowns." + key, 0));
        if (seconds <= 0) {
            return;
        }

        int ticks = Math.min(seconds, Integer.MAX_VALUE / 20) * 20;
        if ("potion".equals(key)) {
            player.setCooldown(Material.POTION, ticks);
            player.setCooldown(Material.SPLASH_POTION, ticks);
            player.setCooldown(Material.LINGERING_POTION, ticks);
        } else {
            Material material = cooldownMaterial(key);
            if (material == null) {
                return;
            }
            player.setCooldown(material, ticks);
        }

        rememberCooldownNotice(player, key, ticks);
        sendCooldownMessage(player, key, usedItem, seconds);
    }

    private void notifyBlockedCooldownOnce(Player player, String key, ItemStack usedItem) {
        int remainingTicks = remainingCooldownTicks(player, key);
        if (remainingTicks <= 0) {
            return;
        }

        long now = System.currentTimeMillis();
        long rememberedUntil = cooldownNoticeExpiry
                .getOrDefault(player.getUniqueId(), Map.of())
                .getOrDefault(key, 0L);

        if (rememberedUntil > now) {
            return;
        }

        rememberCooldownNotice(player, key, remainingTicks);
        int remainingSeconds = Math.max(1, (remainingTicks + 19) / 20);
        sendCooldownMessage(player, key, usedItem, remainingSeconds);
    }

    private void rememberCooldownNotice(Player player, String key, int ticks) {
        long expiresAt = System.currentTimeMillis() + ticks * 50L;
        cooldownNoticeExpiry
                .computeIfAbsent(player.getUniqueId(), ignored -> new HashMap<>())
                .put(key, expiresAt);
    }

    private int remainingCooldownTicks(Player player, String key) {
        if ("potion".equals(key)) {
            return Math.max(
                    player.getCooldown(Material.POTION),
                    Math.max(
                            player.getCooldown(Material.SPLASH_POTION),
                            player.getCooldown(Material.LINGERING_POTION)
                    )
            );
        }

        Material material = cooldownMaterial(key);
        return material == null ? 0 : player.getCooldown(material);
    }

    private void sendCooldownMessage(Player player, String key, ItemStack usedItem, int seconds) {
        String itemName = null;
        if (usedItem != null && usedItem.hasItemMeta()
                && usedItem.getItemMeta().displayName() != null) {
            itemName = PlainTextComponentSerializer.plainText()
                    .serialize(usedItem.getItemMeta().displayName());
        }

        if (itemName == null || itemName.isBlank()) {
            itemName = switch (key) {
                case "golden-apple" -> "Золотое яблоко";
                case "enchanted-golden-apple" -> "Зачарованное золотое яблоко";
                case "chorus-fruit" -> "Плод хоруса";
                case "potion" -> "Зелье";
                case "ender-pearl" -> "Эндер-жемчуг";
                case "firework-rocket" -> "Фейерверк";
                case "trident" -> "Трезубец";
                case "wind-charge" -> "Заряд ветра";
                case "mace" -> "Булава";
                default -> key;
            };
        }

        itemName = itemName.replaceAll("(?i)[&§][0-9A-FK-ORX]", "");

        String message = getConfig().getString(
                "messages.item-cooldown",
                "&bPvP &8» &fПредмет {предмет} будет доступен через &b{время}."
        );
        if (message == null || message.isBlank()) {
            return;
        }

        message = message.replace("{предмет}", itemName)
                .replace("{время}", formatCooldownTime(seconds));
        player.sendMessage(AMPERSAND.deserialize(message));
    }

    private String formatCooldownTime(int totalSeconds) {
        int minutes = totalSeconds / 60;
        int seconds = totalSeconds % 60;

        if (minutes == 0) {
            return seconds + " " + russianWord(seconds, "секунду", "секунды", "секунд");
        }
        if (seconds == 0) {
            return minutes + " " + russianWord(minutes, "минуту", "минуты", "минут");
        }
        return minutes + " " + russianWord(minutes, "минуту", "минуты", "минут")
                + " " + seconds + " "
                + russianWord(seconds, "секунду", "секунды", "секунд");
    }

    private String russianWord(int number, String one, String few, String many) {
        int lastTwo = number % 100;
        if (lastTwo >= 11 && lastTwo <= 14) {
            return many;
        }

        return switch (number % 10) {
            case 1 -> one;
            case 2, 3, 4 -> few;
            default -> many;
        };
    }

    private Material cooldownMaterial(String key) {
        return switch (key) {
            case "golden-apple" -> Material.GOLDEN_APPLE;
            case "enchanted-golden-apple" -> Material.ENCHANTED_GOLDEN_APPLE;
            case "chorus-fruit" -> Material.CHORUS_FRUIT;
            case "ender-pearl" -> Material.ENDER_PEARL;
            case "firework-rocket" -> Material.FIREWORK_ROCKET;
            case "trident" -> Material.TRIDENT;
            case "wind-charge" -> Material.WIND_CHARGE;
            case "mace" -> Material.MACE;
            default -> null;
        };
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        if (getConfig().getBoolean("system-messages.hide-join", true)) {
            event.joinMessage(null);
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();

        if (getConfig().getBoolean("system-messages.hide-quit", true)) {
            event.quitMessage(null);
        }

        if (isInCombat(player)) {
            clearCombat(player.getUniqueId(), false);
            dropInventoryAndExperience(player);
            player.setHealth(0.0);
            sendMessage(player, "logout-punishment");
        } else {
            clearCombat(player.getUniqueId(), false);
        }
        cooldownNoticeExpiry.remove(player.getUniqueId());
    }

    private void dropInventoryAndExperience(Player player) {
        Location location = player.getLocation();
        PlayerInventory inventory = player.getInventory();

        for (ItemStack item : inventory.getStorageContents()) {
            dropItem(location, item);
        }
        for (ItemStack item : inventory.getArmorContents()) {
            dropItem(location, item);
        }
        dropItem(location, inventory.getItemInOffHand());
        dropItem(location, player.getItemOnCursor());

        int totalExperience = Math.max(0, player.getTotalExperience());
        inventory.clear();
        inventory.setArmorContents(new ItemStack[4]);
        inventory.setItemInOffHand(new ItemStack(Material.AIR));
        player.setItemOnCursor(new ItemStack(Material.AIR));
        player.setLevel(0);
        player.setExp(0.0f);
        player.setTotalExperience(0);

        if (totalExperience > 0) {
            // One orb avoids an entity-spawn amplification/lag exploit when a
            // player has an unusually large amount of stored experience.
            ExperienceOrb orb = location.getWorld().spawn(location, ExperienceOrb.class);
            orb.setExperience(totalExperience);
        }
    }

    private void dropItem(Location location, ItemStack item) {
        if (item != null && !item.getType().isAir() && item.getAmount() > 0) {
            location.getWorld().dropItemNaturally(location, item.clone());
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onDeath(PlayerDeathEvent event) {
        Player player = event.getPlayer();

        if (getConfig().getBoolean("system-messages.hide-death", true)) {
            event.deathMessage(null);
        }

        if (canUseCommands(player)) {
            event.setKeepInventory(true);
            event.setKeepLevel(true);
            event.getDrops().clear();
            event.setDroppedExp(0);
        }

        boolean wasInCombat = combat.containsKey(player.getUniqueId());
        clearCombat(player.getUniqueId(), false);
        cooldownNoticeExpiry.remove(player.getUniqueId());
        if (wasInCombat) {
            sendMessage(player, "combat-ended");
        }
    }

    private BarColor readBarColor() {
        String configured = getConfig().getString("bossbar.color", "BLUE");
        try {
            return BarColor.valueOf(configured.toUpperCase());
        } catch (IllegalArgumentException exception) {
            getLogger().warning("Unknown bossbar.color '" + configured + "'. Using BLUE.");
            return BarColor.BLUE;
        }
    }

    private BarStyle readBarStyle() {
        String configured = getConfig().getString("bossbar.style", "SOLID");
        try {
            return BarStyle.valueOf(configured.toUpperCase());
        } catch (IllegalArgumentException exception) {
            getLogger().warning("Unknown bossbar.style '" + configured + "'. Using SOLID.");
            return BarStyle.SOLID;
        }
    }

    private void sendMessage(Player player, String key) {
        String defaultMessage = switch (key) {
            case "combat-started" ->
                    "&bPvP &8» &fВы вошли в &bPvP &fрежим. Не выходите с сервера.";
            case "combat-ended" ->
                    "&bPvP &8» &fРежим &bPvP &fокончен. Можно выходить.";
            default -> "";
        };

        String message = getConfig().getString("messages." + key, defaultMessage);
        if (message != null && !message.isBlank()) {
            player.sendMessage(AMPERSAND.deserialize(message));
        }
    }

    private String color(String input) {
        return SECTION.serialize(AMPERSAND.deserialize(input));
    }

    private record ProjectileTarget(UUID projectileId, UUID victimId) {
    }

    private static final class CombatState {
        private long expiresAtMillis;
        private final BossBar bossBar;
        private final boolean hadAllowFlight;
        private boolean flightWarningSent;

        private CombatState(long expiresAtMillis, BossBar bossBar, boolean hadAllowFlight) {
            this.expiresAtMillis = expiresAtMillis;
            this.bossBar = bossBar;
            this.hadAllowFlight = hadAllowFlight;
        }
    }
}