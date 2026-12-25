package dev.needsdatatransfer;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;

final class CopyService implements Listener {

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss-SSS");

    private final NeedsDataTransferPlugin plugin;
    /** Accounts that may not join right now. Read from the login thread. */
    private final Set<UUID> locked = ConcurrentHashMap.newKeySet();
    private boolean running;

    CopyService(NeedsDataTransferPlugin plugin) {
        this.plugin = plugin;
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPreLogin(AsyncPlayerPreLoginEvent event) {
        if (locked.contains(event.getUniqueId())) {
            event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER,
                    Component.text("Your player data is being copied. Try again in a few seconds."));
        }
    }

    void start(CommandSender sender, PlayerRef source, PlayerRef target) {
        if (running) {
            send(sender, "Another copy is already running.", NamedTextColor.RED);
            return;
        }
        running = true;
        locked.add(source.uuid());
        locked.add(target.uuid());

        long delay = Math.max(20, plugin.getConfig().getLong("save-delay-ticks", 100));
        send(sender, "Copy starts in " + (delay / 20.0) + " seconds...", NamedTextColor.GRAY);

        try {
            // Kicking makes the server and other plugins save the latest data.
            kick(source);
            kick(target);
            Bukkit.getScheduler().runTaskLater(plugin, () -> {
                try {
                    run(sender, source, target);
                } finally {
                    finish(source, target);
                }
            }, delay);
        } catch (RuntimeException e) {
            finish(source, target);
            throw e;
        }
    }

    private void finish(PlayerRef source, PlayerRef target) {
        locked.remove(source.uuid());
        locked.remove(target.uuid());
        running = false;
    }

    private void kick(PlayerRef ref) {
        Player player = Bukkit.getPlayer(ref.uuid());
        if (player == null) {
            return;
        }
        player.closeInventory();
        // A mount saved with the player would be duplicated by the copy.
        player.leaveVehicle();
        player.kick(Component.text("An operator is copying player data. You can rejoin shortly."));
    }

    private void run(CommandSender sender, PlayerRef source, PlayerRef target) {
        if (Bukkit.getPlayer(source.uuid()) != null || Bukkit.getPlayer(target.uuid()) != null) {
            send(sender, "A player is still online. Nothing was changed.", NamedTextColor.RED);
            return;
        }

        FileConfiguration config = plugin.getConfig();
        CopyReport report = new CopyReport();
        StringBuilder oldValues = new StringBuilder();
        UuidRewriter rewriter = new UuidRewriter(source, target);
        BackupSession backup = null;

        PluginDataCopier pluginData = null;

        // Stage 1: files. Any failure here rolls everything back.
        try {
            VanillaDataCopier vanilla = new VanillaDataCopier();
            if (config.getBoolean("copy.player-data", true) && !Files.isRegularFile(vanilla.playerDataFile(source))) {
                send(sender, "No saved player data found for " + source.name() + ". Nothing was changed.",
                        NamedTextColor.RED);
                return;
            }

            Path serverRoot = Path.of("").toAbsolutePath();
            Path folder = plugin.getDataFolder().toPath().resolve("backups")
                    .resolve(LocalDateTime.now().format(STAMP) + "_" + source.uuid() + "_to_" + target.uuid());
            backup = new BackupSession(serverRoot, folder);

            vanilla.copy(source, target, rewriter, config, backup, report);

            if (config.getBoolean("copy.plugin-files", true)) {
                Path pluginsFolder = plugin.getDataFolder().getAbsoluteFile().getParentFile().toPath();
                pluginData = new PluginDataCopier(pluginsFolder, plugin.getDataFolder().toPath(), source, target,
                        rewriter, config, backup, report);
                pluginData.copy();
            }
        } catch (IOException | RuntimeException e) {
            plugin.getLogger().log(Level.SEVERE, "Copy failed", e);
            if (backup != null) {
                backup.rollback(report);
            }
            send(sender, "Copy failed, file changes were rolled back: " + e.getMessage(), NamedTextColor.RED);
            report.warnings.forEach(line -> send(sender, line, NamedTextColor.RED));
            return;
        }

        // Stage 2: live data. A failure in one step does not undo the others.
        if (config.getBoolean("copy.plugin-files", true)) {
            step("EssentialsX reload", report, () -> EssentialsHook.reload(target.uuid(), report));
        }
        if (config.getBoolean("copy.scoreboard", true)) {
            step("Scoreboard", report, () -> ScoreboardCopier.copy(source, target, report, oldValues));
        }
        if (config.getBoolean("copy.vault-economy", true) && Bukkit.getPluginManager().isPluginEnabled("Vault")) {
            step("Vault economy", report, () -> VaultHook.copyBalance(source, target, report, oldValues));
        }
        // Runs after Vault, so an economy plugin never adds money on top of a copied row.
        if (config.getBoolean("copy.databases", true)) {
            DatabaseCopier databases = new DatabaseCopier(source, target, rewriter, config, backup.folder(), report);
            PluginDataCopier scanned = pluginData;
            if (scanned != null) {
                scanned.sqliteDatabases().forEach(file -> step("Database " + scanned.relative(file), report,
                        () -> databases.copySqlite(file, scanned.relative(file))));
            }
            step("MySQL", report, databases::copyMysql);
        }
        step("After-copy commands", report, () -> runCommands(config, source, target, report));

        writeReport(backup, source, target, report, oldValues);

        send(sender, "[Need's DataTransfer] Copied " + source.name() + " to " + target.name() + ":", NamedTextColor.GREEN);
        report.done.stream().limit(15).forEach(line -> send(sender, " + " + line, NamedTextColor.GREEN));
        if (report.done.size() > 15) {
            send(sender, " + " + (report.done.size() - 15) + " more", NamedTextColor.GREEN);
        }
        report.warnings.stream().limit(8).forEach(line -> send(sender, " ! " + line, NamedTextColor.YELLOW));
        send(sender, "Backup and full report: " + backup.folder(), NamedTextColor.GRAY);
        send(sender, "Restart the server now so plugins load the copied data. "
                + "Check it before the target plays.", NamedTextColor.YELLOW);
    }

    private void step(String name, CopyReport report, Runnable action) {
        try {
            action.run();
        } catch (RuntimeException | LinkageError e) {
            plugin.getLogger().log(Level.WARNING, name + " failed", e);
            report.warn(name + " failed: " + e.getMessage());
        }
    }

    private void runCommands(FileConfiguration config, PlayerRef source, PlayerRef target, CopyReport report) {
        List<Map<?, ?>> entries = config.getMapList("after-copy-commands");
        for (Map<?, ?> entry : entries) {
            Object raw = entry.get("command");
            if (raw == null) {
                continue;
            }
            Object requires = entry.get("requires");
            if (requires != null && !Bukkit.getPluginManager().isPluginEnabled(requires.toString())) {
                continue;
            }
            String command = raw.toString()
                    .replace("{source_uuid}", source.uuid().toString())
                    .replace("{target_uuid}", target.uuid().toString())
                    .replace("{source}", source.name())
                    .replace("{target}", target.name());
            if (Bukkit.dispatchCommand(Bukkit.getConsoleSender(), command)) {
                report.done("Ran command: " + command);
            } else {
                report.warn("Unknown command: " + command);
            }
        }
    }

    private void writeReport(BackupSession backup, PlayerRef source, PlayerRef target, CopyReport report,
                             StringBuilder oldValues) {
        String newline = System.lineSeparator();
        String text = "From: " + source.name() + " " + source.uuid() + newline
                + "To:   " + target.name() + " " + target.uuid() + newline + newline
                + "COPIED" + newline + String.join(newline, report.done) + newline + newline
                + "WARNINGS" + newline + String.join(newline, report.warnings) + newline + newline
                + "CHANGED FILES" + newline + backup.manifest() + newline
                + "OLD TARGET VALUES" + newline + oldValues;
        try {
            Files.writeString(backup.folder().resolve("report.txt"), text);
        } catch (IOException e) {
            plugin.getLogger().log(Level.WARNING, "Could not write the report", e);
        }
    }

    /** Also logs to console, because the sender may be one of the kicked players. */
    private void send(CommandSender sender, String message, NamedTextColor color) {
        if (sender instanceof ConsoleCommandSender) {
            sender.sendMessage(Component.text(message, color));
            return;
        }
        plugin.getLogger().info(message);
        if (sender instanceof Player player && player.isOnline()) {
            player.sendMessage(Component.text(message, color));
        }
    }
}
