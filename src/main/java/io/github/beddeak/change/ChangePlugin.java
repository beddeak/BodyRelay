package io.github.beddeak.change;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.command.PluginCommand;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.util.logging.Level;
import java.nio.file.Files;
import java.nio.file.Path;

public final class ChangePlugin extends JavaPlugin {

    static final Component PREFIX = Component.text("[체인지] ", NamedTextColor.GOLD);

    private Settings settings;
    private Relay relay;
    private File dataFile;
    private String lastGood;

    @Override
    public void onEnable() {
        relay = null;
        lastGood = null;
        saveDefaultConfig();
        settings = Settings.load(getConfig(), getLogger());
        dataFile = new File(getDataFolder(), "data.yml");
        try {
            YamlConfiguration data = new YamlConfiguration();
            if (!Files.notExists(dataFile.toPath())) {
                lastGood = Files.readString(dataFile.toPath());
                data.loadFromString(lastGood);
            }
            Relay candidate = new Relay(this, lastGood == null ? null : data);
            if (lastGood != null && !data.contains("format") && (data.getBoolean("running") || data.contains("body"))) {
                Path archive = dataFile.toPath().resolveSibling("data-pre-1.0.1-" + java.util.UUID.randomUUID() + ".yml");
                AtomicFiles.write(archive, lastGood);
                getLogger().warning("개인 백업이 없던 버전의 진행 상태를 보관했습니다. " + archive.getFileName());
            }
            // onDisable must never serialize an incompletely loaded relay.
            relay = candidate;
        } catch (IOException | InvalidConfigurationException | RuntimeException e) {
            getLogger().log(Level.SEVERE, "릴레이를 시작하지 못했습니다. data.yml과 개인 백업을 보존합니다. 월드와 설정을 확인하세요.", e);
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        getServer().getPluginManager().registerEvents(new RelayListener(this), this);
        ChangeCommand command = new ChangeCommand(this);
        PluginCommand pluginCommand = getCommand("change");
        if (pluginCommand != null) {
            pluginCommand.setExecutor(command);
            pluginCommand.setTabCompleter(command);
        }
        for (Player player : getServer().getOnlinePlayers()) {
            relay.onJoin(player);
        }
        getServer().getScheduler().runTaskTimer(this, relay::tick, 20L, 20L);
    }

    @Override
    public void onDisable() {
        if (relay != null) {
            relay.shutdown();
        }
    }

    Settings settings() {
        return settings;
    }

    Relay relay() {
        return relay;
    }

    void reloadSettings() {
        reloadConfig();
        settings = Settings.load(getConfig(), getLogger());
        if (relay.running() && (settings.enderChest() != relay.sharing().enderChest()
                || settings.respawnPoint() != relay.sharing().respawnPoint())) {
            getLogger().info("엔더 상자와 리스폰 지점 공유 설정은 다음 게임부터 적용합니다.");
        }
        relay.timer().setInterval(settings.turnSeconds());
        relay.updateBars();
    }

    void saveSetting(String path, Object value) {
        getConfig().set(path, value);
        saveConfig();
        reloadSettings();
    }

    boolean saveState() {
        if (relay == null) { return false; }
        try {
            YamlConfiguration yaml = new YamlConfiguration();
            relay.save(yaml);
            String updated = yaml.saveToString();
            Path path = dataFile.toPath();
            if (lastGood != null && !lastGood.equals(updated)) {
                AtomicFiles.write(path.resolveSibling("data.previous.yml"), lastGood);
            }
            AtomicFiles.write(path, updated);
            lastGood = updated;
            return true;
        } catch (IOException | RuntimeException e) {
            getLogger().log(Level.SEVERE, "릴레이 상태를 저장하지 못했습니다. 저장 경로를 확인하세요. " + dataFile, e);
            return false;
        }
    }
}
