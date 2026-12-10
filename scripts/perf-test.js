/*
 * perf-test.js
 *
 * Performance tests for OnlyChat. Measures end-to-end message latency
 * and compares the two application-layer protocols (WebSocket vs HTTP
 * polling) and scalability (2 vs 4 concurrent clients).
 *
 * Runs against the server built by Person 1 + Person 2. Uses the public
 * REST and WebSocket contracts from the shared spec.
 *
 * Prereqs:
 *   - Node.js 18+
 *   - npm install ws   (from inside the scripts/ folder)
 *   - OnlyChat server running (default: http://localhost:7000)
 *
 * Run:
 *   node perf-test.js
 *   # or override the server URL:
 *   SERVER=http://192.168.1.42:7000 node perf-test.js
 *
 * Output: three result blocks + a summary table you can paste straight
 * into docs/design.pdf's Performance Evaluation section.
 */

const WebSocket = require('ws');

const SERVER     = process.env.SERVER || 'http://localhost:7000';
const WS_URL     = SERVER.replace(/^http/, 'ws') + '/ws';
const N_MESSAGES = 30;              // messages per run
const POLL_MS    = 500;             // HTTP polling interval
const BODY       = 'perf-test-message';

// ---- helpers ---------------------------------------------------------------

async function postJson(path, body) {
    const res = await fetch(SERVER + path, {
        method:  'POST',
        headers: {'Content-Type': 'application/json'},
        body:    JSON.stringify(body),
    });
    if (!res.ok) throw new Error(`POST ${path} -> ${res.status} ${await res.text()}`);
    return res.json();
}

async function getJson(path) {
    const res = await fetch(SERVER + path);
    if (!res.ok) throw new Error(`GET ${path} -> ${res.status} ${await res.text()}`);
    return res.json();
}

async function registerUser(prefix) {
    const username = `${prefix}-${Date.now()}-${Math.floor(Math.random() * 1e6)}`;
    return postJson('/api/register', {username, password: 'pw1234pw'});
}

function stats(samples) {
    const sorted = [...samples].sort((a, b) => a - b);
    const sum    = sorted.reduce((a, b) => a + b, 0);
    const avg    = sum / sorted.length;
    const p50    = sorted[Math.floor(sorted.length * 0.5)];
    const p95    = sorted[Math.floor(sorted.length * 0.95)];
    return {
        n:   sorted.length,
        min: sorted[0],
        max: sorted[sorted.length - 1],
        avg: avg,
        p50: p50,
        p95: p95,
    };
}

function fmt(s) {
    return `n=${s.n}  avg=${s.avg.toFixed(1)}ms  min=${s.min}ms  max=${s.max}ms  p50=${s.p50}ms  p95=${s.p95}ms`;
}

async function sleep(ms) { return new Promise(r => setTimeout(r, ms)); }

// ---- WebSocket client wrapper ---------------------------------------------

class WsClient {
    constructor(user) {
        this.user      = user;                       // {user_id, session_token}
        this.ws        = null;
        this.onMessage = null;                       // (msg) => void
    }
    async connect() {
        this.ws = new WebSocket(WS_URL);
        await new Promise((resolve, reject) => {
            this.ws.once('open',  resolve);
            this.ws.once('error', reject);
        });
        this.ws.send(JSON.stringify({type: 'hello', session_token: this.user.session_token}));
        await sleep(100); // give the server a moment to register the session
        this.ws.on('message', raw => {
            let m; try { m = JSON.parse(raw); } catch { return; }
            if (this.onMessage) this.onMessage(m);
        });
    }
    send(toUserId, body) {
        this.ws.send(JSON.stringify({
            type:       'send',
            client_ref: `${this.user.user_id}-${Date.now()}-${Math.random()}`,
            to:         `user:${toUserId}`,
            body:       body,
        }));
    }
    // Send to any target string, e.g. "group:3" (used by the group-chat test).
    sendTo(to, body) {
        this.ws.send(JSON.stringify({
            type:       'send',
            client_ref: `${this.user.user_id}-${Date.now()}-${Math.random()}`,
            to:         to,
            body:       body,
        }));
    }
    close() { if (this.ws) this.ws.close(); }
}

// ---- test 1: WebSocket latency (sender -> receiver round trip) ------------

async function testWsLatency(numClients) {
    // Register `numClients` users and open WebSockets for all of them.
    const users   = await Promise.all(Array.from({length: numClients}, (_, i) => registerUser(`ws${i}`)));
    const clients = users.map(u => new WsClient(u));
    for (const c of clients) await c.connect();

    // Pairs: (0->1, 2->3, ...). Need even count for pairing.
    if (numClients % 2 !== 0) throw new Error('numClients must be even for the latency pairing');
    const pairs = [];
    for (let i = 0; i < numClients; i += 2) pairs.push([clients[i], clients[i + 1]]);

    const samples = [];

    for (let i = 0; i < N_MESSAGES; i++) {
        // Fire one message per pair simultaneously; wait for all receivers.
        const inflight = pairs.map(([sender, receiver]) => new Promise(resolve => {
            const marker = `msg-${i}-${sender.user.user_id}-${Math.random()}`;
            const sentAt = Date.now();
            receiver.onMessage = m => {
                if (m.type === 'msg' && m.body === marker) {
                    samples.push(Date.now() - sentAt);
                    receiver.onMessage = null;
                    resolve();
                }
            };
            sender.send(receiver.user.user_id, marker);
        }));
        await Promise.all(inflight);
    }

    for (const c of clients) c.close();
    return stats(samples);
}

// ---- test 2: HTTP polling latency -----------------------------------------

async function testHttpLatency(numClients) {
    const users = await Promise.all(Array.from({length: numClients}, (_, i) => registerUser(`http${i}`)));
    if (numClients % 2 !== 0) throw new Error('numClients must be even');

    // Each receiver tracks its last-seen message id so it only counts new msgs.
    const lastSeen = new Map(users.map(u => [u.user_id, 0]));
    // Prime lastSeen with current state so pre-existing msgs don't count.
    for (const u of users) {
        const msgs = await getJson(`/api/messages?session_token=${u.session_token}&since_id=0`);
        if (msgs.length) lastSeen.set(u.user_id, Math.max(...msgs.map(m => m.id)));
    }

    const pairs = [];
    for (let i = 0; i < numClients; i += 2) pairs.push([users[i], users[i + 1]]);

    const samples = [];

    for (let i = 0; i < N_MESSAGES; i++) {
        const inflight = pairs.map(async ([sender, receiver]) => {
            const marker = `httpmsg-${i}-${sender.user_id}-${Math.random()}`;
            const sentAt = Date.now();
            await postJson('/api/messages', {
                session_token: sender.session_token,
                client_ref:    `${sender.user_id}-${sentAt}`,
                to:            `user:${receiver.user_id}`,
                body:          marker,
            });

            // Poll until receiver sees it.
            while (true) {
                await sleep(POLL_MS);
                const msgs = await getJson(
                    `/api/messages?session_token=${receiver.session_token}&since_id=${lastSeen.get(receiver.user_id)}`
                );
                const hit = msgs.find(m => m.body === marker);
                if (hit) {
                    samples.push(Date.now() - sentAt);
                    lastSeen.set(receiver.user_id, Math.max(lastSeen.get(receiver.user_id), hit.id));
                    break;
                }
                if (msgs.length) lastSeen.set(receiver.user_id, Math.max(lastSeen.get(receiver.user_id), ...msgs.map(m => m.id)));
            }
        });
        await Promise.all(inflight);
    }

    return stats(samples);
}

// ---- test 3: group chat vs direct message (additional-feature comparison) --
//
// One sender + (numMembers - 1) receivers, all in one group, all on WebSocket.
// Latency = sender's send -> the LAST receiver gets it, i.e. the cost of the
// server fanning one message out to every member. Compare with Metric 1's
// direct-message latency (one receiver).

async function testWsGroupLatency(numMembers) {
    const users   = await Promise.all(Array.from({length: numMembers}, (_, i) => registerUser(`grp${i}`)));
    const {group_id} = await postJson('/api/groups', {
        session_token: users[0].session_token,
        name:          `perf-group-${Date.now()}`,
        members:       users.slice(1).map(u => u.user_id),
    });
    const clients = users.map(u => new WsClient(u));
    for (const c of clients) await c.connect();
    const [sender, ...receivers] = clients;

    const samples = [];
    for (let i = 0; i < N_MESSAGES; i++) {
        const marker = `grpmsg-${i}-${Math.random()}`;
        const sentAt = Date.now();
        const arrivals = receivers.map(r => new Promise(resolve => {
            r.onMessage = m => {
                if (m.type === 'msg' && m.body === marker) { r.onMessage = null; resolve(); }
            };
        }));
        sender.sendTo(`group:${group_id}`, marker);
        await Promise.all(arrivals);              // wait for the slowest member
        samples.push(Date.now() - sentAt);
    }

    for (const c of clients) c.close();
    return stats(samples);
}

// ---- main -----------------------------------------------------------------

async function main() {
    console.log('=== OnlyChat perf tests ===');
    console.log(`Server: ${SERVER}`);
    console.log(`Messages per run: ${N_MESSAGES}`);
    console.log(`HTTP poll interval: ${POLL_MS} ms`);
    console.log();

    // Metric 1 + Metric 3 (scalability): WebSocket latency at 2 and 4 clients.
    console.log('--- [Metric 1] WebSocket latency ---');
    const ws2 = await testWsLatency(2); console.log('2 clients: ' + fmt(ws2));
    const ws4 = await testWsLatency(4); console.log('4 clients: ' + fmt(ws4));
    console.log();

    // Metric 2: HTTP polling latency (compare to WebSocket at same client count).
    console.log('--- [Metric 2] HTTP polling latency (2 clients) ---');
    const http2 = await testHttpLatency(2); console.log('2 clients: ' + fmt(http2));
    console.log();

    // Additional-feature comparison: group fan-out vs direct message.
    console.log('--- [Feature] Group chat latency (WebSocket, 4 members) ---');
    const grp4 = await testWsGroupLatency(4); console.log('4 members: ' + fmt(grp4));
    console.log();

    // Summary table for the PDF.
    console.log('--- Summary (copy into design.pdf) ---');
    console.log('Protocol / Clients  |  Avg latency');
    console.log('--------------------|---------------');
    console.log(`WebSocket   /   2   |  ${ws2.avg.toFixed(1)} ms`);
    console.log(`WebSocket   /   4   |  ${ws4.avg.toFixed(1)} ms`);
    console.log(`HTTP poll   /   2   |  ${http2.avg.toFixed(1)} ms`);
    console.log(`WS group    /   4   |  ${grp4.avg.toFixed(1)} ms  (until all 3 receivers have it)`);
    console.log();
    console.log(`WebSocket is ${(http2.avg / ws2.avg).toFixed(1)}x faster than HTTP polling at 2 clients.`);
    console.log(`Scalability: 2->4 clients changed avg latency by ${((ws4.avg - ws2.avg) / ws2.avg * 100).toFixed(1)}%.`);
}

main().catch(e => { console.error(e); process.exit(1); });
