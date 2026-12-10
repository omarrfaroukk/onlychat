package com.onlychat.server;

import io.javalin.websocket.WsContext;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * ConnectionRegistry.java
 *
 * Keeps track of every open, authenticated WebSocket connection, grouped by user.
 *
 * Why it exists:
 *   When a message is saved, the server must push it to everyone who should see it.
 *   This class answers "which open sockets belong to user X?" and does the push.
 *
 * Shape of the data:
 *   userId -> set of that user's open connections
 *   One user can have several connections at once (two tabs, a phone and a laptop),
 *   so the value is a Set, not a single connection.
 *
 * Thread safety (the important part):
 *   - Jetty runs WebSocket events on its own threads, and HTTP requests (Person 2's
 *     REST handler, which also calls sendToUser) run on other threads. All of them
 *     touch this registry at the same time.
 *   - ConcurrentHashMap: many threads can read and write the map safely.
 *   - ConcurrentHashMap.newKeySet(): a thread-safe Set, so we can loop over a user's
 *     connections while another thread adds or removes one, without a
 *     ConcurrentModificationException.
 *   - compute / computeIfPresent: run "read the set, change it, maybe delete it" as
 *     ONE atomic step for that userId. Without that, this race can happen:
 *       thread A sees the set is empty and is about to delete it,
 *       thread B adds a new connection to that same set,
 *       thread A deletes the set -> B's connection is lost.
 *   - Sending: Jetty throws if two threads send on the same socket at the same time
 *     (e.g. a message push and an ack). So every send goes through safeSend(),
 *     which locks on that connection's Jetty session.
 */
public class ConnectionRegistry {

    /** The key WebSocketHandler uses to store the userId on a connection. */
    public static final String USER_ID_ATTR = "userId";

    private final ConcurrentHashMap<Integer, Set<WsContext>> connectionsByUser = new ConcurrentHashMap<>();

    /** Called once a connection has passed the hello/auth step. */
    public void add(int userId, WsContext ctx) {
        connectionsByUser.compute(userId, (id, set) -> {
            if (set == null) {
                set = ConcurrentHashMap.newKeySet();   // first connection for this user
            }
            set.add(ctx);
            return set;
        });
    }

    /**
     * Called on close and on error. Safe to call twice, or for a connection that never
     * authenticated (it was never added, so there is nothing to remove).
     */
    public void remove(WsContext ctx) {
        Integer userId = ctx.attribute(USER_ID_ATTR);
        if (userId == null) {
            return;   // never passed hello, so it was never in the registry
        }
        connectionsByUser.computeIfPresent(userId, (id, set) -> {
            // Javalin gives every event (connect, message, close) its own context object,
            // but they all share the same underlying Jetty session. So we match on the
            // session, not on the context object itself.
            set.removeIf(c -> c.session == ctx.session);
            return set.isEmpty() ? null : set;   // returning null deletes the map entry
        });
    }

    /**
     * Push a JSON string to every open connection of one user.
     *
     * NEVER throws. MessageRouter calls this right after the message is saved to the DB;
     * if this threw, a message that WAS saved would be reported to the sender as an error.
     * A closed or broken connection is skipped and removed, and delivery continues to the
     * user's other connections (graded: "closed sockets don't disrupt other connections").
     */
    public void sendToUser(int userId, String json) {
        Set<WsContext> set = connectionsByUser.get(userId);
        if (set == null) {
            return;   // user is offline on WebSocket (maybe using HTTP polling) -> nothing to push
        }
        // Looping over a concurrent set while removing from it is safe (no exception).
        for (WsContext ctx : set) {
            if (!safeSend(ctx, json)) {
                // Normally onClose removes it, but the socket can die before onClose runs.
                // Removing it now means we stop trying to send to a dead connection.
                remove(ctx);
            }
        }
    }

    /**
     * Send to ONE connection, safely. Returns true if sent, false if the socket is closed
     * or the send failed. Never throws.
     *
     * Also used by WebSocketHandler for error frames and for the router's replies (acks,
     * replays), so every write to a socket goes through this one lock.
     */
    public boolean safeSend(WsContext ctx, String json) {
        synchronized (ctx.session) {   // one sender at a time per socket
            try {
                if (!ctx.session.isOpen()) {
                    return false;
                }
                ctx.send(json);
                return true;
            } catch (Exception e) {
                // The socket died between isOpen() and send().
                System.err.println("[Registry] send failed: " + e.getMessage());
                return false;
            }
        }
    }

    /** Total open authenticated WebSocket connections, across all users. */
    public int activeConnections() {
        int total = 0;
        for (Set<WsContext> set : connectionsByUser.values()) {
            total += set.size();
        }
        return total;
    }
}
