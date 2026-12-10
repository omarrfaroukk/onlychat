# OnlyChat — Protocols

OnlyChat speaks two application protocols at the same time, against the same server and the same database:

- **Protocol A: WebSocket** (`ws://<host>:7000/ws`): one long-lived TCP connection. The server **pushes** messages the moment they are saved.
- **Protocol B: HTTP REST** (`/api/*`): short request/response exchanges. The client **pulls** new messages by polling (once per second).

Both run the same server code (`MessageRouter.send()`) and both encode with `MessageCodec`, so a message has the same id, timestamp and JSON shape whichever protocol sent or received it. A sender on HTTP and a receiver on WebSocket can talk to each other.

## Shared rules

- **The database assigns IDs** (SQLite `AUTOINCREMENT`). That is the single source of truth: ids are unique and always increasing.
- **Clients dedupe by `id`**, so getting the same message twice (push + replay, or echoed to the sender) is harmless.
- **`client_ref` makes sends idempotent.** The client creates a random `client_ref` per message and resends it until it gets an ack. The server remembers `(sender, client_ref) → message`, so a resend returns the original id instead of creating a duplicate. This holds across protocols too (a WS send retried over HTTP).
- **Replay with `since_id`.** The client remembers the highest id it has seen. On reconnect (WS) or on every poll (HTTP) it asks for everything with `id > since_id`, in id order, so nothing is lost while offline.
- **The server sets timestamps** (`ts`, Unix milliseconds). Client clocks are never trusted.
- **Visibility.** A user sees direct messages they sent or received, plus messages of groups they belong to.
- **Groups are members only.** Only members can send to a group, and a group message is delivered to every member, including the sender's other devices.
- **Body integrity.** The body is stored and returned exactly as received: never trimmed, escaped or re-encoded. Arabic, quotes, `\n`, `|` and `\` all round-trip. Request bodies are always read as UTF-8 and responses are written as UTF-8.

## Protocol A: WebSocket frames

All frames are JSON text frames with a `type` field.

**Client → server**

| type | fields | meaning |
|---|---|---|
| `hello` | `session_token` | Must be the first frame. Authenticates this connection. |
| `send` | `client_ref`, `to` (`"user:3"` / `"group:1"`), `body` | Send a message. |
| `replay` | `since_id` | Send me every visible message with `id > since_id`. |

**Server → client**

| type | fields | meaning |
|---|---|---|
| `ack` | `client_ref`, `id`, `ts` | Your message was saved with this id. Sent only to the connection that sent it. |
| `msg` | `id`, `from`, `from_id`, `to`, `ts`, `body` | A message, pushed live or as part of a replay. |
| `error` | `code`, `message`, `client_ref` (if the error is about a send) | The request was rejected. The connection stays open. |

- Flow: connect → `hello` → `replay` (catch up) → live `send` / `msg` / `ack`.
- If the token is invalid, the server sends `error AUTH_FAILED` and closes the connection.

## Protocol B: HTTP REST

The token goes in `?session_token=` for GET and in the JSON body for POST. A missing or invalid token returns **401** on every route except register, login and stats.

| method + path | request | response |
|---|---|---|
| `POST /api/register` | `{username, password}` | `{user_id, session_token}` |
| `POST /api/login` | `{username, password}` | `{user_id, session_token}` |
| `GET /api/users` | `?session_token=` | `[{id, username}]` |
| `POST /api/messages` | `{session_token, client_ref, to, body}` | `{id, ts}` (also pushed live to WebSocket receivers) |
| `GET /api/messages` | `?session_token=&since_id=` | `[msg, …]`, same shape as the WS `msg` frame, in id order |
| `POST /api/groups` | `{session_token, name, members:[ids]}` | `{group_id}` (the creator is always a member) |
| `GET /api/groups` | `?session_token=` | `[{id, name, members:[ids]}]`, only groups I'm in |
| `GET /api/stats` | (none) | `{active_connections, http_clients, messages_per_sec, avg_latency_ms, total_messages}` |
Every error body is `{code, message}`.

## Error codes

| code | HTTP | when |
|---|---|---|
| `BAD_REQUEST` | 400 | Invalid JSON, a missing or wrong-type field, `to` not `user:N`/`group:N`, empty body, unknown member id when creating a group |
| `AUTH_FAILED` | 401 | Bad/missing session token, wrong password |
| `NOT_GROUP_MEMBER` | 403 | Sending to a group you're not in (or that doesn't exist) |
| `UNKNOWN_RECIPIENT` | 404 | Sending to a user that doesn't exist |
| `USERNAME_TAKEN` | 409 | Registering a username that exists |
| `INTERNAL` | 500 | Unexpected server/DB failure (logged on the server) |

## WebSocket vs HTTP polling

- **Delivery.** WS pushes over an open connection the instant a message is saved. HTTP only delivers at the next poll, so up to 1 s extra latency.
- **Overhead.** WS makes one TCP + HTTP handshake, then small frames. HTTP sends a full request with headers every second, even when nothing is new.
- **Reliability.** Both catch up with `since_id` after disconnects. HTTP is simpler through proxies and firewalls, because it is stateless.

## Metrics definitions

- active_connections = open WebSocket sockets (per tab).
- http_clients = distinct users who polled GET /api/messages in the last 5 s (per user). HTTP has no per-tab identity, since tabs share one token.
- A user switching protocols can appear in both for up to 5 s. That's expected, because they really used both within that window.
- avg_latency_ms = average since server start. Latency = server receive -> all pushes handed off, counted once per new message (resends of the same client_ref aren't counted).
- messages_per_sec = new messages over the last 10 s / 10 (a decimal).

## Known limits

- The `client_ref` memory lives in RAM: after a server restart, a resend of a message sent before the restart would be stored twice. The fix would be a `UNIQUE(from_user, client_ref)` column in the database.
- That map also grows for as long as the server runs, which is fine for a demo. A real server would expire old entries.
- Session tokens never expire (the project scope says no expiry is needed).
