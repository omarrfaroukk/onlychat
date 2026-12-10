package com.onlychat.model;

/**
 * Message.java
 *
 * One chat message. Carries the sender's username pre-joined (see
 * MessageDao's SELECT) so Person 2's HTTP layer doesn't need a second
 * lookup per message.
 *
 * Exactly one of toUser / toGroup is non-null:
 *   - toUser != null, toGroup == null  -> direct message
 *   - toUser == null, toGroup != null  -> group message
 *
 * `id` is assigned by SQLite AUTOINCREMENT, so it's strictly increasing
 * across the whole table. The client uses it as the dedupe key and as
 * the since-cursor on reconnect.
 *
 * `ts` is Unix milliseconds, server-assigned at save time (matches the
 * shared contract Omar's client expects).
 */
public class Message {
    public final long    id;
    public final int     fromUser;
    public final String  fromUsername;   // joined from users table
    public final Integer toUser;         // null for group messages
    public final Integer toGroup;        // null for direct messages
    public final String  body;
    public final long    ts;             // Unix ms

    public Message(long id, int fromUser, String fromUsername,
                   Integer toUser, Integer toGroup,
                   String body, long ts) {
        this.id = id;
        this.fromUser = fromUser;
        this.fromUsername = fromUsername;
        this.toUser = toUser;
        this.toGroup = toGroup;
        this.body = body;
        this.ts = ts;
    }

    public boolean isGroupMessage()  { return toGroup != null; }
    public boolean isDirectMessage() { return toUser  != null; }

    @Override
    public String toString() {
        return "Message{id=" + id + ", from=" + fromUsername +
               ", to=" + (isGroupMessage() ? ("group:" + toGroup) : ("user:" + toUser)) +
               ", body='" + body + "'}";
    }
}
