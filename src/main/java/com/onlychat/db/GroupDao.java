package com.onlychat.db;

import com.onlychat.model.Group;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * GroupDao.java
 *
 * All DB access for the `groups` and `group_members` tables.
 *
 *   create(name, creatorId, memberIds)
 *     - Inserts the group row, then adds every member (creator is always
 *       added automatically, even if not in the list).
 *     - Wrapped in a transaction: either both tables get updated or neither.
 *     - Returns the new group id.
 *
 *   listForUser(userId)
 *     - Returns every group the user belongs to, each with its full
 *       member list filled in. Powers GET /api/groups.
 *
 *   getMembers(groupId)
 *     - Just the member ids. Used by the message router to know whom to
 *       broadcast a group message to.
 *
 *   isMember(groupId, userId)
 *     - Quick permission check; Person 2 uses this before accepting a
 *       group-send from a client.
 */
public class GroupDao {

    public static class InvalidInputException extends RuntimeException {
        public InvalidInputException(String msg) { super(msg); }
    }

    /**
     * Create a new group with the given name, creator, and optional extra
     * members. The creator is automatically added to the member set.
     * Duplicate ids in `memberIds` are ignored. Returns the new group id.
     */
    public int create(String name, int creatorId, List<Integer> memberIds) {
        if (name == null || name.isBlank()) {
            throw new InvalidInputException("Group name is required");
        }

        String trimmedName = name.trim();
        long now = System.currentTimeMillis();

        // Dedupe + always include the creator. LinkedHashSet keeps order
        // stable, which is nice for the smoke test.
        Set<Integer> members = new LinkedHashSet<>();
        members.add(creatorId);
        if (memberIds != null) members.addAll(memberIds);

        Connection conn = null;
        try {
            conn = Database.getConnection();
            conn.setAutoCommit(false);

            int groupId;
            try (PreparedStatement ps = conn.prepareStatement(
                 "INSERT INTO groups(name, created_by, created_at) VALUES (?, ?, ?)",
                 Statement.RETURN_GENERATED_KEYS)) {
                ps.setString(1, trimmedName);
                ps.setInt   (2, creatorId);
                ps.setLong  (3, now);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    if (!keys.next()) throw new RuntimeException("INSERT returned no id");
                    groupId = keys.getInt(1);
                }
            }

            try (PreparedStatement ps = conn.prepareStatement(
                 "INSERT INTO group_members(group_id, user_id) VALUES (?, ?)")) {
                for (int uid : members) {
                    ps.setInt(1, groupId);
                    ps.setInt(2, uid);
                    ps.addBatch();
                }
                ps.executeBatch();
            }

            conn.commit();
            return groupId;

        } catch (SQLException e) {
            if (conn != null) {
                try { conn.rollback(); } catch (SQLException ignored) {}
            }
            throw new RuntimeException("Failed to create group", e);
        } finally {
            if (conn != null) {
                try { conn.setAutoCommit(true); conn.close(); } catch (SQLException ignored) {}
            }
        }
    }

    /**
     * Every group the given user is a member of, with members filled in.
     */
    public List<Group> listForUser(int userId) {
        List<Group> out = new ArrayList<>();
        try (Connection conn = Database.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                 "SELECT g.id, g.name, g.created_by, g.created_at " +
                 "FROM groups g " +
                 "JOIN group_members gm ON gm.group_id = g.id " +
                 "WHERE gm.user_id = ? " +
                 "ORDER BY g.id")) {

            ps.setInt(1, userId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    int gid = rs.getInt("id");
                    List<Integer> members = getMembersInternal(conn, gid);
                    out.add(new Group(
                        gid,
                        rs.getString("name"),
                        rs.getInt   ("created_by"),
                        rs.getLong  ("created_at"),
                        members
                    ));
                }
            }
            return out;

        } catch (SQLException e) {
            throw new RuntimeException("Failed to list groups for user " + userId, e);
        }
    }

    /** All user ids in the group, sorted. */
    public List<Integer> getMembers(int groupId) {
        try (Connection conn = Database.getConnection()) {
            return getMembersInternal(conn, groupId);
        } catch (SQLException e) {
            throw new RuntimeException("Failed to list members of group " + groupId, e);
        }
    }

    /** True if the user is a member of the group. */
    public boolean isMember(int groupId, int userId) {
        try (Connection conn = Database.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                 "SELECT 1 FROM group_members WHERE group_id = ? AND user_id = ?")) {
            ps.setInt(1, groupId);
            ps.setInt(2, userId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to check group membership", e);
        }
    }

    // ---- helpers ---------------------------------------------------------

    private static List<Integer> getMembersInternal(Connection conn, int groupId) throws SQLException {
        List<Integer> out = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(
             "SELECT user_id FROM group_members WHERE group_id = ? ORDER BY user_id")) {
            ps.setInt(1, groupId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(rs.getInt(1));
            }
        }
        return out;
    }
}
