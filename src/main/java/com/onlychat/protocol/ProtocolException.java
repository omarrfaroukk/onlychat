package com.onlychat.protocol;

/**
 * A request broke a protocol rule (bad JSON, unknown recipient, not a group member, ...).
 *
 * WHY one exception for both protocols:
 *   MessageRouter.send() is shared by WebSocket and HTTP. It just throws this;
 *   each protocol turns it into its own shape:
 *     - WebSocket -> {"type":"error","code":...,"message":...}
 *     - HTTP      -> status code (httpStatus) + {"code":...,"message":...}
 *   So the rule is written once and both protocols report it the same way.
 */
public class ProtocolException extends RuntimeException {

    public final String code;       // machine-readable, e.g. "NOT_GROUP_MEMBER"
    public final int    httpStatus; // what the HTTP layer answers with

    public ProtocolException(String code, int httpStatus, String message) {
        super(message);
        this.code = code;
        this.httpStatus = httpStatus;
    }

    // ---- the four error codes of the protocol --------------------------------

    public static ProtocolException badRequest(String message) {
        return new ProtocolException("BAD_REQUEST", 400, message);
    }

    public static ProtocolException authFailed(String message) {
        return new ProtocolException("AUTH_FAILED", 401, message);
    }

    public static ProtocolException notGroupMember(String message) {
        return new ProtocolException("NOT_GROUP_MEMBER", 403, message);
    }

    public static ProtocolException unknownRecipient(String message) {
        return new ProtocolException("UNKNOWN_RECIPIENT", 404, message);
    }
}
