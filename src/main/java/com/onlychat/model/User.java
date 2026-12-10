package com.onlychat.model;

/**
 * User.java
 *
 * Plain data holder for a user record. Shared across the db layer
 * (where it's built from a SQL row) and the protocol layer (where
 * Gson serialises it straight into JSON like {"id":1,"username":"alice"}).
 *
 * Note: password_hash is NOT on this class on purpose. It never leaves
 * the db layer, so there's no way to accidentally serialise it over HTTP
 * or WebSocket.
 */
public class User {
    public final int    id;
    public final String username;
    public final long   createdAt; // Unix ms

    public User(int id, String username, long createdAt) {
        this.id = id;
        this.username = username;
        this.createdAt = createdAt;
    }

    @Override
    public String toString() {
        return "User{id=" + id + ", username='" + username + "'}";
    }
}
