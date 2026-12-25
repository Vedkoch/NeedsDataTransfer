package dev.needsdatatransfer;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Finds data of the source player in the folders of other plugins:
 * 1) files or folders named after the player's UUID (or name)
 * 2) UUID keys inside shared YAML / JSON files
 */
final class PluginDataCopier {

    private static final Set<String> TEXT_TYPES =
            Set.of("yml", "yaml", "json", "txt", "properties", "conf", "toml");
    private static final Set<String> NAME_TYPES = Set.of("yml", "yaml", "json");
    private static final Set<String> RESERVED_NAMES =
            Set.of("config", "messages", "message", "lang", "language", "settings", "data", "database", "plugin");
    private static final Pattern LAST_ACCOUNT_NAME = Pattern.compile("(?m)^last-account-name:[^\\r\\n]*");
    /** Stops YamlConfiguration from splitting keys that contain dots. */
    private static final char YAML_SEPARATOR = '\u001F';

    private final Path pluginsFolder;
    private final Path ownFolder;
    private final PlayerRef source;
    private final PlayerRef target;
    private final UuidRewriter rewriter;
    private final BackupSession backup;
    private final CopyReport report;

    private final Set<String> excluded;
    private final Set<String> excludedSub;
    private final int maxDepth;
    private final boolean matchNames;
    private final boolean sharedFiles;
    private final long maxSharedBytes;

    private final List<Path> matches = new ArrayList<>();
    private final List<Path> shared = new ArrayList<>();
    private final List<Path> sqlite = new ArrayList<>();
    private final Set<String> unsupported = new java.util.TreeSet<>();
    private final Set<String> nameParents;

    PluginDataCopier(Path pluginsFolder, Path ownFolder, PlayerRef source, PlayerRef target,
                     UuidRewriter rewriter, FileConfiguration config, BackupSession backup, CopyReport report) {
        this.pluginsFolder = pluginsFolder.toAbsolutePath().normalize();
        this.ownFolder = ownFolder.toAbsolutePath().normalize();
        this.source = source;
        this.target = target;
        this.rewriter = rewriter;
        this.backup = backup;
        this.report = report;
        this.excluded = lowerSet(config.getStringList("plugin-scan.excluded-folders"));
        this.excludedSub = lowerSet(config.getStringList("plugin-scan.excluded-subfolders"));
        this.maxDepth = Math.max(1, config.getInt("plugin-scan.max-depth", 6));
        this.nameParents = lowerSet(config.getStringList("plugin-scan.name-key-parents"));
        this.matchNames = config.getBoolean("plugin-scan.match-player-names", true);
        this.sharedFiles = config.getBoolean("plugin-scan.shared-files", true);
        this.maxSharedBytes = Math.max(1, config.getLong("plugin-scan.max-shared-file-size-kb", 5120)) * 1024L;
    }

    private static Set<String> lowerSet(List<String> values) {
        return values.stream().map(value -> value.toLowerCase(Locale.ROOT)).collect(Collectors.toSet());
    }

    void copy() throws IOException {
        // Scan everything first, then write, so new files are not scanned again.
        scan();

        for (Path match : matches) {
            if (Files.isDirectory(match)) {
                copyFolder(match);
            } else {
                copyFile(match, destinationFor(match));
            }
        }
        for (Path file : shared) {
            copySharedEntry(file);
        }

        if (!unsupported.isEmpty()) {
            report.warn("NOT copied, unsupported database format: " + String.join(", ", unsupported));
        }
    }

    /** SQLite databases found by the scan. They are copied row by row, not as files. */
    List<Path> sqliteDatabases() {
        return sqlite;
    }

    String relative(Path file) {
        Path absolute = file.toAbsolutePath().normalize();
        return absolute.startsWith(pluginsFolder)
                ? pluginsFolder.relativize(absolute).toString().replace('\\', '/')
                : absolute.toString();
    }

    private void scan() throws IOException {
        Files.walkFileTree(pluginsFolder, EnumSet.noneOf(java.nio.file.FileVisitOption.class), maxDepth,
                new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                        if (dir.equals(pluginsFolder)) {
                            return FileVisitResult.CONTINUE;
                        }
                        if (dir.equals(ownFolder)) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                        String name = dir.getFileName().toString().toLowerCase(Locale.ROOT);
                        boolean topLevel = pluginsFolder.equals(dir.getParent());
                        if (topLevel ? excluded.contains(name) : excludedSub.contains(name)) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                        if (!topLevel && rewriter.isSourceId(name)) {
                            matches.add(dir);
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                        // Files directly in plugins/ are jars. Directories at max depth are ignored.
                        if (!attrs.isRegularFile() || pluginsFolder.equals(file.getParent())) {
                            return FileVisitResult.CONTINUE;
                        }
                        classify(file, attrs.size());
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFileFailed(Path file, IOException error) {
                        report.warn("Could not read " + relative(file) + ": " + error.getMessage());
                        return FileVisitResult.CONTINUE;
                    }
                });
    }

    private void classify(Path file, long size) {
        String name = file.getFileName().toString();
        String lower = name.toLowerCase(Locale.ROOT);
        int dot = name.indexOf('.');
        String base = dot < 0 ? name : name.substring(0, dot);
        String type = extension(name);

        if (!rewriter.isSourceId(base)) {
            // H2 also ends in .db but is a different format.
            if (lower.endsWith(".mv.db") || lower.endsWith(".h2.db")) {
                unsupported.add(relative(file));
                return;
            }
            if ((type.isEmpty() || Set.of("db", "sqlite", "sqlite3", "dat", "data", "database").contains(type))
                    && DatabaseCopier.isSqlite(file)) {
                sqlite.add(file);
                return;
            }
        }

        if (rewriter.isSourceId(base)) {
            matches.add(file);
        } else if (matchNames && NAME_TYPES.contains(type)
                && name.equalsIgnoreCase(source.name() + "." + type)
                // never treat a plugin's own settings as a player file
                && !RESERVED_NAMES.contains(base.toLowerCase(Locale.ROOT))) {
            matches.add(file);
        } else if (sharedFiles && NAME_TYPES.contains(type) && size <= maxSharedBytes) {
            shared.add(file);
        }
    }

    private static String extension(String name) {
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private Path destinationFor(Path file) {
        String name = file.getFileName().toString();
        int dot = name.indexOf('.');
        String base = dot < 0 ? name : name.substring(0, dot);
        String rest = dot < 0 ? "" : name.substring(dot);
        String newBase = rewriter.isSourceId(base) ? rewriter.targetIdFor(base) : target.name();
        return file.resolveSibling(newBase + rest);
    }

    private void copyFolder(Path folder) throws IOException {
        Path destination = folder.resolveSibling(rewriter.targetIdFor(folder.getFileName().toString()));
        List<Path> files;
        try (Stream<Path> stream = Files.walk(folder)) {
            files = stream.filter(Files::isRegularFile).toList();
        }
        for (Path file : files) {
            String path = rewriter.text(folder.relativize(file).toString());
            copyFile(file, destination.resolve(path));
        }
    }

    private void copyFile(Path from, Path to) throws IOException {
        backup.track(to);
        Files.createDirectories(to.getParent());

        String type = extension(from.getFileName().toString());
        if (TEXT_TYPES.contains(type)) {
            try {
                String content = rewriter.text(Files.readString(from));
                if (type.equals("yml") || type.equals("yaml")) {
                    // EssentialsX stores the account name in the user file.
                    content = LAST_ACCOUNT_NAME.matcher(content).replaceAll(
                            Matcher.quoteReplacement("last-account-name: '" + target.name() + "'"));
                }
                Files.writeString(to, content);
                report.done("File " + relative(to));
                return;
            } catch (CharacterCodingException ignored) {
                // not UTF-8, copy the bytes unchanged
            }
        }
        Files.copy(from, to, StandardCopyOption.REPLACE_EXISTING);
        report.done("File " + relative(to));
    }

    private void copySharedEntry(Path file) throws IOException {
        String content;
        try {
            content = Files.readString(file);
        } catch (CharacterCodingException e) {
            return;
        }
        String lower = content.toLowerCase(Locale.ROOT);
        if (!lower.contains(rewriter.sourceDashed) && !lower.contains(rewriter.sourcePlain)
                && !(matchNames && lower.contains(source.name().toLowerCase(Locale.ROOT)))) {
            return;
        }

        try {
            if (extension(file.getFileName().toString()).equals("json")) {
                editJson(file, content);
            } else {
                editYaml(file, content);
            }
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            report.warn("Could not parse " + relative(file) + ", left unchanged: " + e.getMessage());
        }
    }

    private void editYaml(Path file, String content) throws Exception {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.options().pathSeparator(YAML_SEPARATOR);
        yaml.options().parseComments(true);
        yaml.options().width(4096);
        yaml.loadFromString(content);

        if (copyYamlKeys(yaml)) {
            backup.track(file);
            Files.writeString(file, yaml.saveToString());
            report.done("Entry in " + relative(file));
        } else {
            reportReference(file, content);
        }
    }

    /** A key holding the player's name only counts inside sections such as "players". */
    private boolean isSourceKey(String key, String parent) {
        return rewriter.isSourceId(key)
                || (matchNames && key.equalsIgnoreCase(source.name())
                && nameParents.contains(parent.toLowerCase(Locale.ROOT)));
    }

    private String targetKeyFor(String sourceKey) {
        return rewriter.isSourceId(sourceKey) ? rewriter.targetIdFor(sourceKey) : target.name();
    }

    private boolean copyYamlKeys(ConfigurationSection section) {
        boolean changed = false;
        for (String key : new ArrayList<>(section.getKeys(false))) {
            Object value = section.get(key);
            if (isSourceKey(key, section.getName())) {
                String newKey = targetKeyFor(key);
                section.set(newKey, null);
                if (value instanceof ConfigurationSection child) {
                    fill(section.createSection(newKey), child);
                } else {
                    section.set(newKey, rewriteValue(value));
                }
                changed = true;
            } else if (!key.equalsIgnoreCase(rewriter.targetDashed) && value instanceof ConfigurationSection child) {
                changed |= copyYamlKeys(child);
            }
        }
        return changed;
    }

    private void fill(ConfigurationSection to, ConfigurationSection from) {
        for (String key : from.getKeys(false)) {
            Object value = from.get(key);
            String newKey = rewriter.text(key);
            if (value instanceof ConfigurationSection child) {
                fill(to.createSection(newKey), child);
            } else {
                to.set(newKey, rewriteValue(value));
            }
        }
    }

    private Object rewriteValue(Object value) {
        if (value instanceof String string) {
            return rewriter.text(string);
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>(list.size());
            list.forEach(element -> copy.add(rewriteValue(element)));
            return copy;
        }
        if (value instanceof Map<?, ?> map) {
            Map<Object, Object> copy = new LinkedHashMap<>();
            map.forEach((key, element) -> copy.put(rewriteValue(key), rewriteValue(element)));
            return copy;
        }
        return value;
    }

    private void editJson(Path file, String content) throws IOException {
        JsonElement root = JsonParser.parseString(content);
        if (copyJsonKeys(root, "")) {
            Gson gson = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().serializeNulls().create();
            backup.track(file);
            Files.writeString(file, gson.toJson(root));
            report.done("Entry in " + relative(file));
        } else {
            reportReference(file, content);
        }
    }

    private boolean copyJsonKeys(JsonElement element, String parent) {
        boolean changed = false;
        if (element.isJsonArray()) {
            JsonArray array = element.getAsJsonArray();
            // Lists of records such as [{"uuid": "...", "kills": 5}]
            List<JsonElement> records = new ArrayList<>();
            array.forEach(child -> {
                if (isRecordOf(child, rewriter.sourceDashed, rewriter.sourcePlain)) {
                    records.add(child);
                }
            });
            if (!records.isEmpty()) {
                for (int i = array.size() - 1; i >= 0; i--) {
                    if (isRecordOf(array.get(i), rewriter.targetDashed, rewriter.targetPlain)) {
                        array.remove(i);
                    }
                }
                records.forEach(record -> array.add(rewriteJson(record)));
                changed = true;
            }
            for (JsonElement child : array) {
                if (!records.contains(child)) {
                    changed |= copyJsonKeys(child, parent);
                }
            }
        } else if (element.isJsonObject()) {
            JsonObject object = element.getAsJsonObject();
            for (String key : new ArrayList<>(object.keySet())) {
                if (isSourceKey(key, parent)) {
                    object.add(targetKeyFor(key), rewriteJson(object.get(key)));
                    changed = true;
                } else if (!key.equalsIgnoreCase(rewriter.targetDashed)) {
                    changed |= copyJsonKeys(object.get(key), key);
                }
            }
        }
        return changed;
    }

    private boolean isRecordOf(JsonElement element, String dashed, String plain) {
        if (!element.isJsonObject()) {
            return false;
        }
        return element.getAsJsonObject().entrySet().stream().anyMatch(field -> {
            String name = field.getKey().toLowerCase(Locale.ROOT).replace("_", "");
            if (!Set.of("uuid", "playeruuid", "playerid", "player").contains(name)
                    || !field.getValue().isJsonPrimitive()) {
                return false;
            }
            String value = field.getValue().getAsString();
            return value.equalsIgnoreCase(dashed) || value.equalsIgnoreCase(plain);
        });
    }

    private JsonElement rewriteJson(JsonElement element) {
        if (element.isJsonObject()) {
            JsonObject copy = new JsonObject();
            element.getAsJsonObject().entrySet()
                    .forEach(entry -> copy.add(rewriter.text(entry.getKey()), rewriteJson(entry.getValue())));
            return copy;
        }
        if (element.isJsonArray()) {
            JsonArray copy = new JsonArray();
            element.getAsJsonArray().forEach(child -> copy.add(rewriteJson(child)));
            return copy;
        }
        if (element.isJsonPrimitive() && element.getAsJsonPrimitive().isString()) {
            return new JsonPrimitive(rewriter.text(element.getAsString()));
        }
        return element.deepCopy();
    }

    /** The UUID appears only as a value (member list, owner field...), which is unsafe to guess. */
    private void reportReference(Path file, String content) {
        String lower = content.toLowerCase(Locale.ROOT);
        if (!lower.contains(rewriter.sourceDashed) && !lower.contains(rewriter.sourcePlain)) {
            return;
        }
        report.warn(relative(file) + " mentions the source UUID in a way that was not copied.");
    }
}
