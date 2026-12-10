# OnlyChat

A real-time client–server messaging app built for CSEN 503 (Networks, Winter 2026) at the German University in Cairo.

One laptop acts as the server. Each team member connects from their phone's browser to send and receive messages in real time, alone or in groups.

---

## Stack

- **Server** — Java 17, [Javalin 6](https://javalin.io/) (HTTP + WebSocket), SQLite via `sqlite-jdbc`, bcrypt via `jbcrypt`, JSON via Gson
- **Client** — plain HTML / CSS / JavaScript, mobile-first, served as static files by the Java server
- **Build** — Maven (produces a single runnable jar via the shade plugin)

---

## Features

**Core**
- Multiple clients connect simultaneously; the server tracks active connections live.
- Real-time bi-directional messaging with no message loss and no duplication (AUTOINCREMENT ids + dedupe on the client).
- Instant replay when a client comes back from offline: `since_id` → server returns everything the client missed.
- Server exposes live metrics (active connections, throughput, average latency).
- Graceful handling of disconnected sockets; other clients are not affected.

**Two application-layer protocols**
- **WebSocket** with a custom JSON frame format (primary, real-time push).
- **HTTP REST** with client-side polling (fallback / comparison).
- A toggle on the client picks which protocol is active. Both run against the same server simultaneously.

**Two additional features**
- **Registration + persistent storage** — bcrypt-hashed passwords, SQLite-backed message history, full history available on login from any device, survives server restart.
- **Group chat** — any user can create a group of 2+ members; messages sent to a group are delivered to every member and show up in a separate group chat log.

---

## Build and run

Requires **Java 17+** and **Maven**.

```bash
# from the repo root
mvn package

# run
java -jar target/onlychat.jar
```

The server listens on **port 7000** by default and serves both the API and the web client.

### Connecting phones

1. Find the laptop's IP address on the same Wi-Fi network (`ip addr` on Linux, `ipconfig` on Windows, `ifconfig` on macOS).
2. On each phone's browser, open `http://<laptop-ip>:7000` — e.g. `http://192.168.1.42:7000`.
3. Register a username + password, or log in.
4. Start chatting.

> **Tip for the demo:** before the TA slot, confirm every phone can reach the server. Some public Wi-Fi networks block client-to-client traffic (client isolation). A phone hotspot or a home router avoids this.

---

## Repo layout

```
onlychat/
├── pom.xml                        # Maven build file
├── README.md                      # this file
├── docs/
│   └── design.pdf                 # 3-page design document (required deliverable)
├── scripts/
│   ├── perf-test.js               # performance test script (Node.js)
│   └── package.json               # perf-test dependencies
├── client/                        # static web client (served by Javalin)
│   ├── index.html
│   ├── app.js                     # UI + both protocol transports
│   └── styles.css
├── data/                          # created at runtime; holds onlychat.db
└── src/main/java/com/onlychat/
    ├── Main.java                  # Javalin bootstrap
    ├── server/                    # WebSocket handler, connection registry, metrics
    ├── protocol/                  # Message codec, router, REST handler
    ├── db/                        # Database, UserDao, MessageDao, GroupDao, AuthService
    └── model/                     # User, Message, Group POJOs
```

---

## Running the performance tests

The perf script measures end-to-end latency and compares the two protocols.

```bash
cd scripts
npm install              # once, pulls the 'ws' package
node perf-test.js        # with the OnlyChat server running

# or point at a non-local server:
SERVER=http://192.168.1.42:7000 node perf-test.js
```

It prints a summary table that can be pasted straight into the design document.

---

## Smoke tests (database layer)

Each DAO ships with a standalone smoke test. Useful for verifying the data layer without the full server stack:

```bash
java -cp target/onlychat.jar com.onlychat.db.AuthSmokeTest
java -cp target/onlychat.jar com.onlychat.db.MessagingSmokeTest
```

Both should finish with `All ... checks passed.`

---

## Team

- Person 1 — server core, WebSocket, connection registry, metrics
- Person 2 — protocols, message routing, HTTP REST layer
- Person 3 — mobile web client, UI, protocol toggle
- Person 4 — database layer, auth, performance tests, documentation
