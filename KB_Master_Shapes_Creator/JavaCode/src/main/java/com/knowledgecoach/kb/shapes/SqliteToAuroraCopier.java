package com.knowledgecoach.kb.shapes;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.function.BiConsumer;
import org.sqlite.SQLiteConfig;

/**
 * Purpose: copies every table of the SQLite reference database into an empty AWS Aurora MySQL schema, keys unchanged.
 * Place: standalone step outside {@code chain}; reads jdbc.url, username and password from AWS_Aurora.config.
 * Contract: one rolled-back-on-failure transaction; refuses non-empty tables and foreign key violations in SQLite.
 * Verification: SqliteToAuroraCopierTest (SQLite to SQLite; no Aurora connection is made).
 */
public final class SqliteToAuroraCopier {

    static final Path DEFAULT_CONFIG = Path.of("KB_Config", "AWS_Aurora.config");
    private static final int BATCH_ROWS = 500;
    private static final long BATCH_CHARS = 8_000_000L;

    private SqliteToAuroraCopier() {}

    public static void main(String[] args) throws Exception {
        Path database = null;
        Path configFile = DEFAULT_CONFIG;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--db" -> database = Path.of(required(args, ++i, "--db"));
                case "--config" -> configFile = Path.of(required(args, ++i, "--config"));
                case "--help", "-h" -> {
                    System.out.println("Usage: SqliteToAuroraCopier --db <sqlite file> [--config <file>]");
                    return;
                }
                default -> throw new IllegalArgumentException("Unknown argument " + args[i]);
            }
        }
        if (database == null) throw new IllegalArgumentException("--db is required");

        System.out.println("Copying tables (committed only after the last one):");
        AuroraConfig config = AuroraConfig.load(configFile);
        if (config.jdbcUrl().startsWith("jdbc:mysql") && !config.jdbcUrl().contains("sslMode=VERIFY")) {
            System.out.println("WARNING: jdbc.url does not set sslMode=VERIFY_CA or VERIFY_IDENTITY; "
                    + "the server certificate is not verified");
        }
        Map<String, Long> copied = copy(database, config,
                (table, rows) -> System.out.println("  " + table + ": " + rows));
        long total = copied.values().stream().mapToLong(Long::longValue).sum();
        System.out.println("SQLite to Aurora copy COMPLETE: " + copied.size() + " tables, " + total + " rows");
    }

    /** Copies all tables and returns the number of rows copied per table; {@code progress} sees each finished table. */
    public static Map<String, Long> copy(Path sqliteFile, AuroraConfig config, BiConsumer<String, Long> progress)
            throws SQLException {
        Path file = sqliteFile.toAbsolutePath().normalize();
        if (!Files.isRegularFile(file)) throw new IllegalArgumentException("SQLite database not found: " + file);
        SQLiteConfig sqlite = new SQLiteConfig();
        sqlite.setReadOnly(true);
        try (Connection source = DriverManager.getConnection("jdbc:sqlite:" + file, sqlite.toProperties());
             Connection target = DriverManager.getConnection(config.jdbcUrl(), config.username(), config.password())) {
            return copy(source, target, progress);
        }
    }

    static Map<String, Long> copy(Connection source, Connection target, BiConsumer<String, Long> progress)
            throws SQLException {
        return copy(source, target, progress, BATCH_ROWS);
    }

    static Map<String, Long> copy(Connection source, Connection target, BiConsumer<String, Long> progress,
                                  int batchRows) throws SQLException {
        List<String> tables = tables(source);
        if (tables.isEmpty()) throw new IllegalStateException("The SQLite database has no tables");
        requireConsistentSource(source);
        for (String table : tables) requireEmpty(target, table);

        boolean autoCommit = target.getAutoCommit();
        target.setAutoCommit(false);
        switchForeignKeyChecks(target, false);
        try {
            Map<String, Long> copied = new LinkedHashMap<>();
            for (String table : tables) {
                long rows = copyTable(source, target, table, batchRows);
                long stored = count(target, table);
                if (stored != rows) {
                    throw new IllegalStateException("Table " + table + ": copied " + rows + " rows but Aurora holds "
                            + stored);
                }
                copied.put(table, rows);
                progress.accept(table, rows);
            }
            target.commit();
            return copied;
        } catch (SQLException | RuntimeException e) {
            try {
                target.rollback();
            } catch (SQLException rollbackFailure) {
                e.addSuppressed(rollbackFailure);
            }
            throw e;
        } finally {
            try {
                switchForeignKeyChecks(target, true);
                target.setAutoCommit(autoCommit);
            } catch (SQLException ignored) {
                // the caller closes this connection, so a failed reset must not replace the real result
            }
        }
    }

    private static List<String> tables(Connection source) throws SQLException {
        List<String> tables = new ArrayList<>();
        try (Statement statement = source.createStatement();
             ResultSet rows = statement.executeQuery("SELECT name FROM sqlite_master WHERE type = 'table'"
                     + " AND name NOT LIKE 'sqlite\\_%' ESCAPE '\\' ORDER BY name")) {
            while (rows.next()) tables.add(rows.getString(1));
        }
        return tables;
    }

    private static void requireConsistentSource(Connection source) throws SQLException {
        try (Statement statement = source.createStatement();
             ResultSet rows = statement.executeQuery("PRAGMA foreign_key_check")) {
            if (rows.next()) {
                throw new IllegalStateException("SQLite foreign key violation in table " + rows.getString(1)
                        + "; the copy needs a consistent source");
            }
        }
    }

    private static void requireEmpty(Connection target, String table) throws SQLException {
        try (Statement statement = target.createStatement();
             ResultSet row = statement.executeQuery("SELECT 1 FROM " + quote(table) + " LIMIT 1")) {
            if (row.next()) {
                throw new IllegalStateException("Aurora table " + table + " is not empty; the copy loads empty tables only");
            }
        }
    }

    /** MySQL checks keys row by row, so the load runs with the check off; SQLite defers it to commit. */
    private static void switchForeignKeyChecks(Connection target, boolean on) throws SQLException {
        String product = target.getMetaData().getDatabaseProductName().toLowerCase(Locale.ROOT);
        String sql;
        if (product.contains("mysql") || product.contains("mariadb")) {
            sql = "SET FOREIGN_KEY_CHECKS=" + (on ? 1 : 0);
        } else if (product.contains("sqlite")) {
            sql = "PRAGMA defer_foreign_keys=" + (on ? "OFF" : "ON");
        } else {
            return;
        }
        try (Statement statement = target.createStatement()) {
            statement.execute(sql);
        }
    }

    private static long copyTable(Connection source, Connection target, String table, int batchRows)
            throws SQLException {
        List<String> columns = new ArrayList<>();
        TreeMap<Integer, String> primaryKey = new TreeMap<>();
        try (Statement statement = source.createStatement();
             ResultSet rows = statement.executeQuery("PRAGMA table_info(" + quote(table) + ")")) {
            while (rows.next()) {
                String name = rows.getString("name");
                columns.add(name);
                int position = rows.getInt("pk");
                if (position > 0) primaryKey.put(position, name);
            }
        }
        if (columns.isEmpty()) throw new IllegalStateException("Table " + table + " has no columns");

        String names = String.join(", ", columns.stream().map(SqliteToAuroraCopier::quote).toList());
        String select = "SELECT " + names + " FROM " + quote(table);
        if (!primaryKey.isEmpty()) {
            select += " ORDER BY " + String.join(", ", primaryKey.values().stream().map(SqliteToAuroraCopier::quote).toList());
        }
        String insert = "INSERT INTO " + quote(table) + " (" + names + ") VALUES ("
                + "?, ".repeat(columns.size() - 1) + "?)";

        long copied = 0;
        try (Statement read = source.createStatement();
             ResultSet rows = read.executeQuery(select);
             PreparedStatement write = target.prepareStatement(insert)) {
            int pending = 0;
            long chars = 0;
            while (rows.next()) {
                for (int i = 1; i <= columns.size(); i++) {
                    Object value = rows.getObject(i);
                    write.setObject(i, value);
                    if (value instanceof String text) chars += text.length();
                    else if (value instanceof byte[] bytes) chars += bytes.length;
                }
                write.addBatch();
                copied++;
                if (++pending >= batchRows || chars >= BATCH_CHARS) {
                    write.executeBatch();
                    pending = 0;
                    chars = 0;
                }
            }
            if (pending > 0) write.executeBatch();
        }
        return copied;
    }

    private static long count(Connection connection, String table) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet row = statement.executeQuery("SELECT COUNT(*) FROM " + quote(table))) {
            row.next();
            return row.getLong(1);
        }
    }

    /** Backticks work in MySQL and SQLite, and protect column names that are reserved words in MySQL. */
    private static String quote(String identifier) {
        return "`" + identifier.replace("`", "``") + "`";
    }

    private static String required(String[] args, int index, String option) {
        if (index >= args.length) throw new IllegalArgumentException(option + " requires a value");
        return args[index];
    }

    /** Aurora connection settings; the password is never part of {@link #toString()}. */
    public record AuroraConfig(String jdbcUrl, String username, String password) {

        public static AuroraConfig load(Path file) throws IOException {
            Properties properties = new Properties();
            try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                properties.load(reader);
            }
            return new AuroraConfig(
                    value(properties, file, "jdbc.url").strip(),
                    value(properties, file, "username").strip(),
                    value(properties, file, "password"));
        }

        private static String value(Properties properties, Path file, String key) {
            String value = properties.getProperty(key);
            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException(file.getFileName() + ": " + key + " is missing");
            }
            return value;
        }

        @Override
        public String toString() {
            return "AuroraConfig[username=" + username + "]";
        }
    }
}
