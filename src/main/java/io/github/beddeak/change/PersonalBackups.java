package io.github.beddeak.change;

import org.bukkit.Bukkit;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.logging.Level;

/** One durable original per player, independent of the active game and of data.yml. */
final class PersonalBackups {
    private final ChangePlugin plugin;
    private final Path folder;

    PersonalBackups(ChangePlugin plugin) {
        this.plugin = plugin;
        folder = plugin.getDataFolder().toPath().resolve("originals")
                .resolve(Bukkit.getWorlds().getFirst().getUID().toString());
    }

    private Path file(Player player) {
        return folder.resolve(player.getUniqueId() + ".yml");
    }

    private YamlConfiguration read(Player player) throws Exception {
        YamlConfiguration data = new YamlConfiguration();
        data.load(file(player).toFile());
        if (!player.getUniqueId().toString().equals(data.getString("owner"))
                || !data.isString("session") || data.getInt("version") != 1) {
            throw new IllegalArgumentException("백업의 소유자·버전·게임 번호를 확인하세요.");
        }
        UUID.fromString(data.getString("session"));
        return data;
    }

    boolean pending(Player player) {
        return !Files.notExists(file(player));
    }

    /** Finish an older session first. A reconnect must never back up a shared or lobby copy. */
    boolean protect(Player player, UUID session, Settings settings, boolean fromLobby) {
        if (player.isDead()) { return false; }
        try {
            if (pending(player)) {
                YamlConfiguration previous = read(player);
                if (session.toString().equals(previous.getString("session"))) {
                    validate(previous, player);
                    return true;
                }
                if (!restore(player)) { return false; }
            }
            player.closeInventory();
            YamlConfiguration data = new YamlConfiguration();
            data.set("version", 1);
            data.set("owner", player.getUniqueId().toString());
            data.set("session", session.toString());
            data.set("share-ender", settings.enderChest());
            data.set("share-respawn", settings.respawnPoint());
            BodySnapshot.capture(player).save(data.createSection("original"));
            // Players already in a pre-1.0.1 lobby have no saved pre-game mode.
            if (fromLobby) { data.set("original.game-mode", Bukkit.getDefaultGameMode().name()); }
            validate(data, player);
            AtomicFiles.write(file(player), data.saveToString());
            return true;
        } catch (Exception e) {
            error(player, "백업", e);
            return false;
        }
    }

    /** Replace, never add. Retain the file until Paper has saved the restored player. */
    boolean restore(Player player) {
        if (!pending(player)) { return true; }
        if (player.isDead()) { return false; }
        try {
            YamlConfiguration data = read(player);
            BodySnapshot original = validate(data, player);
            player.closeInventory();
            original.restorePersonal(player, data.getBoolean("share-ender"), data.getBoolean("share-respawn"));
            player.saveData();
            Files.delete(file(player));
            return true;
        } catch (Exception e) {
            error(player, "복원", e);
            return false;
        }
    }

    private BodySnapshot validate(YamlConfiguration data, Player player) {
        if (!data.isBoolean("share-ender") || !data.isBoolean("share-respawn")
                || !data.isConfigurationSection("original")) {
            throw new IllegalArgumentException("개인 백업 내용 누락");
        }
        BodySnapshot snapshot = BodySnapshot.load(data.getConfigurationSection("original"));
        if (snapshot.inventory().length > player.getInventory().getContents().length) {
            throw new IllegalArgumentException("개인 인벤토리 크기 오류");
        }
        return snapshot;
    }

    private void error(Player player, String action, Exception e) {
        plugin.getLogger().log(Level.SEVERE, player.getName() + " 개인 물품 " + action
                + " 실패. 백업을 삭제하지 마세요. " + file(player), e);
        player.sendMessage("개인 물품 " + action + "에 실패했습니다. 관리자에게 알려 주세요.");
    }
}
