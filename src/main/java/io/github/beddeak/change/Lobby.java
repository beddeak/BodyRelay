package io.github.beddeak.change;

import org.bukkit.Bukkit;
import org.bukkit.GameRules;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.entity.Player;
import org.bukkit.generator.ChunkGenerator;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** An empty void world with a sealed room, so waiting players see nothing of the game. */
final class Lobby {

    private static final int FLOOR_Y = 100;
    private static final int RADIUS = 6;

    private final World world;

    private Lobby(World world) {
        this.world = world;
    }

    static Lobby open(ChangePlugin plugin, String name, boolean oldSave) throws IOException {
        if (!name.matches("[A-Za-z0-9_-][A-Za-z0-9._-]*")) {
            throw new IllegalArgumentException("대기실 월드 이름을 확인하세요. " + name);
        }
        World primary = Bukkit.getWorlds().getFirst();
        WorldCreator creator = new WorldCreator(name);
        Path container = Bukkit.getWorldContainer().toPath();
        Path dimension = container.resolve(primary.getName()).resolve("dimensions")
                .resolve(creator.key().getNamespace()).resolve(creator.key().getKey());
        Path marker = plugin.getDataFolder().toPath().resolve("lobbies")
                .resolve(primary.getUID().toString()).resolve(name + ".txt");
        boolean claimed = Files.isRegularFile(marker);
        boolean exists = !Files.notExists(container.resolve(name)) || !Files.notExists(dimension);
        World world = Bukkit.getWorld(name);
        World byKey = Bukkit.getWorld(creator.key());
        if (name.equalsIgnoreCase(primary.getName()) || world != byKey || primary.equals(world)
                || (world != null && !claimed)) {
            throw collision(name);
        }
        // A stock 1.0.0 lobby has no marker. Only reuse an intact room, without rebuilding it.
        boolean legacy = oldSave && name.equals("change_lobby");
        if (exists && !claimed && !legacy) { throw collision(name); }
        if (world == null) {
            world = creator.generator(new ChunkGenerator() { }).generateStructures(false).createWorld();
        }
        if (world == null || world.equals(primary) || !world.getKey().equals(creator.key())
                || !name.equals(world.getName()) || (claimed && !Files.readString(marker).trim().equals(world.getUID().toString()))) {
            throw collision(name);
        }
        if (claimed || exists) {
            if (!roomMatches(world, false)) { throw collision(name); }
            if (!claimed) { AtomicFiles.write(marker, world.getUID().toString()); }
            return new Lobby(world);
        }
        if (!roomMatches(world, true)) { throw collision(name); }

        world.setGameRule(GameRules.SPAWN_MOBS, false);
        world.setGameRule(GameRules.ADVANCE_TIME, false);
        world.setGameRule(GameRules.ADVANCE_WEATHER, false);
        world.setTime(6000);
        world.setStorm(false);
        world.setThundering(false);
        world.setSpawnLocation(0, FLOOR_Y + 1, 0);
        for (int x = -RADIUS; x <= RADIUS; x++) {
            for (int z = -RADIUS; z <= RADIUS; z++) {
                boolean edge = Math.abs(x) == RADIUS || Math.abs(z) == RADIUS;
                world.getBlockAt(x, FLOOR_Y, z).setType(Material.SMOOTH_QUARTZ, false);
                for (int y = FLOOR_Y + 1; y <= FLOOR_Y + 4; y++) {
                    world.getBlockAt(x, y, z).setType(edge ? Material.BARRIER : Material.AIR, false);
                }
            }
        }
        AtomicFiles.write(marker, world.getUID().toString());
        return new Lobby(world);
    }

    private static IllegalStateException collision(String name) {
        return new IllegalStateException("기존 월드나 변경된 방을 대기실로 덮어쓸 수 없습니다. lobby-world를 확인하세요. " + name);
    }

    /** Check the entire footprint before any block or game rule is changed. */
    private static boolean roomMatches(World world, boolean empty) {
        for (int x = -RADIUS; x <= RADIUS; x++) {
            for (int z = -RADIUS; z <= RADIUS; z++) {
                boolean edge = Math.abs(x) == RADIUS || Math.abs(z) == RADIUS;
                for (int y = FLOOR_Y; y <= FLOOR_Y + 4; y++) {
                    Material expected = empty ? Material.AIR : y == FLOOR_Y ? Material.SMOOTH_QUARTZ
                            : edge ? Material.BARRIER : Material.AIR;
                    if (world.getBlockAt(x, y, z).getType() != expected) { return false; }
                }
            }
        }
        return true;
    }

    Location spawn() {
        return new Location(world, 0.5, FLOOR_Y + 1, 0.5);
    }

    boolean contains(Player player) {
        return world.equals(player.getWorld());
    }

    boolean contains(Location location) {
        return location != null && world.equals(location.getWorld());
    }

    boolean fellOut(Player player) {
        return contains(player) && player.getLocation().getY() < FLOOR_Y - 3;
    }
}
