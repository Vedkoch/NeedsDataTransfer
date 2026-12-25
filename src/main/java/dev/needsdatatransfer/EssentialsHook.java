package dev.needsdatatransfer;

import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;

import java.util.UUID;

/** Makes EssentialsX re-read the copied user file. Uses reflection, so there is no build dependency. */
final class EssentialsHook {

    private EssentialsHook() {
    }

    static void reload(UUID target, CopyReport report) {
        Plugin essentials = Bukkit.getPluginManager().getPlugin("Essentials");
        if (essentials == null || !essentials.isEnabled()) {
            return;
        }
        try {
            Object user = essentials.getClass().getMethod("getUser", UUID.class).invoke(essentials, target);
            if (user != null) {
                user.getClass().getMethod("reloadConfig").invoke(user);
            }
        } catch (ReflectiveOperationException | LinkageError e) {
            report.warn("Could not reload EssentialsX data. Restart the server before the target joins.");
        }
    }
}
