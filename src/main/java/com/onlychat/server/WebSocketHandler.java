package com.onlychat.server;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.onlychat.db.AuthService;
import com.onlychat.protocol.MessageRouter;
import io.javalin.websocket.WsConfig;
import io.javalin.websocket.WsContext;
import io.javalin.websocket.WsMessageContext;

/**
 * WebSocketHandler.java  (endpoint: /ws)
 *
 * Connection life cycle:
 *   1. Client connects                 -> unauthenticated, NOT in the registry yet.
 *   2. Client sends {"type":"hello","session_token":"..."}
 *        valid token   -> remember userId on the connection + registry.add()
 *        invalid token -> AUTH_FAILED error frame, then close
 *   3. Every later frame (replay, send, ...) -> handed to Person 2's MessageRouter as the
 *      ORIGINAL raw string, plus a "reply" function that answers this connection only.
 *   4. Close or error                  -> registry.remove()
 *
 * Why a connection only joins the registry AFTER hello:
 *   The registry is "who can receive pushes". An unauthenticated socket must never
 *   receive anyone's messages, so it isn't in there until we know who it is.
 *
 * Why the raw string is passed on untouched:
 *   We parse the frame only to READ "type" and check that it's valid JSON. We never
 *   rebuild the string, so Arabic, quotes, \n, | and \ in message bodies reach the
 *   router exactly as the client sent them.
 */
public class WebSocketHandler {

    private final AuthService auth;
    private final ConnectionRegistry registry;
    private final MessageRouter router;

    public WebSocketHandler(AuthService auth, ConnectionRegistry registry, MessageRouter router) {
        this.auth = auth;
        this.registry = registry;
        this.router = router;
    }

    /** Called from Main: app.ws("/ws", ws -> webSocketHandler.configure(ws)); */
    public void configure(WsConfig ws) {
        ws.onConnect(ctx -> System.out.println("[WS] connected " + ctx.sessionId()));
        ws.onMessage(this::onMessage);
        ws.onClose(ctx -> {
            registry.remove(ctx);
            System.out.println("[WS] closed " + ctx.sessionId() + " (" + ctx.status() + ")");
        });
        ws.onError(ctx -> {
            registry.remove(ctx);
            System.err.println("[WS] error " + ctx.sessionId() + ": " + ctx.error());
        });
    }

    private void onMessage(WsMessageContext ctx) {
        String raw = ctx.message();

        // --- Step 1: is it valid JSON, and is it an object? ---
        JsonObject frame;
        try {
            JsonElement parsed = JsonParser.parseString(raw);
            if (!parsed.isJsonObject()) {
                sendError(ctx, "BAD_REQUEST", "frame must be a JSON object");
                return;   // keep the connection open
            }
            frame = parsed.getAsJsonObject();
        } catch (JsonParseException e) {
            sendError(ctx, "BAD_REQUEST", "invalid JSON");
            return;       // keep the connection open
        }

        String type = readString(frame, "type");

        // userId is stored on the connection after a successful hello; null = not logged in.
        Integer userId = ctx.attribute(ConnectionRegistry.USER_ID_ATTR);

        // --- Step 2: not authenticated yet -> only hello is allowed ---
        if (userId == null) {
            if ("hello".equals(type)) {
                handleHello(ctx, frame);
            } else {
                sendError(ctx, "AUTH_FAILED", "not authenticated: send hello first");
            }
            return;
        }

        // --- Step 3: authenticated ---
        if ("hello".equals(type)) {
            return;   // second hello on an authenticated connection: ignore it
        }
        // The 3rd argument is "how to answer THIS request". Acks, replay results and errors
        // belong to the one connection that asked, not to all of the user's tabs: otherwise
        // every replay from one tab would resend the whole history to every other tab.
        // New messages for other people go through registry.sendToUser() inside the router.
        try {
            router.handleIncoming(userId, raw, reply -> registry.safeSend(ctx, reply));
        } catch (Exception e) {
            // The router's contract is that it never throws (it sends its own error frames).
            // This catch is only a safety net so an unexpected bug can't kill the socket.
            System.err.println("[WS] router failed for user " + userId + ": " + e);
            sendError(ctx, "SERVER_ERROR", "could not process frame");
        }
    }

    private void handleHello(WsContext ctx, JsonObject frame) {
        String token = readString(frame, "session_token");

        Integer userId;
        try {
            userId = auth.validateSession(token);   // returns null if unknown/blank
        } catch (RuntimeException e) {
            // DB problem, NOT a bad token. Don't send AUTH_FAILED (that logs the user out).
            // Close instead; the client auto-reconnects and tries hello again.
            System.err.println("[WS] session check failed: " + e);
            sendError(ctx, "SERVER_ERROR", "could not check session");
            ctx.closeSession(1011, "server error");     // 1011 = internal server error
            return;
        }

        if (userId == null) {
            sendError(ctx, "AUTH_FAILED", "invalid session");
            ctx.closeSession(1008, "invalid session");  // 1008 = policy violation
            return;
        }

        ctx.attribute(ConnectionRegistry.USER_ID_ATTR, userId);
        registry.add(userId, ctx);
        System.out.println("[WS] " + ctx.sessionId() + " authenticated as user " + userId);
    }

    /** Builds {"type":"error","code":...,"message":...}. Gson escapes the strings for us. */
    private void sendError(WsContext ctx, String code, String message) {
        JsonObject err = new JsonObject();
        err.addProperty("type", "error");
        err.addProperty("code", code);
        err.addProperty("message", message);
        registry.safeSend(ctx, err.toString());   // through the registry -> same per-socket lock
    }

    /** Returns frame[key] as a String, or null if it's missing or not a plain value. */
    private static String readString(JsonObject frame, String key) {
        JsonElement value = frame.get(key);
        if (value == null || !value.isJsonPrimitive()) {
            return null;
        }
        return value.getAsString();
    }
}
