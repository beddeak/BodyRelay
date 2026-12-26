package io.github.beddeak.change;

import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.GameRules;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.potion.PotionEffect;
import org.bukkit.util.Vector;

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/** Everything that belongs to the shared body. The controller's name, skin and permissions never move. */
record BodySnapshot(Location location, Vector velocity, float fallDistance, boolean gliding, GameMode gameMode,
                    double health, double absorption, int foodLevel, float saturation, float exhaustion,
                    int level, float exp, int totalExperience,
                    ItemStack[] inventory, int heldSlot, ItemStack[] enderChest,
                    List<PotionEffect> effects, int fireTicks, int freezeTicks, int remainingAir,
                    Location respawn) {

    static BodySnapshot capture(Player player) {
        PlayerInventory inventory = player.getInventory();
        return new BodySnapshot(player.getLocation(), player.getVelocity(), player.getFallDistance(), player.isGliding(), player.getGameMode(),
                player.getHealth(), player.getAbsorptionAmount(), player.getFoodLevel(), player.getSaturation(), player.getExhaustion(),
                player.getLevel(), player.getExp(), player.getTotalExperience(),
                copy(inventory.getContents()), inventory.getHeldItemSlot(), copy(player.getEnderChest().getContents()),
                List.copyOf(player.getActivePotionEffects()), player.getFireTicks(), player.getFreezeTicks(), player.getRemainingAir(),
                player.getRespawnLocation(false));
    }

    /** A dead controller hands over the body as it would respawn: at the respawn point with whatever keepInventory kept. */
    static BodySnapshot afterDeath(Player player) {
        Location spawn = player.getRespawnLocation(true);
        if (spawn == null) {
            spawn = Bukkit.getWorlds().getFirst().getSpawnLocation();
        }
        boolean keep = Boolean.TRUE.equals(player.getWorld().getGameRuleValue(GameRules.KEEP_INVENTORY));
        PlayerInventory inventory = player.getInventory();
        return new BodySnapshot(spawn, new Vector(), 0f, false, player.getGameMode(),
                maxHealth(player), 0, 20, 5f, 0f,
                keep ? player.getLevel() : 0, keep ? player.getExp() : 0f, keep ? player.getTotalExperience() : 0,
                copy(inventory.getContents()), inventory.getHeldItemSlot(), copy(player.getEnderChest().getContents()),
                List.of(), 0, 0, player.getMaximumAir(), player.getRespawnLocation(false));
    }

    /** Movement must succeed before this method is called. Never copy gear to a stranded player. */
    void applyState(Player player, Settings settings) {
        applyContents(player, settings.enderChest(), settings.respawnPoint());
        player.setVelocity(velocity.clone());
        player.setFallDistance(fallDistance);
        player.setGliding(gliding);
    }

    void restorePersonal(Player player, boolean restoreEnder, boolean restoreRespawn) {
        applyContents(player, restoreEnder, restoreRespawn);
        player.setFallDistance(0f);
        player.setGliding(false);
    }

    private void applyContents(Player player, boolean enderEnabled, boolean respawnEnabled) {
        if (player.getGameMode() != gameMode) {
            player.setGameMode(gameMode);
            if (player.getGameMode() != gameMode) {
                throw new IllegalStateException("게임 모드 변경이 취소되었습니다.");
            }
        }
        PlayerInventory target = player.getInventory();
        target.setContents(copy(inventory));
        target.setHeldItemSlot(heldSlot);
        if (enderEnabled) { player.getEnderChest().setContents(copy(enderChest)); }
        player.clearActivePotionEffects();
        player.addPotionEffects(effects);
        player.setHealth(Math.min(Math.max(health, 0.5), maxHealth(player)));
        player.setAbsorptionAmount(absorption);
        player.setFoodLevel(foodLevel);
        player.setSaturation(saturation);
        player.setExhaustion(exhaustion);
        player.setLevel(level);
        player.setExp(exp);
        player.setTotalExperience(totalExperience);
        player.setFireTicks(fireTicks);
        player.setFreezeTicks(freezeTicks);
        player.setRemainingAir(remainingAir);
        if (respawnEnabled) { player.setRespawnLocation(respawn, true); }
    }

    void restoreKept(Player player, Settings settings) {
        player.getInventory().setContents(copy(inventory));
        player.getInventory().setHeldItemSlot(heldSlot);
        if (settings.enderChest()) { player.getEnderChest().setContents(copy(enderChest)); }
        if (settings.respawnPoint()) { player.setRespawnLocation(respawn, true); }
        player.setLevel(level);
        player.setExp(exp);
        player.setTotalExperience(totalExperience);
    }

    /** Leaves the player with nothing that belongs to the body, so no item can exist twice. */
    static void clear(Player player, Settings settings) {
        player.getInventory().clear();
        player.setItemOnCursor(null);
        if (settings.enderChest()) {
            player.getEnderChest().clear();
        }
        player.setLevel(0);
        player.setExp(0f);
        player.setTotalExperience(0);
        if (settings.respawnPoint()) {
            player.setRespawnLocation(null, true);
        }
        if (player.isDead()) {
            return;
        }
        player.clearActivePotionEffects();
        player.setHealth(maxHealth(player));
        player.setAbsorptionAmount(0);
        player.setFoodLevel(20);
        player.setSaturation(5f);
        player.setExhaustion(0f);
        player.setFireTicks(0);
        player.setFreezeTicks(0);
        player.setRemainingAir(player.getMaximumAir());
        player.setFallDistance(0f);
        player.setGliding(false);
    }

    void save(ConfigurationSection section) {
        saveLocation(section, "location", location);
        section.set("fall-distance", (double) fallDistance);
        section.set("velocity-x", velocity.getX());
        section.set("velocity-y", velocity.getY());
        section.set("velocity-z", velocity.getZ());
        section.set("gliding", gliding);
        section.set("game-mode", gameMode.name());
        section.set("health", health);
        section.set("absorption", absorption);
        section.set("food", foodLevel);
        section.set("saturation", (double) saturation);
        section.set("exhaustion", (double) exhaustion);
        section.set("level", level);
        section.set("exp", (double) exp);
        section.set("total-experience", totalExperience);
        section.set("inventory", encode(inventory));
        section.set("held-slot", heldSlot);
        section.set("ender-chest", encode(enderChest));
        section.set("effects", new ArrayList<>(effects));
        section.set("fire-ticks", fireTicks);
        section.set("freeze-ticks", freezeTicks);
        section.set("air", remainingAir);
        saveLocation(section, "respawn", respawn);
    }

    static BodySnapshot load(ConfigurationSection section) {
        Location location = loadLocation(section.getConfigurationSection("location"));
        if (location == null) {
            throw new IllegalArgumentException("몸이 있던 월드를 찾을 수 없습니다");
        }
        for (String key : List.of("food", "level", "total-experience", "held-slot", "fire-ticks", "freeze-ticks", "air")) {
            if (!section.isInt(key)) { throw new IllegalArgumentException("몸 상태 누락: " + key); }
        }
        if (section.getInt("held-slot") < 0 || section.getInt("held-slot") > 8
                || section.getInt("food") < 0 || section.getInt("food") > 20
                || section.getInt("level") < 0 || section.getInt("total-experience") < 0
                || number(section, "health") <= 0 || number(section, "absorption") < 0
                || number(section, "exp") < 0 || number(section, "exp") > 1 || !section.isList("effects")) {
            throw new IllegalArgumentException("몸 상태가 유효하지 않습니다.");
        }
        List<PotionEffect> effects = new ArrayList<>();
        for (Object effect : section.getList("effects", List.of())) {
            if (!(effect instanceof PotionEffect potion)) { throw new IllegalArgumentException("물약 효과 오류"); }
            effects.add(potion);
        }
        if ((section.contains("respawn") && !section.isConfigurationSection("respawn"))
                || (section.contains("gliding") && !section.isBoolean("gliding"))
                || (section.contains("velocity-y") != section.contains("velocity-x"))
                || (section.contains("velocity-z") != section.contains("velocity-x"))) {
            throw new IllegalArgumentException("몸의 이동 상태 또는 리스폰 지점을 확인하세요.");
        }
        Vector motion = new Vector();
        if (section.contains("velocity-x")) {
            motion = new Vector(number(section, "velocity-x"), number(section, "velocity-y"), number(section, "velocity-z"));
        }
        return new BodySnapshot(location, motion, (float) number(section, "fall-distance"), section.getBoolean("gliding"),
                GameMode.valueOf(section.getString("game-mode", "")),
                number(section, "health"), number(section, "absorption"), section.getInt("food"),
                (float) number(section, "saturation"), (float) number(section, "exhaustion"),
                section.getInt("level"), (float) number(section, "exp"), section.getInt("total-experience"),
                decode(section.getString("inventory"), 41, 43), section.getInt("held-slot"),
                decode(section.getString("ender-chest"), 27),
                effects, section.getInt("fire-ticks"), section.getInt("freeze-ticks"), section.getInt("air"),
                loadLocation(section.getConfigurationSection("respawn")));
    }

    private static double number(ConfigurationSection section, String key) {
        if (!(section.get(key) instanceof Number value) || !Double.isFinite(value.doubleValue())
                || !Float.isFinite(value.floatValue())) {
            throw new IllegalArgumentException("몸 상태의 숫자 오류: " + key);
        }
        return value.doubleValue();
    }

    static double maxHealth(Player player) {
        AttributeInstance maxHealth = player.getAttribute(Attribute.MAX_HEALTH);
        return maxHealth == null ? 20.0 : maxHealth.getValue();
    }

    private static void saveLocation(ConfigurationSection section, String path, Location location) {
        if (location == null || location.getWorld() == null) {
            return;
        }
        ConfigurationSection target = section.createSection(path);
        target.set("world", location.getWorld().getName());
        target.set("world-id", location.getWorld().getUID().toString());
        target.set("x", location.getX());
        target.set("y", location.getY());
        target.set("z", location.getZ());
        target.set("yaw", (double) location.getYaw());
        target.set("pitch", (double) location.getPitch());
    }

    private static Location loadLocation(ConfigurationSection section) {
        if (section == null) {
            return null;
        }
        World world = Bukkit.getWorld(section.getString("world", ""));
        if (world == null || (section.contains("world-id")
                && !world.getUID().toString().equals(section.getString("world-id")))) {
            throw new IllegalArgumentException("몸 또는 리스폰 지점의 월드를 확인하세요.");
        }
        return new Location(world, number(section, "x"), number(section, "y"), number(section, "z"),
                (float) number(section, "yaw"), (float) number(section, "pitch"));
    }

    private static String encode(ItemStack[] items) {
        return Base64.getEncoder().encodeToString(ItemStack.serializeItemsAsBytes(items));
    }

    private static ItemStack[] decode(String text, int... counts) {
        return ItemStack.deserializeItemsFromBytes(ItemFrame.decode(text, counts));
    }

    private static ItemStack[] copy(ItemStack[] items) {
        ItemStack[] copy = new ItemStack[items.length];
        for (int i = 0; i < items.length; i++) {
            copy[i] = items[i] == null ? null : items[i].clone();
        }
        return copy;
    }
}
