package io.ellan.seasonsync;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.Properties;
import net.momirealms.customcrops.api.BukkitCustomCropsPlugin;
import net.momirealms.customcrops.api.core.world.Season;
import net.momirealms.customcrops.api.integration.SeasonProvider;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.plugin.java.JavaPlugin;

public final class SeasonSyncPlugin extends JavaPlugin implements SeasonProvider {
    private static final long TICKS_PER_DAY = 24_000L;
    private Path stateFile;
    private String serverId;
    private String authoritativeServer;
    private String authoritativeWorld;
    private int seasonDurationDays;
    private volatile Season currentSeason;
    private volatile long currentCycle;
    private boolean passive;
    private String providerMode;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        serverId = getConfig().getString("server-id", "spawn");
        authoritativeServer = getConfig().getString("authoritative-server", "spawn");
        authoritativeWorld = getConfig().getString("authoritative-world", "world");
        seasonDurationDays = Math.max(1, getConfig().getInt("season-duration-days", 216));
        stateFile = getServer().getWorldContainer().toPath().resolve(
                getConfig().getString("shared-state-file", "../shared/season-sync.properties")).normalize();
        currentSeason = configuredInitialSeason();
        providerMode = getConfig().getString("provider-mode", "auto");
        if (!shouldRegisterProvider()) {
            passive = true;
            getLogger().info("SeasonSync 进入待命模式：季节来源由 EllanSeasons 提供，本插件不再注册 SeasonProvider。");
            return;
        }
        initializeState();
        BukkitCustomCropsPlugin.getInstance().getIntegrationManager().registerSeasonProvider(this);
        long interval = Math.max(5, getConfig().getInt("refresh-seconds", 30)) * 20L;
        Bukkit.getScheduler().runTaskTimer(this, this::refreshState, interval, interval);
        getLogger().info("SeasonSync enabled; authority=" + authoritativeServer + "/" + authoritativeWorld
                + ", state=" + stateFile + ", season=" + currentSeason);
    }

    private boolean shouldRegisterProvider() {
        if (providerMode != null && providerMode.equalsIgnoreCase("always")) {
            return true;
        }
        if (providerMode != null && providerMode.equalsIgnoreCase("never")) {
            return false;
        }
        return !Bukkit.getPluginManager().isPluginEnabled("EllanSeasons");
    }

    @Override
    public String identifier() {
        return "season-sync";
    }

    @Override
    public Season getSeason(World world) {
        return currentSeason;
    }

    private void initializeState() {
        SharedState state = readState();
        if (state != null) {
            currentSeason = state.season();
            currentCycle = state.cycle();
            return;
        }
        if (!isAuthority()) {
            getLogger().warning("Shared season state is unavailable; using " + currentSeason + " until authority initializes it.");
            return;
        }
        World world = Bukkit.getWorld(authoritativeWorld);
        if (world == null) {
            throw new IllegalStateException("Authoritative world is not loaded: " + authoritativeWorld);
        }
        currentSeason = BukkitCustomCropsPlugin.getInstance().getWorldManager().getSeason(world);
        currentCycle = cycleFor(world);
        writeState(new SharedState(currentSeason, currentCycle));
    }

    private void refreshState() {
        if (!isAuthority()) {
            SharedState state = readState();
            if (state != null) {
                currentSeason = state.season();
                currentCycle = state.cycle();
            }
            return;
        }
        World world = Bukkit.getWorld(authoritativeWorld);
        if (world == null) {
            getLogger().warning("Authoritative world is not loaded: " + authoritativeWorld);
            return;
        }
        long nextCycle = cycleFor(world);
        if (nextCycle != currentCycle) {
            if (nextCycle > currentCycle) {
                for (long index = 0; index < (nextCycle - currentCycle) % 4; index++) {
                    currentSeason = nextSeason(currentSeason);
                }
            }
            currentCycle = nextCycle;
            writeState(new SharedState(currentSeason, currentCycle));
        }
    }

    private boolean isAuthority() {
        return serverId.equalsIgnoreCase(authoritativeServer);
    }

    private long cycleFor(World world) {
        return Math.floorDiv(world.getFullTime(), TICKS_PER_DAY * seasonDurationDays);
    }

    private Season configuredInitialSeason() {
        return parseSeason(getConfig().getString("initial-season", "SPRING"), Season.SPRING);
    }

    private Season nextSeason(Season season) {
        return switch (season) {
            case SPRING -> Season.SUMMER;
            case SUMMER -> Season.AUTUMN;
            case AUTUMN -> Season.WINTER;
            case WINTER, DISABLE -> Season.SPRING;
        };
    }

    private SharedState readState() {
        if (!Files.isRegularFile(stateFile)) {
            return null;
        }
        Properties properties = new Properties();
        try (InputStream input = Files.newInputStream(stateFile)) {
            properties.load(input);
            return new SharedState(
                    parseSeason(properties.getProperty("season"), configuredInitialSeason()),
                    Long.parseLong(properties.getProperty("cycle", "0")));
        } catch (Exception exception) {
            getLogger().warning("Could not read shared season state: " + exception.getMessage());
            return null;
        }
    }

    private void writeState(SharedState state) {
        Properties properties = new Properties();
        properties.setProperty("season", state.season().name());
        properties.setProperty("cycle", Long.toString(state.cycle()));
        try {
            Files.createDirectories(stateFile.getParent());
            Path temporary = stateFile.resolveSibling(stateFile.getFileName() + ".tmp");
            try (OutputStream output = Files.newOutputStream(temporary)) {
                properties.store(output, "SeasonSync shared state");
            }
            try {
                Files.move(temporary, stateFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException exception) {
                Files.move(temporary, stateFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception exception) {
            throw new IllegalStateException("Could not write shared season state", exception);
        }
    }

    private Season parseSeason(String value, Season fallback) {
        try {
            return value == null ? fallback : Season.valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException exception) {
            return fallback;
        }
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] arguments) {
        if (passive) {
            sender.sendMessage("季节来源由 EllanSeasons 提供，请使用 /season 查看当前季节。");
            return true;
        }
        if (!sender.hasPermission("seasonsync.admin")) {
            sender.sendMessage("You do not have permission to manage the shared season.");
            return true;
        }
        if (arguments.length == 0 || arguments[0].equalsIgnoreCase("get")) {
            sender.sendMessage("Shared season: " + currentSeason + " (cycle " + currentCycle + ")");
            return true;
        }
        if (!arguments[0].equalsIgnoreCase("set") || arguments.length != 2) {
            sender.sendMessage("Usage: /" + label + " [get|set <spring|summer|autumn|winter|disable>]");
            return true;
        }
        if (!isAuthority()) {
            sender.sendMessage("Only " + authoritativeServer + " may set the shared season.");
            return true;
        }
        Season requested = parseSeason(arguments[1], null);
        World world = Bukkit.getWorld(authoritativeWorld);
        if (requested == null || world == null) {
            sender.sendMessage(requested == null ? "Unknown season." : "Authoritative world is not loaded.");
            return true;
        }
        currentSeason = requested;
        currentCycle = cycleFor(world);
        writeState(new SharedState(currentSeason, currentCycle));
        sender.sendMessage("Shared season set to " + currentSeason + ".");
        return true;
    }

    private record SharedState(Season season, long cycle) {
    }
}
