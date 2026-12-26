package io.github.beddeak.change;

import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.sound.Sound;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Mob;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.entity.Tameable;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.util.Vector;

import java.time.Duration;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.HashSet;
import java.util.Set;
import java.util.Random;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.logging.Level;

/** One shared body; the players in {@link TurnOrder} take turns controlling it while the rest wait in the lobby. */
final class Relay {

    private static final Title.Times COUNTDOWN_TIMES = Title.Times.times(Duration.ZERO, Duration.ofMillis(900), Duration.ofMillis(200));
    private static final Title.Times TURN_TIMES = Title.Times.times(Duration.ofMillis(100), Duration.ofMillis(2500), Duration.ofMillis(500));
    private static final Sound TICK_SOUND = Sound.sound(Key.key("block.note_block.hat"), Sound.Source.MASTER, 1f, 1.4f);
    private static final Sound TURN_SOUND = Sound.sound(Key.key("entity.enderman.teleport"), Sound.Source.MASTER, 1f, 1f);

    /** A body taken from its controller, with what was attached to it in the world. */
    private record Taken(BodySnapshot body, Entity vehicle, List<Mob> chasers, List<Player> watchers) {
        static Taken stored(BodySnapshot body) {
            return new Taken(body, null, List.of(), List.of());
        }
    }

    private final ChangePlugin plugin;
    private final Lobby lobby;
    private final TurnTimer timer;
    private final TurnOrder order = new TurnOrder();
    private final Random random = new Random();
    private final BossBar holderBar = bar();
    private final BossBar nextBar = bar();
    private final BossBar waitingBar = bar();
    private final BossBar watcherBar = bar();
    private UUID active;
    private UUID next;
    private BodySnapshot stored;
    private boolean waitingForHolder;
    private final PersonalBackups originals;
    private final Set<UUID> prepared = new HashSet<>();
    private final Set<UUID> retryExit = new HashSet<>();
    private UUID session;
    private Settings sharing;
    private boolean restarting;
    private boolean transferring;

    Relay(ChangePlugin plugin, ConfigurationSection data) throws IOException {
        this.plugin = plugin;
        this.originals = new PersonalBackups(plugin);
        this.sharing = plugin.settings();
        this.timer = new TurnTimer(plugin.settings().turnSeconds());
        if (data != null) { load(data); }
        this.lobby = Lobby.open(plugin, sharing.lobbyWorld(), data != null && !data.contains("format"));
    }

    Settings sharing() { return sharing; }

    TurnTimer timer() {
        return timer;
    }

    TurnOrder order() {
        return order;
    }

    Lobby lobby() {
        return lobby;
    }

    UUID active() {
        return active;
    }

    boolean running() {
        return timer.running();
    }

    boolean waitingForHolder() {
        return waitingForHolder;
    }

    Player holder() {
        return active == null || stored != null ? null : Bukkit.getPlayer(active);
    }

    boolean isWaiting(Player player) {
        return timer.running() && order.contains(player.getUniqueId()) && !player.getUniqueId().equals(active);
    }

    boolean eligible(Player player) {
        return !player.isDead() && plugin.settings().gameModes().contains(player.getGameMode())
                && !plugin.settings().isExcluded(player.getName());
    }

    boolean canReceive(Player player) {
        // Lobby participants use ADVENTURE even if only SURVIVAL was eligible at admission.
        return player != null && player.isOnline() && isWaiting(player) && prepared.contains(player.getUniqueId())
                && !player.isDead() && !plugin.settings().isExcluded(player.getName())
                && ((lobby.contains(player) && player.getGameMode() == GameMode.ADVENTURE)
                || plugin.settings().gameModes().contains(player.getGameMode()));
    }

    /** Protect every participant before moving or clearing the first one. */
    String start(Player first) {
        if (!retryExit.isEmpty()) { return "대기실 복귀 처리가 끝나면 다시 시도하세요."; }
        if (timer.running()) {
            return "이미 진행 중입니다. 처음부터 하려면 stop 후 다시 start 하세요.";
        }
        if (first != null && !eligible(first)) {
            return "첫 조종자의 게임 모드, 사망 여부와 참가 제외 설정을 확인하세요.";
        }
        List<UUID> players = new ArrayList<>();
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (eligible(player)) { players.add(player.getUniqueId()); }
        }
        Collections.shuffle(players, random);
        if (first != null) {
            players.remove(first.getUniqueId());
            players.addFirst(first.getUniqueId());
        }
        if (players.size() < 2) {
            return "참가자가 2명 이상 필요합니다. (지금 " + players.size() + "명)";
        }
        sharing = plugin.settings();
        session = UUID.randomUUID();
        for (UUID id : players) {
            Player player = Bukkit.getPlayer(id);
            if (player == null || !protect(player)) {
                cancelAdmission();
                return "개인 물품을 백업할 수 없어 시작하지 않았습니다. 서버 로그를 확인하세요.";
            }
        }
        order.reset(players);
        active = players.getFirst();
        Player firstPlayer = Bukkit.getPlayer(active);
        next = null;
        restarting = waitingForHolder = false;
        timer.start();
        if (!plugin.saveState()) {
            timer.stop();
            active = null;
            order.reset(List.of());
            cancelAdmission();
            return "시작 상태를 저장하지 못했습니다. 저장 경로를 확인하세요.";
        }
        for (UUID id : players) {
            if (!id.equals(active) && !sendToLobby(Bukkit.getPlayer(id))) {
                stop();
                return "대기실 이동이 취소되어 시작을 중단했습니다.";
            }
        }
        // Version 1.0.0 could keep a body after an offline stop.
        if (stored != null && !transfer(firstPlayer, Taken.stored(stored), null, true)) {
            return "저장된 몸의 이동이 취소되었습니다. 이동 제한을 확인하고 resume으로 다시 시도하세요.";
        }
        broadcast(Component.text("릴레이 시작! 첫 조종자는 " + firstPlayer.getName() + ", 한 사람당 "
                + TurnTimer.words(timer.interval()) + "씩 이어서 플레이합니다.", NamedTextColor.GREEN));
        firstPlayer.showTitle(Title.title(Component.text("내 차례!", NamedTextColor.GOLD),
                Component.text("첫 번째 조종자", NamedTextColor.YELLOW), TURN_TIMES));
        updateBars();
        return null;
    }

    private boolean protect(Player player) {
        if (!originals.protect(player, session, sharing, lobby.contains(player))) { return false; }
        prepared.add(player.getUniqueId());
        return true;
    }

    private void cancelAdmission() {
        for (UUID id : prepared) {
            Player player = Bukkit.getPlayer(id);
            if (player != null) { originals.restore(player); }
        }
        prepared.clear();
        session = null;
    }

    /** Commit the end before consuming any originals. Dead and offline players restore later. */
    boolean stop() {
        if (transferring) { return false; }
        Player last = holder();
        UUID previous = active;
        UUID planned = next;
        BodySnapshot saved = stored;
        int remaining = timer.remaining();
        timer.stop();
        active = next = null;
        stored = null;
        if (!plugin.saveState()) {
            active = previous;
            next = planned;
            stored = saved;
            timer.start();
            timer.setRemaining(remaining);
            timer.pause();
            updateBars();
            return false;
        }
        waitingForHolder = restarting = false;
        session = null;
        prepared.clear();
        for (Player player : Bukkit.getOnlinePlayers()) {
            release(player, last);
        }
        updateBars();
        return true;
    }

    boolean handOff(Player to) {
        if (transferring || !canReceive(to)) { return false; }
        Player from = holder();
        if (from != null && prepared.contains(from.getUniqueId())) {
            return transfer(to, take(from), from, false);
        }
        return stored != null && transfer(to, Taken.stored(stored), null, false);
    }

    String resume() {
        if (!timer.running() || !timer.paused()) {
            return "일시정지된 게임이 없습니다.";
        }
        if (stored != null) {
            Player previous = Bukkit.getPlayer(active);
            Player to = previous != null && !previous.isDead() && prepared.contains(active)
                    && !plugin.settings().isExcluded(previous.getName()) ? previous : nextPlayer(null);
            if (to == null) { return "몸을 이어받을 참가자가 접속해 있지 않습니다."; }
            if (!transfer(to, Taken.stored(stored), null, restarting || to.getUniqueId().equals(active))) {
                return "몸을 옮기지 못했습니다. 이동 제한과 서버 로그를 확인하세요.";
            }
        }
        if (holder() == null || !prepared.contains(active)) {
            return name(active) + " 님이 몸을 가지고 있습니다. 해당 참가자가 접속하면 재개할 수 있습니다.";
        }
        timer.resume();
        restarting = waitingForHolder = false;
        plugin.saveState();
        updateBars();
        return null;
    }

    boolean pause() {
        if (!timer.pause()) { return false; }
        plugin.saveState();
        updateBars();
        return true;
    }

    boolean setNext(Player player) {
        if (!canReceive(player)) { return false; }
        next = player.getUniqueId();
        plugin.saveState();
        updateBars();
        return true;
    }

    /** An explicit join removes an exclusion only after a successful admission. */
    boolean join(Player player) {
        if (!timer.running() || order.contains(player.getUniqueId())) { return true; }
        if (player.isDead() || !plugin.settings().gameModes().contains(player.getGameMode()) || !protect(player)) {
            return false;
        }
        UUID id = player.getUniqueId();
        order.add(id);
        if (!plugin.saveState() || !sendToLobby(player)) {
            order.remove(id);
            prepared.remove(id);
            plugin.saveState();
            release(player, holder());
            return false;
        }
        updateBars();
        return true;
    }

    String leave(UUID player) {
        if (!timer.running() || !order.contains(player)) { return null; }
        if (player.equals(active)) {
            Player to = nextPlayer(Bukkit.getPlayer(player));
            if (to == null || !handOff(to)) {
                return "몸을 넘겨받을 사람이 없어 지금 조종자를 뺄 수 없습니다.";
            }
        }
        List<UUID> before = order.players();
        UUID planned = next;
        order.remove(player);
        if (player.equals(next)) { next = null; }
        if (!plugin.saveState()) {
            order.reset(before);
            next = planned;
            return "참가 명단을 저장할 수 없어 제외하지 않았습니다.";
        }
        prepared.remove(player);
        Player online = Bukkit.getPlayer(player);
        if (online != null) { release(online, holder()); }
        updateBars();
        return null;
    }

    void reorder(List<UUID> first) {
        order.putFirst(first);
        next = null;
        plugin.saveState();
        updateBars();
    }

    void tick() {
        // Retry a cancelled exit once on the following tick. A persistent cancellation
        // keeps the original on disk so the next login can try again.
        for (UUID id : Set.copyOf(retryExit)) {
            retryExit.remove(id);
            Player player = Bukkit.getPlayer(id);
            if (player != null && (!timer.running() || !order.contains(id))) {
                release(player, holder(), false);
            }
        }
        if (timer.running()) {
            if (!timer.paused()) {
                if (timer.tick()) {
                    switchTurn();
                } else {
                    countdown();
                }
            }
            for (Player player : Bukkit.getOnlinePlayers()) {
                if (isWaiting(player) && prepared.contains(player.getUniqueId()) && !player.isDead()
                        && (!lobby.contains(player) || lobby.fellOut(player)) && !sendToLobby(player)) {
                    pause();
                }
            }
        }
        updateBars();
    }

    void onJoin(Player player) {
        if (player.isDead()) { return; }
        UUID id = player.getUniqueId();
        if (!timer.running()) {
            release(player, null);
            return;
        }
        if (!order.contains(id)) {
            // The previous game may have ended while this person was offline.
            if (!release(player, holder()) || !plugin.settings().autoJoin() || !eligible(player) || !join(player)) {
                return;
            }
            broadcast(Component.text(player.getName() + " 님이 릴레이에 참가했습니다.", NamedTextColor.GRAY));
        } else {
            if (!protect(player)) {
                pause();
                return;
            }
            if (id.equals(active)) {
                if (stored != null && !plugin.settings().isExcluded(player.getName())) {
                    transfer(player, Taken.stored(stored), null, true);
                } else if (stored == null && waitingForHolder && !restarting) {
                    waitingForHolder = false;
                    timer.resume();
                }
                return;
            }
            if (!sendToLobby(player)) {
                pause();
                return;
            }
        }
        if (!restarting && waitingForHolder && stored != null && canReceive(player)) {
            transfer(player, Taken.stored(stored), null, false);
        }
    }

    /** Keep a recoverable copy before clearing the departing controller, even if the next move fails. */
    void onQuit(Player player) {
        UUID id = player.getUniqueId();
        if (!prepared.remove(id) || !timer.running() || !id.equals(active) || stored != null) { return; }
        Taken taken = take(player);
        stored = taken.body();
        if (!plugin.saveState()) {
            stored = null;
            timer.pause();
            broadcast(Component.text("몸을 저장할 수 없어 교대를 중단했습니다. 기존 조종자의 데이터를 유지합니다.", NamedTextColor.RED));
            return;
        }
        BodySnapshot.clear(player, sharing);
        if (Bukkit.isStopping() || restarting) { return; }
        Player to = nextPlayer(player);
        if (to != null) {
            transfer(to, taken, null, false);
            return;
        }
        if (!timer.paused()) {
            timer.pause();
            waitingForHolder = true;
        }
        broadcast(Component.text("이어받을 사람이 없어 일시정지합니다. 저장된 몸은 유지됩니다.", NamedTextColor.GRAY));
    }

    void onRespawned(Player player) {
        if (!timer.running() || !order.contains(player.getUniqueId())) {
            release(player, holder());
        } else if (!prepared.contains(player.getUniqueId())) {
            onJoin(player);
        } else if (isWaiting(player)) {
            sendToLobby(player);
        } else if (stored != null) {
            transfer(player, Taken.stored(stored), null, true);
        }
    }

    void shutdown() {
        Player current = holder();
        boolean capture = timer.running() && current != null && prepared.contains(active);
        if (capture) { stored = take(current).body(); }
        if (plugin.saveState() && capture) {
            BodySnapshot.clear(current, sharing);
            current.saveData();
        }
        for (Player player : Bukkit.getOnlinePlayers()) {
            for (BossBar bar : List.of(holderBar, nextBar, waitingBar, watcherBar)) {
                player.hideBossBar(bar);
            }
        }
    }

    void deliverHidden(Component message) {
        if (message == null) {
            return;
        }
        Bukkit.getConsoleSender().sendMessage(message);
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (!isWaiting(player)) {
                player.sendMessage(message);
            }
        }
    }

    Player nextPlayer(Player leaving) {
        Predicate<UUID> available = id -> {
            Player player = Bukkit.getPlayer(id);
            return canReceive(player) && !player.equals(leaving);
        };
        if (next != null && order.contains(next) && available.test(next)) {
            return Bukkit.getPlayer(next);
        }
        UUID candidate = plugin.settings().randomOrder() ? order.random(active, available, random) : order.after(active, available);
        if (!restarting || next == null) { next = candidate; }
        return candidate == null ? null : Bukkit.getPlayer(candidate);
    }

    void save(ConfigurationSection yaml) {
        yaml.set("format", 2);
        yaml.set("running", timer.running());
        yaml.set("remaining", timer.remaining());
        yaml.set("active", active == null ? null : active.toString());
        yaml.set("next", next == null ? null : next.toString());
        yaml.set("order", order.players().stream().map(UUID::toString).toList());
        if (timer.running()) {
            yaml.set("world-id", Bukkit.getWorlds().getFirst().getUID().toString());
            yaml.set("session", session.toString());
            yaml.set("share-ender", sharing.enderChest());
            yaml.set("share-respawn", sharing.respawnPoint());
        }
        yaml.set("body-stored", stored != null);
        if (stored != null) { stored.save(yaml.createSection("body")); }
    }

    private void load(ConfigurationSection yaml) {
        boolean legacy = !yaml.contains("format");
        if ((!legacy && (yaml.getInt("format") != 2 || !yaml.isBoolean("body-stored")
                || yaml.getBoolean("body-stored") != yaml.isConfigurationSection("body")))
                || !yaml.isBoolean("running") || !yaml.isInt("remaining") || !yaml.isList("order")
                || yaml.getInt("remaining") < 1 || yaml.getInt("remaining") > TurnTimer.MAX_SECONDS
                || (yaml.contains("body") && !yaml.isConfigurationSection("body"))) {
            throw new IllegalArgumentException("저장된 릴레이 형식이나 타이머가 잘못되었습니다.");
        }
        for (Object value : yaml.getList("order", List.of())) {
            if (!(value instanceof String id) || !order.add(UUID.fromString(id))) {
                throw new IllegalArgumentException("참가자 명단을 확인하세요.");
            }
        }
        if (yaml.contains("body")) {
            stored = BodySnapshot.load(yaml.getConfigurationSection("body"));
        }
        if (!yaml.getBoolean("running")) {
            if (yaml.contains("active") || yaml.contains("next")) {
                throw new IllegalArgumentException("종료된 릴레이에 조종자가 남아 있습니다.");
            }
            return;
        }
        if (!legacy && !Bukkit.getWorlds().getFirst().getUID().toString().equals(yaml.getString("world-id"))) {
            throw new IllegalArgumentException("저장된 진행 상황과 기본 월드가 다릅니다.");
        }
        active = UUID.fromString(yaml.getString("active", ""));
        next = yaml.contains("next") ? UUID.fromString(yaml.getString("next", "")) : null;
        if (!order.contains(active) || (next != null && (!order.contains(next) || next.equals(active)))) {
            throw new IllegalArgumentException("조종자와 참가자 명단이 일치하지 않습니다.");
        }
        if (!legacy && (!yaml.isBoolean("share-ender") || !yaml.isBoolean("share-respawn"))) {
            throw new IllegalArgumentException("몸 공유 설정이 누락되었습니다.");
        }
        session = legacy ? UUID.randomUUID() : UUID.fromString(yaml.getString("session", ""));
        sharing = legacy ? plugin.settings() : plugin.settings().withSharing(
                yaml.getBoolean("share-ender"), yaml.getBoolean("share-respawn"));
        timer.start();
        timer.setRemaining(yaml.getInt("remaining"));
        timer.pause();
        restarting = true;
        plugin.getLogger().info("릴레이를 일시정지 상태로 불러왔습니다. 모두 접속하면 /change resume 으로 이어서 하세요.");
    }

    private void switchTurn() {
        Player to = nextPlayer(null);
        if (to == null) {
            broadcast(Component.text("교대할 사람이 없어 " + name(active) + " 님이 계속합니다.", NamedTextColor.GRAY));
        } else if (!handOff(to)) {
            pause();
        }
    }

    /** Capture without clearing. The source stays authoritative until both moves succeed. */
    private Taken take(Player holder) {
        holder.closeInventory();
        if (holder.isSleeping()) { holder.wakeup(false); }
        boolean dead = holder.isDead();
        BodySnapshot body = dead ? BodySnapshot.afterDeath(holder) : BodySnapshot.capture(holder);
        Entity vehicle = dead ? null : holder.getVehicle();
        List<Mob> chasers = new ArrayList<>();
        if (!dead) {
            for (Entity entity : holder.getNearbyEntities(64, 32, 64)) {
                if (entity instanceof Mob mob && holder.equals(mob.getTarget())) { chasers.add(mob); }
            }
        }
        List<Player> watchers = new ArrayList<>();
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (player.getGameMode() == GameMode.SPECTATOR && holder.equals(player.getSpectatorTarget())) {
                watchers.add(player);
            }
        }
        return new Taken(body, vehicle, chasers, watchers);
    }

    private static boolean at(Player player, Location location) {
        return player.getWorld().equals(location.getWorld()) && player.getLocation().distanceSquared(location) < 0.01;
    }

    private static boolean move(Player player, Location destination) {
        if (player.isInsideVehicle()) { player.leaveVehicle(); }
        return player.teleport(destination.clone(), PlayerTeleportEvent.TeleportCause.PLUGIN) && at(player, destination);
    }

    private boolean transfer(Player to, Taken taken, Player from, boolean keepTime) {
        if (transferring || to.isDead() || !prepared.contains(to.getUniqueId())) { return false; }
        UUID previous = active;
        UUID planned = next;
        BodySnapshot saved = stored;
        int remaining = timer.remaining();
        to.closeInventory();
        BodySnapshot before = BodySnapshot.capture(to);
        transferring = true;
        boolean changed = false;
        try {
            if (!move(to, taken.body().location())) {
                throw new IllegalStateException("다음 조종자의 이동이 취소되거나 목적지가 바뀌었습니다.");
            }
            if (from != null && !from.isDead() && !move(from, lobby.spawn())) {
                throw new IllegalStateException("기존 조종자의 대기실 이동이 취소되었습니다.");
            }
            changed = true;
            taken.body().applyState(to, sharing);
            if (from != null) { emptyForLobby(from); }
            stored = null;
            active = to.getUniqueId();
            if (!active.equals(previous)) { next = null; }
            if (!keepTime) { timer.restartCycle(); }
            to.saveData();
            if (from != null) { from.saveData(); }
            if (!plugin.saveState()) { throw new IllegalStateException("교대 상태 저장 실패"); }
        } catch (RuntimeException e) {
            active = previous;
            next = planned;
            stored = saved;
            timer.setRemaining(remaining);
            waitingForHolder = false;
            timer.pause();
            rollback(to, before, changed);
            if (from != null) {
                rollback(from, taken.body(), changed);
                if (taken.vehicle() != null && taken.vehicle().isValid() && !from.isInsideVehicle()) {
                    taken.vehicle().addPassenger(from);
                }
            }
            plugin.getLogger().log(Level.WARNING, "교대 취소. 기존 조종권을 유지합니다. " + e.getMessage(), e);
            plugin.saveState();
            broadcast(Component.text("교대하지 못해 일시정지했습니다. 이동 제한을 확인하고 다시 시도하세요.", NamedTextColor.RED));
            updateBars();
            return false;
        } finally {
            transferring = false;
        }
        if (waitingForHolder && !restarting) { timer.resume(); }
        waitingForHolder = false;
        try {
            follow(to, taken, previous);
        } catch (RuntimeException e) {
            plugin.getLogger().log(Level.WARNING, "교대 후 탈것, 관전자 또는 소유자 갱신 실패", e);
        }
        if (active.equals(previous)) {
            to.sendMessage(ChangePlugin.PREFIX.append(Component.text("아직 내 차례입니다. 이어서 플레이하세요.", NamedTextColor.GOLD)));
        } else {
            to.showTitle(Title.title(Component.text("내 차례!", NamedTextColor.GOLD),
                    Component.text("그대로 이어서 플레이하세요", NamedTextColor.YELLOW), TURN_TIMES));
            to.playSound(TURN_SOUND, Sound.Emitter.self());
            if (from != null && from.isOnline()) {
                from.showTitle(Title.title(Component.text("교대!", NamedTextColor.AQUA),
                        Component.text("대기실에서 다음 차례를 기다리세요", NamedTextColor.GRAY), TURN_TIMES));
            }
            broadcast(Component.text(name(previous) + " ➜ " + to.getName() + " 교대", NamedTextColor.YELLOW));
        }
        updateBars();
        return true;
    }

    private void rollback(Player player, BodySnapshot before, boolean changed) {
        try {
            if (!player.isDead() && !at(player, before.location()) && !move(player, before.location())) {
                plugin.getLogger().severe(player.getName() + " 님의 원래 위치로 복귀가 취소되었습니다.");
            }
            if (changed) {
                if (player.isDead()) {
                    before.restoreKept(player, sharing);
                } else {
                    before.applyState(player, sharing);
                }
                player.saveData();
            }
        } catch (RuntimeException e) {
            plugin.getLogger().log(Level.SEVERE, player.getName() + " 님의 교대 취소 처리 실패. 개인 백업을 보존합니다.", e);
        }
    }

    private void follow(Player to, Taken taken, UUID previous) {
        if (taken.vehicle() != null && taken.vehicle().isValid()) {
            taken.vehicle().addPassenger(to);
        }
        for (Mob mob : taken.chasers()) {
            if (mob.isValid()) { mob.setTarget(to); }
        }
        for (Player watcher : taken.watchers()) {
            if (watcher.isOnline() && watcher.getGameMode() == GameMode.SPECTATOR) {
                watcher.setSpectatorTarget(to);
            }
        }
        if (previous != null && !previous.equals(to.getUniqueId())) {
            transferOwnership(previous, to);
        }
    }

    /** Pets and projectiles of the previous controller follow the body, so a landing ender pearl cannot pull them back. */
    private static void transferOwnership(UUID previous, Player to) {
        for (World world : Bukkit.getWorlds()) {
            for (Tameable pet : world.getEntitiesByClass(Tameable.class)) {
                if (previous.equals(pet.getOwnerUniqueId())) {
                    pet.setOwner(to);
                }
            }
            for (Projectile projectile : world.getEntitiesByClass(Projectile.class)) {
                if (projectile.getShooter() instanceof Player shooter && shooter.getUniqueId().equals(previous)) {
                    projectile.setShooter(to);
                }
            }
        }
    }

    private boolean sendToLobby(Player player) {
        if (player == null || player.isDead() || !prepared.contains(player.getUniqueId())) { return false; }
        player.closeInventory();
        Location previous = player.getLocation();
        try {
            if (!move(player, lobby.spawn())) { return false; }
            emptyForLobby(player);
            return true;
        } catch (RuntimeException e) {
            plugin.getLogger().log(Level.WARNING, "대기실 입장 처리 실패", e);
            if (!at(player, previous)) { move(player, previous); }
            return false;
        }
    }

    private void emptyForLobby(Player player) {
        if (!player.isDead()) {
            player.setGameMode(GameMode.ADVENTURE);
            if (player.getGameMode() != GameMode.ADVENTURE) {
                throw new IllegalStateException("대기실 게임 모드 변경이 취소되었습니다.");
            }
            player.setVelocity(new Vector());
            player.setFallDistance(0f);
        }
        BodySnapshot.clear(player, sharing);
    }

    private boolean release(Player player, Player holder) {
        return release(player, holder, true);
    }

    private boolean release(Player player, Player holder, boolean retry) {
        retryExit.remove(player.getUniqueId());
        if (player.isDead()) { return false; }
        if (lobby.contains(player)) {
            Location target = holder != null && !holder.isDead() && !lobby.contains(holder)
                    ? holder.getLocation() : Bukkit.getWorlds().getFirst().getSpawnLocation();
            if (!move(player, target)) {
                if (retry) {
                    retryExit.add(player.getUniqueId());
                } else {
                    player.sendMessage("대기실에서 나갈 수 없습니다. 이동 제한을 해제하고 재접속해 주세요.");
                }
                return false;
            }
            if (!originals.pending(player)) { player.setGameMode(Bukkit.getDefaultGameMode()); }
        }
        return originals.restore(player);
    }

    private void countdown() {
        int remaining = timer.remaining();
        if (remaining > plugin.settings().countdownSeconds()) {
            return;
        }
        Player holder = holder();
        Player upcoming = nextPlayer(null);
        if (holder != null) {
            holder.showTitle(Title.title(Component.text(remaining, NamedTextColor.RED),
                    Component.text("곧 교대!", NamedTextColor.YELLOW), COUNTDOWN_TIMES));
            holder.playSound(TICK_SOUND, Sound.Emitter.self());
        }
        if (upcoming != null) {
            upcoming.showTitle(Title.title(Component.text(remaining, NamedTextColor.RED),
                    Component.text("곧 내 차례!", NamedTextColor.YELLOW), COUNTDOWN_TIMES));
            upcoming.playSound(TICK_SOUND, Sound.Emitter.self());
        }
    }

    void updateBars() {
        boolean visible = timer.running() && plugin.settings().bossBar();
        Player holder = holder();
        Player upcoming = visible ? nextPlayer(null) : null;
        if (visible) {
            int remaining = timer.remaining();
            String state = waitingForHolder ? "조종할 사람을 기다리는 중" : timer.paused() ? "일시정지" : TurnTimer.clock(remaining);
            String nextName = upcoming == null ? "없음" : upcoming.getName();
            holderBar.name(Component.text("조종 중 · " + (timer.paused() ? state : "교대까지 " + state), NamedTextColor.WHITE));
            nextBar.name(Component.text("다음 차례는 나! · " + state, NamedTextColor.WHITE));
            waitingBar.name(Component.text("대기 중 · 다음 차례 " + nextName + " · " + state, NamedTextColor.WHITE));
            watcherBar.name(Component.text("조종 " + (active == null ? "없음" : name(active)) + " · 다음 " + nextName + " · " + state, NamedTextColor.WHITE));
            BossBar.Color color = timer.paused() ? BossBar.Color.WHITE
                    : remaining <= Math.max(plugin.settings().countdownSeconds(), 1) ? BossBar.Color.RED
                    : remaining <= 10 ? BossBar.Color.YELLOW : BossBar.Color.GREEN;
            float progress = Math.clamp((float) remaining / timer.interval(), 0f, 1f);
            for (BossBar bar : List.of(holderBar, nextBar, waitingBar, watcherBar)) {
                bar.color(color);
                bar.progress(progress);
            }
        }
        for (Player player : Bukkit.getOnlinePlayers()) {
            BossBar wanted = !visible ? null
                    : player.equals(holder) ? holderBar
                    : player.equals(upcoming) ? nextBar
                    : order.contains(player.getUniqueId()) ? waitingBar : watcherBar;
            for (BossBar bar : List.of(holderBar, nextBar, waitingBar, watcherBar)) {
                if (bar == wanted) {
                    player.showBossBar(bar);
                } else {
                    player.hideBossBar(bar);
                }
            }
        }
    }

    static String name(UUID id) {
        if (id == null) {
            return "없음";
        }
        Player online = Bukkit.getPlayer(id);
        if (online != null) {
            return online.getName();
        }
        String name = Bukkit.getOfflinePlayer(id).getName();
        return name == null ? id.toString().substring(0, 8) : name;
    }

    static void broadcast(Component message) {
        Bukkit.getServer().sendMessage(ChangePlugin.PREFIX.append(message));
    }

    private static BossBar bar() {
        return BossBar.bossBar(Component.empty(), 1f, BossBar.Color.GREEN, BossBar.Overlay.PROGRESS);
    }
}
