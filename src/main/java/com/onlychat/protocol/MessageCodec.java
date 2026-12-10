package com.onlychat.protocol;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.onlychat.model.Message;

/**
 * Turns JSON text into objects and back. Used by BOTH protocols.
 *
 * WHY one codec for both protocols:
 *   A message must look identical over WebSocket and HTTP. If each protocol
 *   built its own JSON, they could drift apart (different field names, nulls...).
 *   Everything goes through here, so they can't.
 *
 * WHY not gson.toJson(message) directly:
 *   The Java model uses fromUser / fromUsername / toUser / toGroup, but the wire
 *   format is from / from_id / to:"user:3". toWire() does that mapping by hand.
 */
public final class MessageCodec {

    /**
     * One shared Gson instance (it is thread-safe).
     * disableHtmlEscaping: without it Gson writes '<' as <. That would still
     * decode to the same text, but the raw JSON is easier to read without it.
     */
    public static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private MessageCodec() { /* only static helpers */ }

    // ---- reading ---------------------------------------------------------------

    /** Parse raw JSON text. Anything that is not a JSON object -> BAD_REQUEST. */
    public static JsonObject parse(String raw) {
        if (raw == null) throw ProtocolException.badRequest("empty request");
        JsonElement e;
        try {
            e = JsonParser.parseString(raw);
        } catch (JsonParseException ex) {
            throw ProtocolException.badRequest("invalid JSON");
        }
        if (!e.isJsonObject()) throw ProtocolException.badRequest("expected a JSON object");
        return e.getAsJsonObject();
    }

    /**
     * Read a string field. Returns null if it is missing.
     * A field that exists but is NOT a JSON string (e.g. "body": 5) -> BAD_REQUEST.
     * We reject it instead of converting, so the body is always exactly the text
     * the client sent.
     */
    public static String optionalString(JsonObject o, String key) {
        JsonElement e = o.get(key);
        if (e == null || e.isJsonNull()) return null;
        if (!e.isJsonPrimitive() || !e.getAsJsonPrimitive().isString()) {
            throw ProtocolException.badRequest("'" + key + "' must be a string");
        }
        return e.getAsString();
    }

    /** Like optionalString, but a missing field is also BAD_REQUEST. */
    public static String requireString(JsonObject o, String key) {
        String s = optionalString(o, key);
        if (s == null) throw ProtocolException.badRequest("'" + key + "' is required");
        return s;
    }

    /** Read a whole-number field (e.g. since_id). Missing -> defaultValue. */
    public static long optionalLong(JsonObject o, String key, long defaultValue) {
        JsonElement e = o.get(key);
        if (e == null || e.isJsonNull()) return defaultValue;
        try {
            return e.getAsJsonPrimitive().getAsBigDecimal().longValueExact();
        } catch (RuntimeException ex) {   // not a number, or not a whole number
            throw ProtocolException.badRequest("'" + key + "' must be a whole number");
        }
    }

    // ---- writing ---------------------------------------------------------------

    /** "user:3" or "group:1": the recipient written the way the protocol writes it. */
    public static String wireTo(Message m) {
        return m.isGroupMessage() ? "group:" + m.toGroup : "user:" + m.toUser;
    }

    /** {"type":"msg","id","from","from_id","to","ts","body"}: the same shape for WS pushes and GET /api/messages. */
    public static JsonObject toWire(Message m) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "msg");
        o.addProperty("id", m.id);
        o.addProperty("from", m.fromUsername);
        o.addProperty("from_id", m.fromUser);
        o.addProperty("to", wireTo(m));
        o.addProperty("ts", m.ts);
        o.addProperty("body", m.body);   // stored and sent back exactly as received
        return o;
    }

    /** {"type":"ack","client_ref","id","ts"}: tells the sender "saved, this is its id". */
    public static JsonObject ack(String clientRef, long id, long ts) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "ack");
        o.addProperty("client_ref", clientRef);
        o.addProperty("id", id);
        o.addProperty("ts", ts);
        return o;
    }

    /** {"type":"error","code","message"[, "client_ref"]}. client_ref only if the error is about a send. */
    public static JsonObject error(String code, String message, String clientRef) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "error");
        o.addProperty("code", code);
        o.addProperty("message", message);
        if (clientRef != null) o.addProperty("client_ref", clientRef);
        return o;
    }

    /** Object -> JSON text. */
    public static String encode(Object o) {
        return GSON.toJson(o);
    }
}
