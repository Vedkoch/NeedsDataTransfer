package dev.needsdatatransfer;

import org.bukkit.Bukkit;
import org.bukkit.configuration.file.FileConfiguration;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/** Copies the per-player files that the server itself writes. */
final class VanillaDataCopier {

    private record Layout(Path data, Path stats, Path advancements) {
    }

    private final Layout layout;

    VanillaDataCopier() throws IOException {
        this.layout = findLayout();
    }

    private static Layout findLayout() throws IOException {
        // On 26.1+ a world's folder can be inside <level>/dimensions/..., so walk upwards.
        Path current = Bukkit.getWorlds().getFirst().getWorldFolder().toPath().toAbsolutePath().normalize();
        while (current != null) {
            Path players = current.resolve("players");
            if (Files.isDirectory(players.resolve("data"))) {
                return new Layout(players.resolve("data"), players.resolve("stats"), players.resolve("advancements"));
            }
            if (Files.isDirectory(current.resolve("playerdata"))) {
                return new Layout(current.resolve("playerdata"), current.resolve("stats"),
                        current.resolve("advancements"));
            }
            current = current.getParent();
        }
        throw new IOException("Could not find the player data folder of the main world.");
    }

    Path playerDataFile(PlayerRef ref) {
        return layout.data().resolve(ref.uuid() + ".dat");
    }

    void copy(PlayerRef source, PlayerRef target, UuidRewriter rewriter, FileConfiguration config,
              BackupSession backup, CopyReport report) throws IOException {
        if (config.getBoolean("copy.player-data", true)) {
            copyPlayerData(source, target, rewriter, backup);
            report.done("Inventory, ender chest, XP and other player data");
        }
        if (config.getBoolean("copy.statistics", true)) {
            copyJson(layout.stats(), source, target, rewriter, backup, "Statistics", report);
        }
        if (config.getBoolean("copy.advancements", true)) {
            copyJson(layout.advancements(), source, target, rewriter, backup, "Advancements", report);
        }
    }

    private void copyPlayerData(PlayerRef source, PlayerRef target, UuidRewriter rewriter,
                                BackupSession backup) throws IOException {
        byte[] raw;
        try (InputStream in = new GZIPInputStream(Files.newInputStream(playerDataFile(source)))) {
            raw = in.readAllBytes();
        }

        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        try (OutputStream out = new GZIPOutputStream(compressed)) {
            out.write(rewriter.nbt(raw));
        }

        Path destination = playerDataFile(target);
        backup.track(destination);
        Files.write(destination, compressed.toByteArray());

        // Remove the old fallback file so the server cannot load the target's previous data.
        Path old = layout.data().resolve(target.uuid() + ".dat_old");
        if (Files.exists(old)) {
            backup.track(old);
            Files.delete(old);
        }
    }

    private void copyJson(Path folder, PlayerRef source, PlayerRef target, UuidRewriter rewriter,
                          BackupSession backup, String label, CopyReport report) throws IOException {
        Path from = folder.resolve(source.uuid() + ".json");
        Path to = folder.resolve(target.uuid() + ".json");
        backup.track(to);

        if (Files.exists(from)) {
            Files.createDirectories(folder);
            Files.writeString(to, rewriter.text(Files.readString(from)));
            report.done(label);
        } else {
            Files.deleteIfExists(to);
            report.done(label + " (source has none, target reset)");
        }
    }
}
