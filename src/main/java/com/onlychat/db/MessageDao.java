package com.onlychat.db;

import com.onlychat.model.Message;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;

/**
 * MessageDao.java
 *
 * All DB access for the `messages` table.
 *
 * Two methods matter:
 *
 *   save(fromUser, toUser, toGroup, body)
 *     - Validates exactly one of toUser / toGroup is set (XOR).
 *     - INSERT; SQLite's AUTOINCREMENT assigns the id.
 *     - Server timestamp (System.currentTimeMillis()) is the source of truth.
 *     - Returns the saved Message with id + ts filled in. Person 2's
 *       protocol layer takes this straight back to the client and uses
 *       it in the `ack` response.
 *
 *   getForUserSince(userId, sinceId)
 *     - Returns every message visible to the user with id > sinceId,
 *       ordered by id. Used by the client on every reconnect for
 *       replay, and on login to hydrate chat history.
 *     - Visibility:
 *         * direct messages the user sent OR received, PLUS
 *         * every group message for groups the user is in.
 *     - One SELECT does all three via an OR + subquery on group_members.
 *     - from_username is joined from users so the client doesn't need
 *       a second round trip per message.
 *
 * Validation of "can this user message this recipient" is NOT done here.
 * The DAO saves what it's told. Person 2's protocol layer is the right
 * place to check (e.g. "the sender is a member of the target group").
 */
public class MessageDao {

    /** Thrown when save() is called with an empty body or bad to_* combo. */
    public static class InvalidInputException extends RuntimeException {
        public InvalidInputException(String msg) { super(msg); }
    }

    /**
     * Persist a message. Exactly one of toUser / toGroup must be non-null.
     * Returns the saved Message with id and ts assigned.
     */
    public Message save(int fromUser, Integer toUser, Integer toGroup, String body) {
        if (body == null || body.isEmpty()) {
            throw new InvalidInputException("Message body is required");
        }
        // XOR: exactly one of toUser / toGroup must be set.
        if ((toUser == null) == (toGroup == null)) {
            throw new InvalidInputException(
                "Message must have exactly one of to_user or to_group");
        }

        long ts = System.currentTimeMillis();

        try (Connection conn = Database.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                 "INSERT INTO messages(from_user, to_user, to_group, body, ts) " +
                 "VALUES (?, ?, ?, ?, ?)",
                 Statement.RETURN_GENERATED_KEYS)) {

            ps.setInt(1, fromUser);
            if (toUser  != null) ps.setInt(2, toUser);  else ps.setNull(2, Types.INTEGER);
            if (toGroup != null) ps.setInt(3, toGroup); else ps.setNull(3, Types.INTEGER);
            ps.setString(4, body);
            ps.setLong  (5, ts);
            ps.executeUpdate();

            try (ResultSet keys = ps.getGeneratedKeys()) {
                if (!keys.next()) {
                    throw new RuntimeException("INSERT returned no generated id");
                }
                long id = keys.getLong(1);
                String fromUsername = fetchUsername(conn, fromUser);
                return new Message(id, fromUser, fromUsername, toUser, toGroup, body, ts);
            }

        } catch (SQLException e) {
            throw new RuntimeException("Failed to save message", e);
        }
    }

    /**
     * Return all messages visible to the given user with id strictly
     * greater than sinceId, ordered by id ascending.
     *
     * Visibility:
     *   - direct messages where the user is sender or recipient
     *   - group messages for any group the user belongs to
     *
     * Pass sinceId = 0 to get the full history.
     */
    public List<Message> getForUserSince(int userId, long sinceId) {
        String sql =
            "SELECT m.id, m.from_user, u.username AS from_username, " +
            "       m.to_user, m.to_group, m.body, m.ts " +
            "FROM messages m " +
            "JOIN users u ON u.id = m.from_user " +
            "WHERE m.id > ? AND (" +
            "    m.from_user = ? " +
            " OR m.to_user   = ? " +
            " OR m.to_group IN (SELECT group_id FROM group_members WHERE user_id = ?)" +
            ") " +
            "ORDER BY m.id";

        List<Message> out = new ArrayList<>();
        try (Connection conn = Database.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {

            ps.setLong(1, sinceId);
            ps.setInt (2, userId);
            ps.setInt (3, userId);
            ps.setInt (4, userId);

            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(readMessage(rs));
                }
            }
            return out;

        } catch (SQLException e) {
            throw new RuntimeException("Failed to fetch messages for user " + userId, e);
        }
    }

    /** Look up a single message by id. Returns null if no such message. */
    public Message findById(long id) {
        String sql =
            "SELECT m.id, m.from_user, u.username AS from_username, " +
            "       m.to_user, m.to_group, m.body, m.ts " +
            "FROM messages m JOIN users u ON u.id = m.from_user " +
            "WHERE m.id = ?";
        try (Connection conn = Database.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                return readMessage(rs);
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to look up message id=" + id, e);
        }
    }

    // ---- helpers ---------------------------------------------------------

    private static Message readMessage(ResultSet rs) throws SQLException {
        // SQLite returns 0 for NULL ints; use wasNull() to tell them apart.
        int toUserRaw = rs.getInt("to_user");
        Integer toUser = rs.wasNull() ? null : toUserRaw;
        int toGroupRaw = rs.getInt("to_group");
        Integer toGroup = rs.wasNull() ? null : toGroupRaw;

        return new Message(
            rs.getLong  ("id"),
            rs.getInt   ("from_user"),
            rs.getString("from_username"),
            toUser,
            toGroup,
            rs.getString("body"),
            rs.getLong  ("ts")
        );
    }

    private static String fetchUsername(Connection conn, int userId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
             "SELECT username FROM users WHERE id = ?")) {
            ps.setInt(1, userId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : "unknown";
            }
        }
    }
}
