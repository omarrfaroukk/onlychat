package com.onlychat.protocol;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.onlychat.db.AuthService;
import com.onlychat.db.GroupDao;
import com.onlychat.db.MessageDao;
import com.onlychat.db.UserDao;
import com.onlychat.model.Group;
import com.onlychat.model.Message;
import com.onlychat.model.User;
import com.onlychat.server.MetricsService;
import io.javalin.Javalin;
import io.javalin.http.Context;
import io.javalin.http.Handler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Protocol B: HTTP REST. Every /api/* route.
 *
 * Same rules as WebSocket: sending goes through MessageRouter.send(), and messages
 * are written with MessageCodec.toWire(). The ONLY difference is the envelope:
 * HTTP can't push, so the client pulls with GET /api/messages?since_id=.
 *
 * WHY Gson by hand instead of ctx.json():
 *   Javalin's ctx.json() needs Jackson, which isn't in the pom. Using our Gson
 *   everywhere also guarantees HTTP and WebSocket produce identical JSON.
 */
public class RestHandler {

    private static final Logger log = LoggerFactory.getLogger(RestHandler.class);

    private final UserDao userDao;
    private final MessageDao messageDao;
    private final GroupDao groupDao;
    private final AuthService auth;
    private final MessageRouter router;
    private final MetricsService metrics;

    public RestHandler(UserDao userDao, MessageDao messageDao, GroupDao groupDao,
                       AuthService auth, MessageRouter router, MetricsService metrics) {
        this.userDao = userDao;
        this.messageDao = messageDao;
        this.groupDao = groupDao;
        this.auth = auth;
        this.router = router;
        this.metrics = metrics;
    }

    /** Called once from Main. */
    public void register(Javalin app) {
        app.post("/api/register", safe(this::registerUser));
        app.post("/api/login",    safe(this::login));
        app.get ("/api/users",    safe(this::listUsers));
        app.post("/api/messages", safe(this::postMessage));
        app.get ("/api/messages", safe(this::getMessages));
        app.post("/api/groups",   safe(this::createGroup));
        app.get ("/api/groups",   safe(this::listGroups));
        app.get ("/api/stats",    safe(this::stats));
    }

    // =========================================================================
    //  Routes
    // =========================================================================

    /** POST /api/register {username, password} -> {user_id, session_token} */
    private void registerUser(Context ctx) {
        JsonObject req = readBody(ctx);
        User u = userDao.register(MessageCodec.requireString(req, "username"),
                                  MessageCodec.requireString(req, "password"));
        respond(ctx, 200, sessionReply(u.id));
    }

    /** POST /api/login {username, password} -> {user_id, session_token} */
    private void login(Context ctx) {
        JsonObject req = readBody(ctx);
        User u = userDao.authenticate(MessageCodec.requireString(req, "username"),
                                      MessageCodec.requireString(req, "password"));
        if (u == null) throw ProtocolException.authFailed("wrong username or password");
        respond(ctx, 200, sessionReply(u.id));
    }

    /** GET /api/users?session_token= -> [{id, username}] */
    private void listUsers(Context ctx) {
        requireUser(ctx.queryParam("session_token"));
        JsonArray out = new JsonArray();
        for (User u : userDao.listUsers()) {
            JsonObject o = new JsonObject();   // only id + username: never leak other fields
            o.addProperty("id", u.id);
            o.addProperty("username", u.username);
            out.add(o);
        }
        respond(ctx, 200, out);
    }

    /** POST /api/messages {session_token, client_ref, to, body} -> {id, ts} */
    private void postMessage(Context ctx) {
        JsonObject req = readBody(ctx);
        int userId = requireUser(MessageCodec.optionalString(req, "session_token"));

        // The SAME send path as a WebSocket "send" frame: same checks, same DB id,
        // and it pushes live to the receivers' WebSocket connections too.
        Message m = router.send(userId,
                                MessageCodec.optionalString(req, "client_ref"),
                                MessageCodec.optionalString(req, "to"),
                                MessageCodec.optionalString(req, "body"));

        JsonObject out = new JsonObject();
        out.addProperty("id", m.id);
        out.addProperty("ts", m.ts);
        respond(ctx, 200, out);
    }

    /** GET /api/messages?session_token=&since_id= -> [msg, ...] in id order. HTTP's version of "replay". */
    private void getMessages(Context ctx) {
        int userId = requireUser(ctx.queryParam("session_token"));
        metrics.recordPoll(userId);   // HTTP has no open connection, so record "this user polled" for http_clients

        long sinceId = 0;
        String raw = ctx.queryParam("since_id");
        if (raw != null && !raw.isEmpty()) {
            try {
                sinceId = Long.parseLong(raw);
            } catch (NumberFormatException e) {
                throw ProtocolException.badRequest("'since_id' must be a whole number");
            }
        }

        JsonArray out = new JsonArray();
        for (Message m : messageDao.getForUserSince(userId, sinceId)) {
            out.add(MessageCodec.toWire(m));   // exactly the shape WebSocket pushes
        }
        respond(ctx, 200, out);
    }

    /** POST /api/groups {session_token, name, members:[ids]} -> {group_id} */
    private void createGroup(Context ctx) {
        JsonObject req = readBody(ctx);
        int userId = requireUser(MessageCodec.optionalString(req, "session_token"));
        String name = MessageCodec.requireString(req, "name");

        // Check every member exists first: with foreign keys ON, a bad id would
        // crash inside the DAO as a 500 instead of a clear 400.
        List<Integer> members = new ArrayList<>();
        JsonElement arr = req.get("members");
        if (arr != null && !arr.isJsonNull()) {
            if (!arr.isJsonArray()) throw ProtocolException.badRequest("'members' must be an array of user ids");
            for (JsonElement e : arr.getAsJsonArray()) {
                if (!e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber()) {
                    throw ProtocolException.badRequest("'members' must be an array of user ids");
                }
                int memberId = e.getAsInt();
                if (userDao.findById(memberId) == null) {
                    throw ProtocolException.badRequest("no such user " + memberId);
                }
                members.add(memberId);
            }
        }

        int groupId = groupDao.create(name, userId, members);   // the DAO always adds the creator
        JsonObject out = new JsonObject();
        out.addProperty("group_id", groupId);
        respond(ctx, 200, out);
    }

    /** GET /api/groups?session_token= -> [{id, name, members:[ids]}] (only groups I'm in) */
    private void listGroups(Context ctx) {
        int userId = requireUser(ctx.queryParam("session_token"));
        JsonArray out = new JsonArray();
        for (Group g : groupDao.listForUser(userId)) {
            JsonObject o = new JsonObject();
            o.addProperty("id", g.id);
            o.addProperty("name", g.name);
            JsonArray ids = new JsonArray();
            for (int id : g.members) ids.add(id);
            o.add("members", ids);
            out.add(o);
        }
        respond(ctx, 200, out);
    }

    /** GET /api/stats -> {active_connections, messages_per_sec, avg_latency_ms, total_messages}. Public, no token. */
    private void stats(Context ctx) {
        Map<String, Object> snapshot = metrics.snapshot();
        respond(ctx, 200, snapshot);
    }

    // =========================================================================
    //  Helpers
    // =========================================================================

    /**
     * Wraps every route so errors become proper HTTP answers instead of a crash page.
     *
     * WHY a wrapper and not app.exception(...): app.exception would change error
     * handling for the whole server (Person 1's routes too). This only affects ours.
     */
    private Handler safe(Handler route) {
        return ctx -> {
            try {
                route.handle(ctx);
            } catch (ProtocolException e) {
                respondError(ctx, e.httpStatus, e.code, e.getMessage());
            } catch (UserDao.UsernameTakenException e) {
                respondError(ctx, 409, "USERNAME_TAKEN", e.getMessage());
            } catch (UserDao.InvalidInputException | MessageDao.InvalidInputException
                     | GroupDao.InvalidInputException e) {
                // Each DAO has its own InvalidInputException class, so we list all three.
                respondError(ctx, 400, "BAD_REQUEST", e.getMessage());
            } catch (Exception e) {
                log.error("Unexpected error on {} {}", ctx.method(), ctx.path(), e);
                respondError(ctx, 500, "INTERNAL", "server error");
            }
        };
    }

    /** Token -> user id, or 401. Used by every route except register / login / stats. */
    private int requireUser(String token) {
        Integer userId = auth.validateSession(token);   // null for missing / blank / unknown token
        if (userId == null) throw ProtocolException.authFailed("invalid or missing session_token");
        return userId;
    }

    /**
     * Read the request body as UTF-8 ourselves.
     * WHY: the client sends "application/json" without a charset, and a wrong default
     * charset would break Arabic text. Bytes -> UTF-8 is always right.
     */
    private JsonObject readBody(Context ctx) {
        return MessageCodec.parse(new String(ctx.bodyAsBytes(), StandardCharsets.UTF_8));
    }

    /** {user_id, session_token}: same reply for register and login. */
    private JsonObject sessionReply(int userId) {
        JsonObject out = new JsonObject();
        out.addProperty("user_id", userId);
        out.addProperty("session_token", auth.createSession(userId));
        return out;
    }

    /** Write JSON as UTF-8 bytes, so the response charset can never garble Arabic. */
    private void respond(Context ctx, int status, Object body) {
        ctx.status(status);
        ctx.contentType("application/json; charset=utf-8");
        ctx.result(MessageCodec.encode(body).getBytes(StandardCharsets.UTF_8));
    }

    /** {"code","message"}: the client shows data.message on the login screen. */
    private void respondError(Context ctx, int status, String code, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("message", message);
        respond(ctx, status, body);
    }
}
