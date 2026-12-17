package com.onlychat.protocol;

import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.JsonObject;
import com.onlychat.db.GroupDao;
import com.onlychat.db.MessageDao;
import com.onlychat.db.UserDao;
import com.onlychat.model.Message;
import com.onlychat.server.ConnectionRegistry;
import com.onlychat.server.MetricsService;

/**
 * The brain: decides what happens to every message.
 *
 * Two entry points:
 *   - send(...)           : the ONE send path, used by WebSocket AND by POST /api/messages.
 *                           Same validation, same DB write, same push, so ids and behaviour
 *                           are identical whichever protocol the sender uses.
 *   - handleIncoming(...) : WebSocket frames (Person 1's WebSocketHandler calls it after "hello").
 */
public class MessageRouter {

    private static final Logger log = LoggerFactory.getLogger(MessageRouter.class);

    /** "user:3" or "group:12", nothing else. Group 1 = "user" or "group", group 2 = the id. */
    private static final Pattern TO_PATTERN = Pattern.compile("^(user|group):(\\d+)$");

    private final MessageDao messageDao;
    private final UserDao userDao;
    private final GroupDao groupDao;
    private final ConnectionRegistry registry;
    private final MetricsService metrics;

    /**
     * Idempotency: "fromUserId:client_ref" -> the message we already saved for it.
     *
     * WHY: the client resends a message (same client_ref) if it never got the ack,
     * e.g. after a reconnect or a lost HTTP response. Without this map, each resend
     * would be a NEW row with a NEW id, and the receiver would see it twice
     * (deduping by id can't catch it because the ids differ).
     *
     * Option chosen: keep it in memory instead of a UNIQUE column in the DB.
     *   gains: needs no schema change from the DB teammate.
     *   costs: forgotten on server restart, and grows while the server runs
     *          (fine for a course demo; a real server would expire old entries).
     *
     * Key includes the user id so two users can't collide on the same client_ref.
     */
    private final ConcurrentHashMap<String, Message> sentByClientRef = new ConcurrentHashMap<>();

    public MessageRouter(MessageDao messageDao, UserDao userDao, GroupDao groupDao,
                         ConnectionRegistry registry, MetricsService metrics) {
        this.messageDao = messageDao;
        this.userDao = userDao;
        this.groupDao = groupDao;
        this.registry = registry;
        this.metrics = metrics;
    }

    // =========================================================================
    //  The shared send path (WebSocket "send" frames AND POST /api/messages)
    // =========================================================================

    /**
     * Validate, save, push. Returns the saved message (its id and ts go into the ack / HTTP reply).
     * Throws ProtocolException if a rule is broken; each protocol reports it its own way.
     */
    public Message send(int fromUserId, String clientRef, String to, String body) {
        long start = System.nanoTime();

        // 1. Required fields. The body is NOT trimmed or changed in any way.
        if (clientRef == null || clientRef.isEmpty()) throw ProtocolException.badRequest("'client_ref' is required");
        if (body == null || body.isEmpty())           throw ProtocolException.badRequest("'body' is required");

        // 2. Parse "to".
        if (to == null) throw ProtocolException.badRequest("'to' is required");
        Matcher match = TO_PATTERN.matcher(to);
        if (!match.matches()) throw ProtocolException.badRequest("'to' must look like user:3 or group:1");
        boolean isGroup = match.group(1).equals("group");
        int targetId;
        try {
            targetId = Integer.parseInt(match.group(2));
        } catch (NumberFormatException e) {          // digits, but too big for an int
            throw ProtocolException.unknownRecipient("no such " + match.group(1));
        }

        // 3. Check the recipient BEFORE writing: foreign keys are ON, so saving to a
        //    missing user/group would crash inside the DAO as a 500 instead of a clear error.
        if (isGroup) {
            // isMember is false for a group that doesn't exist too, so one check covers both.
            if (!groupDao.isMember(targetId, fromUserId)) {
                throw ProtocolException.notGroupMember("you are not a member of group " + targetId);
            }
        } else if (userDao.findById(targetId) == null) {
            throw ProtocolException.unknownRecipient("no such user " + targetId);
        }

        // 4 + 5. Save once per client_ref.
        // computeIfAbsent runs the save only if the key is new, and it is atomic:
        // two copies of the same message arriving at the same moment can't both insert.
        // If save() throws, nothing is stored in the map, so the client can retry.
        String key = fromUserId + ":" + clientRef;
        boolean[] isNew = { false };
        Message m = sentByClientRef.computeIfAbsent(key, k -> {
            isNew[0] = true;
            return messageDao.save(fromUserId,
                                   isGroup ? null : targetId,
                                   isGroup ? targetId : null,
                                   body);
        });
        if (!isNew[0]) {
            return m;   // a resend: same id, no new row, no second push (receivers already got it)
        }

        // 6. Push to everyone who should see it. Encode ONCE, send the same text to all.
        String frame = MessageCodec.encode(MessageCodec.toWire(m));
        if (isGroup) {
            // all members, including the sender (their other tabs); non-members never get it.
            for (int memberId : groupDao.getMembers(targetId)) {
                registry.sendToUser(memberId, frame);
            }
        } else {
            registry.sendToUser(targetId, frame);
            if (targetId != fromUserId) {             // messaging yourself: don't push twice
                registry.sendToUser(fromUserId, frame); // sender's other tabs/phones
            }
        }

        // 7. Metrics: time from receiving the message until every push was handed off.
        metrics.recordMessage((System.nanoTime() - start) / 1_000_000);

        return m;
    }

    // =========================================================================
    //  WebSocket frames
    // =========================================================================

    /**
     * Called by WebSocketHandler for every frame from an authenticated connection.
     *
     * @param reply sends a frame back to THIS connection only (not all the user's tabs).
     *              WHY: an ack, a replay, or an error is the answer to one connection's
     *              request. A replay from id 0 sent to every tab would resend the whole
     *              history to each of them.
     */
    public void handleIncoming(int userId, String rawJson, Consumer<String> reply) {
        String clientRef = null;   // kept outside the try so an error can still mention it
        try {
            JsonObject frame = MessageCodec.parse(rawJson);
            try {
                clientRef = MessageCodec.optionalString(frame, "client_ref");
            } catch (ProtocolException ignored) {
                // a non-string client_ref: send() below reports it as missing
            }
            String type = MessageCodec.requireString(frame, "type");

            switch (type) {
                case "send" -> {
                    Message m = send(userId, clientRef,
                                     MessageCodec.optionalString(frame, "to"),
                                     MessageCodec.optionalString(frame, "body"));
                    reply.accept(MessageCodec.encode(MessageCodec.ack(clientRef, m.id, m.ts)));
                }
                case "replay" -> {
                    long sinceId = MessageCodec.optionalLong(frame, "since_id", 0);
                    // getForUserSince returns them ordered by id, so the client gets them in order.
                    for (Message m : messageDao.getForUserSince(userId, sinceId)) {
                        reply.accept(MessageCodec.encode(MessageCodec.toWire(m)));
                    }
                }
                case "hello" -> {
                    // already handled by WebSocketHandler before we are called; nothing to do
                }
                case "ping" -> {
                    // client keep-alive every 5 s; nothing to answer
                }
                default -> throw ProtocolException.badRequest("unknown type '" + type + "'");
            }

        } catch (ProtocolException e) {
            reply.accept(MessageCodec.encode(MessageCodec.error(e.code, e.getMessage(), clientRef)));
        } catch (RuntimeException e) {
            // A bug or a DB failure: log it, tell the client, keep the connection alive.
            log.error("Failed to handle frame from user {}", userId, e);
            reply.accept(MessageCodec.encode(MessageCodec.error("INTERNAL", "server error", clientRef)));
        }
    }
}
