package dev.needsdatatransfer;

import org.bukkit.command.PluginCommand;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.Objects;

public final class NeedsDataTransferPlugin extends JavaPlugin {

    @Override
    public void onEnable() {
        saveDefaultConfig();

        CopyService service = new CopyService(this);
        CopyCommand handler = new CopyCommand(this, service);

        PluginCommand command = Objects.requireNonNull(getCommand("datatransfer"), "datatransfer missing from plugin.yml");
        command.setExecutor(handler);
        command.setTabCompleter(handler);

        getServer().getPluginManager().registerEvents(service, this);
    }
}
