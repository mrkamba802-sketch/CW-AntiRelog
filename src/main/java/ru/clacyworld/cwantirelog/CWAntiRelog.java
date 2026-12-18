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
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.entity.TNTPrimed;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.entity.ProjectileHitEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

public final class CWAntiRelog extends JavaPlugin implements Listener {

    private static final LegacyComponentSerializer AMPERSAND =
            LegacyComponentSerializer.legacyAmpersand();
    private static final LegacyComponentSerializer SECTION =
            LegacyComponentSerializer.legacySection();

    private final Map<UUID, CombatState> combat = new HashMap<>();
    private BukkitTask combatTask;
    private int combatDurationSeconds;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        combatDurationSeconds = Math.max(1, getConfig().getInt("combat.duration-seconds", 30));

        getServer().getPluginManager().registerEvents(this, this);
        combatTask = getServer().getScheduler().runTaskTimer(this, this::tickCombat, 20L, 20L);

        getLogger().info("CW-AntiRelog enabled.");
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
    }

    private void enterCombat(Player first, Player second) {
        tagPlayer(first);
        tagPlayer(second);
    }

    private void tagPlayer(Player player) {
        if (isBypass(player)) {
            return;
        }

        long expiresAt = System.currentTimeMillis() + combatDurationSeconds * 1_000L;
        CombatState state = combat.get(player.getUniqueId());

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
        } else {
            state.expiresAtMillis = expiresAt;
        }

        enforceFlight(player, state);
        updateBossBar(state, expiresAt - System.currentTimeMillis());
    }

    private void tickCombat() {
        long now = System.currentTimeMillis();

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

    private boolean isBypass(Player player) {
        if (player.isOp()) {
            return true;
        }

        String permission = getConfig().getString("bypass.permission", "cwantirelog.bypass");
        return permission != null && !permission.isBlank() && player.hasPermission(permission);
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

        if (attacker == null || attacker.getUniqueId().equals(victim.getUniqueId())) {
            return;
        }

        enterCombat(attacker, victim);

        if (event.getDamager() == attacker
                && attacker.getInventory().getItemInMainHand().getType() == Material.MACE
                && isInCombat(attacker)
                && !isBypass(attacker)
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
                || isBypass(attacker)
                || attacker.getInventory().getItemInMainHand().getType() != Material.MACE) {
            return;
        }

        if (attacker.hasCooldown(Material.MACE)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onProjectileHit(ProjectileHitEvent event) {
        if (!(event.getHitEntity() instanceof Player victim)
                || !(event.getEntity().getShooter() instanceof Player attacker)
                || attacker.getUniqueId().equals(victim.getUniqueId())) {
            return;
        }

        enterCombat(attacker, victim);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onCommand(PlayerCommandPreprocessEvent event) {
        Player player = event.getPlayer();
        if (!isInCombat(player) || isBypass(player)) {
            return;
        }

        event.setCancelled(true);
        sendMessage(player, "command-blocked");
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        Player player = event.getPlayer();
        if (!isInCombat(player) || isBypass(player)) {
            return;
        }

        String cause = event.getCause().name();
        if ("ENDER_PEARL".equals(cause)
                || "CHORUS_FRUIT".equals(cause)
                || "CONSUMABLE_EFFECT".equals(cause)) {
            return;
        }

        event.setCancelled(true);
        sendMessage(player, "teleport-blocked");
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onItemUse(PlayerInteractEvent event) {
        Player player = event.getPlayer();
        if (!isInCombat(player) || isBypass(player)) {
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

        if (hasCooldown(player, cooldownKey)) {
            event.setCancelled(true);
            return;
        }

        applyCooldown(player, cooldownKey, item);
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

        sendCooldownMessage(player, key, usedItem, seconds);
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

        CombatState state = combat.get(player.getUniqueId());
        if (state != null && !isBypass(player)) {
            clearCombat(player.getUniqueId(), false);
            dropInventoryAndExperience(player);
            player.setHealth(0.0);
            sendMessage(player, "logout-punishment");
        } else {
            clearCombat(player.getUniqueId(), false);
        }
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

        int totalExperience = Math.max(0, player.getTotalExperience());
        inventory.clear();
        inventory.setArmorContents(new ItemStack[4]);
        inventory.setItemInOffHand(new ItemStack(Material.AIR));
        player.setLevel(0);
        player.setExp(0.0f);
        player.setTotalExperience(0);

        int remaining = totalExperience;
        while (remaining > 0) {
            int amount = Math.min(remaining, 2_477);
            ExperienceOrb orb = location.getWorld().spawn(location, ExperienceOrb.class);
            orb.setExperience(amount);
            remaining -= amount;
        }
    }

    private void dropItem(Location location, ItemStack item) {
        if (item != null && !item.getType().isAir() && item.getAmount() > 0) {
            location.getWorld().dropItemNaturally(location, item.clone());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDeath(PlayerDeathEvent event) {
        Player player = event.getPlayer();

        if (getConfig().getBoolean("system-messages.hide-death", true)) {
            event.deathMessage(null);
        }

        if (isBypass(player)) {
            event.setKeepInventory(true);
            event.setKeepLevel(true);
            event.getDrops().clear();
            event.setDroppedExp(0);
        }

        clearCombat(player.getUniqueId(), false);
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
        String message = getConfig().getString("messages." + key, "");
        if (message != null && !message.isBlank()) {
            player.sendMessage(AMPERSAND.deserialize(message));
        }
    }

    private String color(String input) {
        return SECTION.serialize(AMPERSAND.deserialize(input));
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