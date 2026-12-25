package dev.needsdatatransfer;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

final class CopyCommand implements TabExecutor {

    private record Pending(PlayerRef source, PlayerRef target, long expiresAt) {
    }

    private static final UUID CONSOLE_KEY = new UUID(0L, 0L);

    private final NeedsDataTransferPlugin plugin;
    private final CopyService service;
    private final Map<UUID, Pending> pending = new HashMap<>();

    CopyCommand(NeedsDataTransferPlugin plugin, CopyService service) {
        this.plugin = plugin;
        this.service = service;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        // Only the console and real operators, even if the permission is given to others.
        boolean allowed = sender instanceof ConsoleCommandSender || (sender instanceof Player && sender.isOp());
        if (!allowed) {
            error(sender, "Only server operators can use this command.");
            return true;
        }

        UUID key = sender instanceof Player player ? player.getUniqueId() : CONSOLE_KEY;

        if (args.length == 1) {
            switch (args[0].toLowerCase(Locale.ROOT)) {
                case "confirm" -> confirm(sender, key);
                case "cancel" -> {
                    boolean removed = pending.remove(key) != null;
                    info(sender, removed ? "Cancelled." : "Nothing to cancel.");
                }
                case "reload" -> {
                    plugin.reloadConfig();
                    info(sender, "Config reloaded.");
                }
                default -> usage(sender, label);
            }
            return true;
        }

        if (args.length != 2) {
            usage(sender, label);
            return true;
        }

        PlayerRef source = resolve(args[0]);
        PlayerRef target = resolve(args[1]);
        if (source == null || target == null) {
            error(sender, "Unknown player: " + (source == null ? args[0] : args[1])
                    + ". Both accounts must have joined this server at least once.");
            return true;
        }
        if (source.uuid().equals(target.uuid())) {
            error(sender, "Source and target are the same account.");
            return true;
        }

        long timeout = Math.max(5, plugin.getConfig().getLong("confirm-timeout-seconds", 30));
        pending.put(key, new Pending(source, target, System.currentTimeMillis() + timeout * 1000L));

        sender.sendMessage(Component.text("[Need's DataTransfer]", NamedTextColor.AQUA));
        sender.sendMessage(Component.text("Copy " + source.name() + " (" + source.uuid() + ")", NamedTextColor.YELLOW));
        sender.sendMessage(Component.text("  to " + target.name() + " (" + target.uuid() + ")", NamedTextColor.YELLOW));
        sender.sendMessage(Component.text(
                "This OVERWRITES the data of " + target.name() + ". Both players will be kicked. "
                        + "The source keeps its data, so items and money will exist twice.", NamedTextColor.RED));
        info(sender, "Type /" + label + " confirm within " + timeout + " seconds.");
        return true;
    }

    private void confirm(CommandSender sender, UUID key) {
        Pending request = pending.remove(key);
        if (request == null || System.currentTimeMillis() > request.expiresAt()) {
            error(sender, "No pending copy, or it expired.");
            return;
        }
        service.start(sender, request.source(), request.target());
    }

    /** Accepts an online name, a cached offline name or a UUID. Never does a web lookup. */
    private PlayerRef resolve(String input) {
        Player online = Bukkit.getPlayerExact(input);
        if (online != null) {
            return new PlayerRef(online.getUniqueId(), online.getName());
        }

        OfflinePlayer offline = null;
        if (input.length() == 36) {
            try {
                offline = Bukkit.getOfflinePlayer(UUID.fromString(input));
            } catch (IllegalArgumentException ignored) {
                return null;
            }
        } else {
            offline = Bukkit.getOfflinePlayerIfCached(input);
        }

        if (offline == null || offline.getName() == null || !(offline.hasPlayedBefore() || offline.isOnline())) {
            return null;
        }
        return new PlayerRef(offline.getUniqueId(), offline.getName());
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String label, String[] args) {
        List<String> options = new ArrayList<>();
        if (args.length == 1) {
            options.add("confirm");
            options.add("cancel");
            options.add("reload");
        }
        if (args.length <= 2) {
            Bukkit.getOnlinePlayers().forEach(player -> options.add(player.getName()));
        }
        String typed = args[args.length - 1].toLowerCase(Locale.ROOT);
        options.removeIf(option -> !option.toLowerCase(Locale.ROOT).startsWith(typed));
        return options;
    }

    private void usage(CommandSender sender, String label) {
        info(sender, "Need's DataTransfer");
        info(sender, "/" + label + " <from> <to>  - copy player data (name or UUID)");
        info(sender, "/" + label + " confirm | cancel | reload");
    }

    private void info(CommandSender sender, String message) {
        sender.sendMessage(Component.text(message, NamedTextColor.GRAY));
    }

    private void error(CommandSender sender, String message) {
        sender.sendMessage(Component.text(message, NamedTextColor.RED));
    }
}
