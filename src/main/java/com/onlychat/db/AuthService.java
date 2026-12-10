package com.onlychat.db;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;

/**
 * AuthService.java
 *
 * Session tokens. Every successful register or login mints one of these and
 * hands it back to the client. The client stores it in localStorage and
 * includes it on every subsequent request (as a `session_token` field in
 * the JSON body or as a `?session_token=` query param on REST GETs).
 *
 * Design choices:
 *   - Token = random UUID v4. No cryptographic ambition here; it's just an
 *     opaque identifier that's hard to guess.
 *   - No expiry. The classroom demo runs for minutes, not months. If you
 *     wanted expiry later, add a `WHERE created_at > ? ` clause in
 *     validateSession.
 *   - Token lookup goes through the DB on every call. Fine at this scale.
 *     If latency becomes an issue, cache in memory keyed by token.
 *
 * Person 2's HTTP handlers use validateSession() on every protected request.
 * A null return means "unknown or invalid token" -> respond 401 Unauthorized.
 */
public class AuthService {

    /**
     * Mint a new session for the given user and persist it.
     * @return the token string (UUID v4).
     */
    public String createSession(int userId) {
        String token = UUID.randomUUID().toString();
        long now = System.currentTimeMillis();

        try (Connection conn = Database.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                 "INSERT INTO sessions(token, user_id, created_at) VALUES (?, ?, ?)")) {

            ps.setString(1, token);
            ps.setInt   (2, userId);
            ps.setLong  (3, now);
            ps.executeUpdate();
            return token;

        } catch (SQLException e) {
            throw new RuntimeException("Failed to create session for user " + userId, e);
        }
    }

    /**
     * Resolve a token to a user id.
     * @return user id if the token is valid, null otherwise.
     */
    public Integer validateSession(String token) {
        if (token == null || token.isBlank()) return null;

        try (Connection conn = Database.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                 "SELECT user_id FROM sessions WHERE token = ?")) {

            ps.setString(1, token);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                return rs.getInt("user_id");
            }

        } catch (SQLException e) {
            throw new RuntimeException("Failed to validate session", e);
        }
    }

    /**
     * Delete a session. Called on explicit logout (if we add one later).
     * Not required by any rubric item but kept here for completeness.
     */
    public void revokeSession(String token) {
        if (token == null || token.isBlank()) return;
        try (Connection conn = Database.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                 "DELETE FROM sessions WHERE token = ?")) {
            ps.setString(1, token);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new RuntimeException("Failed to revoke session", e);
        }
    }
}
