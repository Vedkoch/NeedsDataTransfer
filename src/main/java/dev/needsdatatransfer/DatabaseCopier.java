package dev.needsdatatransfer;

import org.bukkit.configuration.file.FileConfiguration;

import java.io.IOException;
import java.io.InputStream;
import java.io.Writer;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Copies a player's rows in any SQLite or MySQL database, without knowing the plugin.
 * A column belongs to the player if it holds the source UUID (text or 16 bytes),
 * or if it is a known player-name column holding the source name.
 */
final class DatabaseCopier {

    private record Table(String name, List<String> columns, String surrogateKey) {
    }

    /** One way of finding the player in a column: the value to search and what replaces it. */
    private record Match(String column, Object sourceValue, Object targetValue) {
    }

    private final PlayerRef source;
    private final PlayerRef target;
    private final UuidRewriter rewriter;
    private final CopyReport report;
    private final Path backupFolder;
    private final Set<String> nameColumns;
    private final Set<String> excludedTables;
    private final int maxRows;
    private final List<?> mysqlEntries;

    DatabaseCopier(PlayerRef source, PlayerRef target, UuidRewriter rewriter, FileConfiguration config,
                   Path backupFolder, CopyReport report) {
        this.source = source;
        this.target = target;
        this.rewriter = rewriter;
        this.report = report;
        this.backupFolder = backupFolder;
        this.nameColumns = lowerSet(config.getStringList("databases.name-columns"));
        this.excludedTables = lowerSet(config.getStringList("databases.excluded-tables"));
        this.maxRows = Math.max(1, config.getInt("databases.max-rows-per-table", 5000));
        this.mysqlEntries = config.getMapList("databases.mysql");
    }

    private static Set<String> lowerSet(List<String> values) {
        return values.stream().map(value -> value.toLowerCase(Locale.ROOT)).collect(Collectors.toSet());
    }

    /** Checks the file header, so the extension does not matter. */
    static boolean isSqlite(Path file) {
        byte[] expected = "SQLite format 3\0".getBytes(StandardCharsets.US_ASCII);
        try (InputStream in = Files.newInputStream(file)) {
            return Arrays.equals(in.readNBytes(expected.length), expected);
        } catch (IOException e) {
            return false;
        }
    }

    void copySqlite(Path file, String label) {
        try {
            Class.forName("org.sqlite.JDBC");
            try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + file.toAbsolutePath())) {
                try (Statement statement = connection.createStatement()) {
                    statement.execute("PRAGMA busy_timeout = 5000");
                }
                process(connection, label, true);
            }
        } catch (ClassNotFoundException | SQLException | IOException e) {
            report.warn("Database " + label + " was not copied: " + e.getMessage());
        }
    }

    void copyMysql() {
        int index = 0;
        for (Object raw : mysqlEntries) {
            index++;
            if (!(raw instanceof Map<?, ?> entry) || entry.get("url") == null) {
                continue;
            }
            String label = "mysql#" + index;
            Properties login = new Properties();
            login.setProperty("user", String.valueOf(entry.get("user")));
            login.setProperty("password", String.valueOf(entry.get("password")));
            // Do not freeze the server for long if the database is unreachable.
            login.setProperty("connectTimeout", "5000");
            login.setProperty("socketTimeout", "30000");
            try (Connection connection = DriverManager.getConnection(entry.get("url").toString(), login)) {
                process(connection, label, false);
            } catch (SQLException | IOException e) {
                report.warn("Database " + label + " was not copied: " + e.getMessage());
            }
        }
    }

    private void process(Connection connection, String label, boolean sqlite) throws SQLException, IOException {
        DatabaseMetaData meta = connection.getMetaData();
        String quote = meta.getIdentifierQuoteString().trim();
        Map<String, Table> tables = readTables(connection, meta, quote, sqlite, label);

        Map<Table, List<Match>> affected = new LinkedHashMap<>();
        for (Table table : tables.values()) {
            List<Match> matches = findMatches(connection, quote, table);
            if (!matches.isEmpty()) {
                affected.put(table, matches);
            }
        }
        if (affected.isEmpty()) {
            return;
        }

        if (sqlite) {
            backupSqlite(connection, label);
        }

        connection.setAutoCommit(false);
        List<String> copied = new ArrayList<>();
        try {
            for (Map.Entry<Table, List<Match>> entry : affected.entrySet()) {
                Table table = entry.getKey();
                // A savepoint keeps one bad table from blocking the others.
                Savepoint savepoint = connection.setSavepoint();
                try {
                    copied.add(copyTable(connection, meta, quote, tables, table, entry.getValue(), label));
                    connection.releaseSavepoint(savepoint);
                } catch (SQLException | IOException e) {
                    connection.rollback(savepoint);
                    report.warn("Table " + label + " > " + table.name() + " was not copied: " + e.getMessage());
                }
            }
            connection.commit();
            // Reported only after the commit worked.
            copied.stream().filter(line -> line != null).forEach(report::done);
        } catch (SQLException e) {
            connection.rollback();
            throw e;
        }
    }

    private Map<String, Table> readTables(Connection connection, DatabaseMetaData meta, String quote,
                                          boolean sqlite, String label) throws SQLException {
        List<String> names = new ArrayList<>();
        try (ResultSet result = meta.getTables(connection.getCatalog(), null, "%", new String[]{"TABLE"})) {
            while (result.next()) {
                names.add(result.getString("TABLE_NAME"));
            }
        }

        Map<String, Table> tables = new LinkedHashMap<>();
        for (String name : names) {
            if (excludedTables.contains(name.toLowerCase(Locale.ROOT)) || name.startsWith("sqlite_")) {
                continue;
            }
            try (Statement statement = connection.createStatement();
                 ResultSet empty = statement.executeQuery(
                         "SELECT * FROM " + quoted(quote, name) + " WHERE 1 = 0")) {
                ResultSetMetaData columnsMeta = empty.getMetaData();

                List<String> keys = new ArrayList<>();
                try (ResultSet result = meta.getPrimaryKeys(connection.getCatalog(), null, name)) {
                    while (result.next()) {
                        keys.add(result.getString("COLUMN_NAME"));
                    }
                }

                List<String> columns = new ArrayList<>();
                String surrogate = null;
                for (int i = 1; i <= columnsMeta.getColumnCount(); i++) {
                    String column = columnsMeta.getColumnName(i);
                    columns.add(column);
                    // A number the database assigns itself, such as "id".
                    boolean onlyKey = keys.size() == 1 && keys.getFirst().equalsIgnoreCase(column);
                    boolean automatic = sqlite
                            ? "INTEGER".equalsIgnoreCase(columnsMeta.getColumnTypeName(i))
                            : columnsMeta.isAutoIncrement(i);
                    if (onlyKey && automatic) {
                        surrogate = column;
                    }
                }
                tables.put(name.toLowerCase(Locale.ROOT), new Table(name, columns, surrogate));
            } catch (SQLException e) {
                report.warn("Table " + label + " > " + name + " could not be read: " + e.getMessage());
            }
        }
        return tables;
    }

    private List<Match> findMatches(Connection connection, String quote, Table table) {
        List<Match> matches = new ArrayList<>();
        for (String column : table.columns()) {
            List<Match> candidates = new ArrayList<>();
            candidates.add(new Match(column, rewriter.sourceDashed, rewriter.targetDashed));
            candidates.add(new Match(column, rewriter.sourcePlain, rewriter.targetPlain));
            candidates.add(new Match(column, bytes(source), bytes(target)));
            if (nameColumns.contains(column.toLowerCase(Locale.ROOT))) {
                candidates.add(new Match(column, source.name(), target.name()));
            }
            for (Match candidate : candidates) {
                try {
                    if (exists(connection, quote, table, candidate, candidate.sourceValue())) {
                        matches.add(candidate);
                    }
                } catch (SQLException ignored) {
                    // this column type cannot be compared with this value
                }
            }
        }
        return matches;
    }

    /** Text is compared without case. Bytes must be equal. */
    private static String condition(String quote, Match match) {
        String column = quoted(quote, match.column());
        return match.sourceValue() instanceof String ? "LOWER(" + column + ") = LOWER(?)" : column + " = ?";
    }

    private boolean exists(Connection connection, String quote, Table table, Match match, Object value)
            throws SQLException {
        // The returned value is checked in Java, because MySQL converts types while comparing
        // (bytes compared with a number column could otherwise match unrelated rows).
        String sql = "SELECT " + quoted(quote, match.column()) + " FROM " + quoted(quote, table.name())
                + " WHERE " + condition(quote, match) + " LIMIT 1";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setObject(1, value);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() && same(result.getObject(1), value);
            }
        }
    }

    private String copyTable(Connection connection, DatabaseMetaData meta, String quote,
                             Map<String, Table> tables, Table table, List<Match> matches, String label)
            throws SQLException, IOException {
        String where = matches.stream().map(match -> condition(quote, match))
                .collect(Collectors.joining(" OR "));
        List<Object> sourceValues = matches.stream().map(Match::sourceValue).toList();
        List<Object> targetValues = matches.stream().map(Match::targetValue).toList();

        List<Map<String, Object>> sourceRows = select(connection, quote, table, where, sourceValues);
        if (sourceRows.isEmpty()) {
            // Already handled as a linked table.
            return null;
        }
        List<Map<String, Object>> targetRows = select(connection, quote, table, where, targetValues);
        saveOldRows(label, table, targetRows);

        String declaredKey = table.surrogateKey();
        boolean keyIsPlayer = declaredKey != null
                && matches.stream().anyMatch(match -> match.column().equals(declaredKey));
        String key = keyIsPlayer ? null : declaredKey;

        if (key != null && sourceRows.size() == 1 && targetRows.size() == 1) {
            // Update in place, so other tables that point to the target's id stay valid.
            Object targetId = targetRows.getFirst().get(key);
            Map<String, Object> row = transform(sourceRows.getFirst(), matches);
            row.remove(key);
            update(connection, quote, table, row, key, targetId);
            copyLinkedRows(connection, meta, quote, tables, table, key,
                    sourceRows.getFirst().get(key), targetId, label);
        } else {
            delete(connection, quote, table, where, targetValues);
            for (Map<String, Object> original : sourceRows) {
                Map<String, Object> row = transform(original, matches);
                if (key != null) {
                    row.remove(key);
                }
                Object newId = insert(connection, quote, table, row, key != null);
                if (key != null && sourceRows.size() == 1 && newId != null) {
                    copyLinkedRows(connection, meta, quote, tables, table, key, original.get(key), newId, label);
                }
            }
            if (key != null && !targetRows.isEmpty()) {
                report.warn(label + " > " + table.name() + " uses internal ids that changed. Check this plugin.");
            }
        }
        return "Database " + label + " > " + table.name() + " (" + sourceRows.size() + " rows)";
    }

    /** Copies rows that point to the player's internal id through a declared foreign key. */
    private void copyLinkedRows(Connection connection, DatabaseMetaData meta, String quote,
                                Map<String, Table> tables, Table parent, String parentKey,
                                Object sourceId, Object targetId, String label)
            throws SQLException, IOException {
        List<String[]> links = new ArrayList<>();
        try (ResultSet result = meta.getExportedKeys(connection.getCatalog(), null, parent.name())) {
            while (result.next()) {
                if (parentKey.equalsIgnoreCase(result.getString("PKCOLUMN_NAME"))) {
                    links.add(new String[]{result.getString("FKTABLE_NAME"), result.getString("FKCOLUMN_NAME")});
                }
            }
        }

        for (String[] link : links) {
            Table child = tables.get(link[0].toLowerCase(Locale.ROOT));
            if (child == null || child == parent) {
                continue;
            }
            String where = quoted(quote, link[1]) + " = ?";
            List<Map<String, Object>> rows = select(connection, quote, child, where, List.of(sourceId));
            if (rows.isEmpty()) {
                continue;
            }
            saveOldRows(label, child, select(connection, quote, child, where, List.of(targetId)));
            delete(connection, quote, child, where, List.of(targetId));
            for (Map<String, Object> original : rows) {
                Map<String, Object> row = transform(original, List.of());
                row.replaceAll((column, value) -> column.equalsIgnoreCase(link[1]) ? targetId : value);
                if (child.surrogateKey() != null && !child.surrogateKey().equalsIgnoreCase(link[1])) {
                    row.remove(child.surrogateKey());
                }
                insert(connection, quote, child, row, false);
            }
        }
    }

    private Map<String, Object> transform(Map<String, Object> original, List<Match> matches) {
        Map<String, Object> row = new LinkedHashMap<>(original);
        row.replaceAll((column, value) -> {
            for (Match match : matches) {
                if (match.column().equals(column) && same(value, match.sourceValue())) {
                    return match.targetValue();
                }
            }
            // A name column next to a UUID column gets the target's name.
            if (value instanceof String text) {
                if (nameColumns.contains(column.toLowerCase(Locale.ROOT)) && text.equalsIgnoreCase(source.name())) {
                    return target.name();
                }
                return rewriter.text(text);
            }
            if (value instanceof byte[] data && Arrays.equals(data, bytes(source))) {
                return bytes(target);
            }
            return value;
        });
        return row;
    }

    private static boolean same(Object value, Object wanted) {
        if (value instanceof String text && wanted instanceof String other) {
            return text.equalsIgnoreCase(other);
        }
        return value instanceof byte[] data && wanted instanceof byte[] other && Arrays.equals(data, other);
    }

    private List<Map<String, Object>> select(Connection connection, String quote, Table table, String where,
                                             List<Object> values) throws SQLException {
        String sql = "SELECT * FROM " + quoted(quote, table.name()) + " WHERE " + where;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            bind(statement, values);
            try (ResultSet result = statement.executeQuery()) {
                List<Map<String, Object>> rows = new ArrayList<>();
                while (result.next()) {
                    if (rows.size() >= maxRows) {
                        throw new SQLException("more than " + maxRows + " matching rows (see max-rows-per-table)");
                    }
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (String column : table.columns()) {
                        row.put(column, result.getObject(column));
                    }
                    rows.add(row);
                }
                return rows;
            }
        }
    }

    private void update(Connection connection, String quote, Table table, Map<String, Object> row,
                        String key, Object id) throws SQLException {
        if (row.isEmpty()) {
            return;
        }
        String assignments = row.keySet().stream().map(column -> quoted(quote, column) + " = ?")
                .collect(Collectors.joining(", "));
        String sql = "UPDATE " + quoted(quote, table.name()) + " SET " + assignments
                + " WHERE " + quoted(quote, key) + " = ?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            List<Object> values = new ArrayList<>(row.values());
            values.add(id);
            bind(statement, values);
            statement.executeUpdate();
        }
    }

    private void delete(Connection connection, String quote, Table table, String where, List<Object> values)
            throws SQLException {
        String sql = "DELETE FROM " + quoted(quote, table.name()) + " WHERE " + where;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            bind(statement, values);
            statement.executeUpdate();
        }
    }

    private Object insert(Connection connection, String quote, Table table, Map<String, Object> row,
                          boolean wantKey) throws SQLException {
        String columns = row.keySet().stream().map(column -> quoted(quote, column))
                .collect(Collectors.joining(", "));
        String marks = row.keySet().stream().map(column -> "?").collect(Collectors.joining(", "));
        String sql = "INSERT INTO " + quoted(quote, table.name()) + " (" + columns + ") VALUES (" + marks + ")";
        try (PreparedStatement statement = wantKey
                ? connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)
                : connection.prepareStatement(sql)) {
            bind(statement, new ArrayList<>(row.values()));
            statement.executeUpdate();
            if (!wantKey) {
                return null;
            }
            try (ResultSet keys = statement.getGeneratedKeys()) {
                return keys.next() ? keys.getObject(1) : null;
            }
        }
    }

    private static void bind(PreparedStatement statement, List<Object> values) throws SQLException {
        for (int i = 0; i < values.size(); i++) {
            statement.setObject(i + 1, values.get(i));
        }
    }

    private static String quoted(String quote, String identifier) {
        return quote + identifier.replace(quote, quote + quote) + quote;
    }

    private static byte[] bytes(PlayerRef ref) {
        return ByteBuffer.allocate(16)
                .putLong(ref.uuid().getMostSignificantBits())
                .putLong(ref.uuid().getLeastSignificantBits())
                .array();
    }

    private static String fileSafe(String label) {
        return label.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    /** A consistent copy of the whole database, safe while the owning plugin has it open. */
    private void backupSqlite(Connection connection, String label) throws SQLException, IOException {
        Path folder = backupFolder.resolve("databases");
        Files.createDirectories(folder);
        Path copy = folder.resolve(fileSafe(label)).toAbsolutePath();
        try (Statement statement = connection.createStatement()) {
            statement.execute("VACUUM INTO '" + copy.toString().replace("'", "''") + "'");
        }
    }

    /** Writes the target's old rows to a text file. This is the only backup for MySQL. */
    private void saveOldRows(String label, Table table, List<Map<String, Object>> rows) throws IOException {
        if (rows.isEmpty()) {
            return;
        }
        Path folder = backupFolder.resolve("old-rows");
        Files.createDirectories(folder);
        Path file = folder.resolve(fileSafe(label + "__" + table.name()) + ".txt");
        Set<String> lines = new HashSet<>();
        try (Writer out = Files.newBufferedWriter(file, StandardCharsets.UTF_8,
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND)) {
            for (Map<String, Object> row : rows) {
                String line = row.entrySet().stream()
                        .map(cell -> cell.getKey() + "=" + (cell.getValue() instanceof byte[] data
                                ? "0x" + java.util.HexFormat.of().formatHex(data)
                                : String.valueOf(cell.getValue())))
                        .collect(Collectors.joining(" | "));
                if (lines.add(line)) {
                    out.write(line + System.lineSeparator());
                }
            }
        }
    }
}
