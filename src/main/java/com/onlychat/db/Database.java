package com.onlychat.db;

import java.io.File;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Database.java
 *
 * Owns the SQLite file for OnlyChat. Responsibilities:
 *   - Create the data/ directory on first run.
 *   - Open JDBC connections to data/onlychat.db.
 *   - Create the schema (5 tables) on first boot. Safe to call repeatedly.
 *
 * Design choice: we hand out a fresh Connection per call instead of sharing
 * one across threads. SQLite's JDBC driver is not thread-safe at the
 * Connection level, and the file engine itself serialises writes, so a new
 * connection per operation is both correct and fast enough for a 4-client
 * demo. All DAOs use try-with-resources so connections always close.
 *
 * Known limits:
 *   - Single-file SQLite is not sized for high concurrency. Plenty for
 *     this project's scale.
 *   - No connection pool. If load grows, add HikariCP here without
 *     changing any DAO.
 */
public final class Database {

    private static final String DATA_DIR  = "data";
    private static final String DB_FILE   = DATA_DIR + "/onlychat.db";
    private static final String JDBC_URL  = "jdbc:sqlite:" + DB_FILE;

    private static volatile boolean initialised = false;

    private Database() { /* no instances */ }

    /**
     * Opens a new JDBC connection to the SQLite database. Caller is
     * responsible for closing it (use try-with-resources).
     * The first call also creates the data directory and schema.
     */
    public static Connection getConnection() throws SQLException {
        ensureInitialised();
        Connection conn = DriverManager.getConnection(JDBC_URL);
        // Enforce foreign keys on every connection (SQLite default is OFF).
        try (Statement st = conn.createStatement()) {
            st.execute("PRAGMA foreign_keys = ON");
        }
        return conn;
    }

    /**
     * Idempotent: creates the data/ folder and runs the schema if they
     * don't exist yet. Called automatically by getConnection(), but also
     * exposed so Main.java can fail fast at startup.
     */
    public static synchronized void init() {
        if (initialised) return;

        File dataDir = new File(DATA_DIR);
        if (!dataDir.exists() && !dataDir.mkdirs()) {
            throw new RuntimeException("Could not create data directory: " + dataDir.getAbsolutePath());
        }

        try (Connection conn = DriverManager.getConnection(JDBC_URL);
             Statement st   = conn.createStatement()) {

            st.execute("PRAGMA foreign_keys = ON");

            st.executeUpdate(
                "CREATE TABLE IF NOT EXISTS users (" +
                "  id            INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "  username      TEXT    UNIQUE NOT NULL, " +
                "  password_hash TEXT    NOT NULL, " +
                "  created_at    INTEGER NOT NULL" +
                ")"
            );

            st.executeUpdate(
                "CREATE TABLE IF NOT EXISTS sessions (" +
                "  token       TEXT    PRIMARY KEY, " +
                "  user_id     INTEGER NOT NULL, " +
                "  created_at  INTEGER NOT NULL, " +
                "  FOREIGN KEY (user_id) REFERENCES users(id)" +
                ")"
            );

            st.executeUpdate(
                "CREATE TABLE IF NOT EXISTS groups (" +
                "  id          INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "  name        TEXT    NOT NULL, " +
                "  created_by  INTEGER NOT NULL, " +
                "  created_at  INTEGER NOT NULL, " +
                "  FOREIGN KEY (created_by) REFERENCES users(id)" +
                ")"
            );

            st.executeUpdate(
                "CREATE TABLE IF NOT EXISTS group_members (" +
                "  group_id  INTEGER NOT NULL, " +
                "  user_id   INTEGER NOT NULL, " +
                "  PRIMARY KEY (group_id, user_id), " +
                "  FOREIGN KEY (group_id) REFERENCES groups(id), " +
                "  FOREIGN KEY (user_id)  REFERENCES users(id)" +
                ")"
            );

            // Message id comes from AUTOINCREMENT -> always strictly
            // increasing even if rows are deleted. The client relies on
            // this for no-loss / no-duplication via since_id.
            st.executeUpdate(
                "CREATE TABLE IF NOT EXISTS messages (" +
                "  id         INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "  from_user  INTEGER NOT NULL, " +
                "  to_user    INTEGER, " +    // null for group messages
                "  to_group   INTEGER, " +    // null for direct messages
                "  body       TEXT    NOT NULL, " +
                "  ts         INTEGER NOT NULL, " +
                "  FOREIGN KEY (from_user) REFERENCES users(id), " +
                "  FOREIGN KEY (to_user)   REFERENCES users(id), " +
                "  FOREIGN KEY (to_group)  REFERENCES groups(id)" +
                ")"
            );

            // Helpful index for the hot read path: replay-since.
            st.executeUpdate(
                "CREATE INDEX IF NOT EXISTS idx_messages_id ON messages(id)"
            );

        } catch (SQLException e) {
            throw new RuntimeException("Failed to initialise database schema", e);
        }

        initialised = true;
    }

    private static void ensureInitialised() {
        if (!initialised) init();
    }

    /**
     * Standalone entry point: creates the database file and schema.
     * Useful for a quick sanity check before any other code exists.
     *   mvn compile exec:java -Dexec.mainClass=com.onlychat.db.Database
     * Or after mvn package, from a small wrapper.
     */
    public static void main(String[] args) {
        init();
        System.out.println("[Database] Initialised " + DB_FILE);
    }
}
