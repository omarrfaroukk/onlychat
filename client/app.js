/*
  OnlyChat client: app.js  (Person 3 owns this file)
  =================================================
  Plain JavaScript, no frameworks. Read it top to bottom; it is split into parts:

    PART 1   State         : the variables that remember everything
    PART 2   Login/logout  : get a session_token from the server
    PART 3   Users/groups  : fill the sidebar (avatars, last message, unread)
    PART 4   Messages      : handleMessage (dedupe + pick the right chat) and drawing
    PART 5   Sending       : one send() that works for both protocols
    PART 6   Protocol A    : WebSocket  (+ auto-reconnect + replay)
    PART 7   Protocol B    : HTTP polling
    PART 8   The toggle    : switch between A and B
    PART 9   Look & feel   : light/dark theme, avatars, toast, helpers
    PART 10  Wiring        : connect buttons to functions, start the app

  The 4 golden rules this file follows (the rubric checks them):
    1. Every received message goes through ONE function: handleMessage().
    2. handleMessage() ignores a message whose id it has already seen (DEDUPE).
    3. We remember lastSeenId, and after any disconnect we ask for everything
       after it (REPLAY). So nothing is lost in airplane mode.
    4. Anything a user typed is drawn with textContent, NEVER innerHTML, so
       Arabic, emoji, "\n", "<b>" and quotes all show exactly as typed (and
       no one can inject HTML/JS into other people's screens).
*/

/* =====================================================================
   PART 1: STATE
   ===================================================================== */

// Small helper: $('id') is shorter than document.getElementById('id')
const $ = (id) => document.getElementById(id);

let token = localStorage.getItem('token');            // our "ticket" from the server
let myId = Number(localStorage.getItem('myId'));      // our user id
let myName = localStorage.getItem('myName') || '';    // our username (for the header)

let mode = localStorage.getItem('mode') || 'ws';      // 'ws' or 'http' (the toggle)

let lastSeenId = 0;          // biggest message id we have received (rule 3)
const seenIds = new Set();   // every message id we already have (rule 2)
const chats = {};            // ONE separate chat log per user and per group:
                             //   chats['user:3']  = [msg, msg, ...]
                             //   chats['group:1'] = [msg, msg, ...]
const unread = {};           // unread counters, same keys as chats
const pending = new Map();   // messages we sent but the server has not confirmed yet
const latencyById = new Map();   // message id -> { ms, proto }: how long OUR send took (see confirmSent)
                             //   client_ref -> { client_ref, to, body }
let currentChat = null;      // key of the open chat, e.g. 'user:3', or null

let usersById = {};          // 3 -> 'bob'   (to show names)
let groupsById = {};         // 1 -> { id, name, members }

let ws = null;               // the WebSocket object (Protocol A)
let pollTimer = null;        // the setInterval id (Protocol B)
let reconnectTimer = null;   // the setTimeout id for WebSocket auto-reconnect
let listTimer = null;        // refreshes the users/groups lists now and then
let listsLoaded = false;     // true after the first successful loadLists()
let listsLoading = false;    // true while loadLists() is running (avoid doubles)

const animated = new Set();  // ids of bubbles that already did their "pop" animation

/* =====================================================================
   PART 2: LOGIN / REGISTER / LOGOUT
   ===================================================================== */

/**
 * auth('login') or auth('register')
 * WHAT: sends username + password to POST /api/login or /api/register.
 * WHY:  the server answers with { user_id, session_token }. The token is our
 *       proof of identity for every later request (HTTP and WebSocket).
 *       We keep it in localStorage, so a page refresh does not log us out.
 */
async function auth(kind) {
  const username = $('user').value.trim();
  const password = $('pass').value;
  if (!username || !password) return showLoginError('Type a username and a password.');

  try {
    const res = await fetch('/api/' + kind, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ username, password })   // JSON.stringify, never build JSON by hand
    });
    const data = await res.json().catch(() => ({}));
    if (!res.ok) return showLoginError(data.message || (kind + ' failed (' + res.status + ')'));

    token = data.session_token;
    myId = Number(data.user_id);
    myName = username;
    localStorage.setItem('token', token);
    localStorage.setItem('myId', myId);
    localStorage.setItem('myName', myName);
    $('pass').value = '';
    showChat();
  } catch (e) {
    showLoginError('Cannot reach the server. Is it running?');
  }
}

function showLoginError(text) { $('loginError').textContent = text; }

/**
 * showChat()
 * WHAT: hides the login screen, shows the chat screen, then loads everything.
 * WHY:  it runs after a login AND when the page opens with a saved token.
 */
function showChat() {
  $('login').hidden = true;
  $('chat').hidden = false;
  $('me').textContent = myName;
  paintAvatar($('meAvatar'), myName, false);
  $('mode').value = mode;

  loadCache();          // put back messages we saved earlier (PART 4)
  loadLists();          // users + groups (PART 3)
  clearInterval(listTimer);
  listTimer = setInterval(loadLists, 15000);   // new users/groups appear without refresh
  startTransport();     // start Protocol A or B, whichever the toggle says (PART 8)
}

/**
 * logout()
 * WHAT: forgets the token, stops the network, and shows the login screen.
 * WHY:  also called when the server says our token is no longer valid.
 */
function logout() {
  stopTransport();
  clearInterval(listTimer);
  localStorage.removeItem('token');
  // Forget every saved chat cache: after the next login the server replays
  // the full history anyway (since_id = 0), so nothing is lost.
  Object.keys(localStorage).filter(k => k.startsWith('cache_')).forEach(k => localStorage.removeItem(k));
  token = null;
  location.reload();    // simplest way to wipe all the in-memory state
}

/**
 * api(path, options)
 * WHAT: a small wrapper around fetch() for our REST endpoints.
 * WHY:  every call needs the same things: send JSON, read JSON, and log out
 *       if the server answers 401 (bad/expired token). Writing it once avoids bugs.
 */
async function api(path, options = {}) {
  const res = await fetch(path, {
    ...options,
    headers: { 'Content-Type': 'application/json' }
  });
  if (res.status === 401) { logout(); throw new Error('unauthorized'); }
  if (!res.ok) throw new Error('HTTP ' + res.status);
  return res.json();
}

/* =====================================================================
   PART 3: USERS AND GROUPS (the sidebar)
   ===================================================================== */

/**
 * loadLists()
 * WHAT: GET /api/users and GET /api/groups, then redraw the sidebar.
 * WHY:  the sidebar is how you open a chat. Errors are ignored (offline?):
 *       the next refresh in 15 seconds will try again.
 */
async function loadLists() {
  if (listsLoading) return;
  listsLoading = true;
  try {
    const t = encodeURIComponent(token);
    const users = await api('/api/users?session_token=' + t);
    const groups = await api('/api/groups?session_token=' + t);

    usersById = {};
    users.forEach(u => { usersById[u.id] = u.username; });
    groupsById = {};
    groups.forEach(g => { groupsById[g.id] = g; });

    listsLoaded = true;
    drawSidebar();
    if (currentChat) drawHeader();
  } catch (e) { /* offline: keep the old lists */ }
  finally { listsLoading = false; }
}

/**
 * drawSidebar()
 * WHAT: one row per user (except me) and one per group.
 *       Chats with the newest messages go to the top, like WhatsApp.
 *       The search box hides rows whose name doesn't match.
 * WHY:  every name and preview goes in with textContent (rule 4).
 */
function drawSidebar() {
  const filter = $('search').value.trim().toLowerCase();

  const userKeys = Object.keys(usersById)
    .filter(id => Number(id) !== myId)              // don't list myself
    .map(id => 'user:' + id);
  const groupKeys = Object.keys(groupsById).map(id => 'group:' + id);

  fillList($('users'), userKeys, filter, 'No other users yet');
  fillList($('groups'), groupKeys, filter, 'No groups yet. Tap New.');
}

/** fillList(ul, keys, filter, emptyText): sorts, filters and draws one list. */
function fillList(ul, keys, filter, emptyText) {
  ul.innerHTML = '';     // OK here: we are only EMPTYING the list, not inserting text
  const shown = keys
    .filter(k => chatName(k).toLowerCase().includes(filter))
    .sort((a, b) => lastTs(b) - lastTs(a) || chatName(a).localeCompare(chatName(b)));

  shown.forEach(k => ul.append(makeItem(k)));
  if (shown.length === 0) {
    const li = document.createElement('div');
    li.className = 'list-empty';
    li.textContent = filter ? 'No match' : emptyText;
    ul.append(li);
  }
}

/** lastTs(key): time of the newest message in a chat (0 if none). Used for sorting. */
function lastTs(key) {
  const log = chats[key];
  return log && log.length ? log[log.length - 1].ts || 0 : 0;
}

/**
 * makeItem(key): builds one clickable sidebar row:
 *   [avatar]  name ............ time
 *             last message .... (unread badge)
 */
function makeItem(key) {
  const li = document.createElement('li');
  if (key === currentChat) li.classList.add('active');
  if (unread[key]) li.classList.add('has-unread');

  const isGroup = key.startsWith('group:');
  const avatar = document.createElement('div');
  paintAvatar(avatar, chatName(key), isGroup);

  const log = chats[key] || [];
  const last = log[log.length - 1];

  const name = el('span', 'row-name', chatName(key));
  const time = el('span', 'row-time', last ? shortTime(last.ts) : '');
  let previewText = 'No messages yet';
  if (last) {
    const who = Number(last.from_id) === myId ? 'You: ' : (isGroup ? last.from + ': ' : '');
    previewText = who + last.body.replace(/\s+/g, ' ');   // one line in the preview
  }
  const preview = el('span', 'row-preview', previewText);

  const bottom = el('div', 'row-bottom');
  bottom.append(preview);
  if (unread[key]) bottom.append(el('span', 'badge', String(unread[key])));

  const top = el('div', 'row-top');
  top.append(name, time);
  const main = el('div', 'row-main');
  main.append(top, bottom);

  li.append(avatar, main);
  li.onclick = () => openChat(key);
  return li;
}

/** chatName(key): turns 'user:3' into 'bob' and 'group:1' into 'friends'. */
function chatName(key) {
  const [kind, id] = key.split(':');
  if (kind === 'group') return groupsById[id] ? groupsById[id].name : 'Group ' + id;
  return usersById[id] || 'User ' + id;
}

/**
 * openChat(key)
 * WHAT: remembers which chat is open, clears its unread count, redraws.
 * WHY:  on a phone it also adds the class "chat-open" to <body>; the CSS uses
 *       it to SLIDE the conversation in over the list (drawer-style layout).
 */
function openChat(key) {
  currentChat = key;
  unread[key] = 0;
  $('conversation').classList.remove('empty');
  document.body.classList.add('chat-open');
  drawHeader();
  drawSidebar();
  drawMessages();
  // On a laptop, put the cursor in the text box. (On a phone we don't,
  // because that would pop the keyboard up over the messages.)
  if (window.innerWidth > 700) $('text').focus();
}

/** drawHeader(): avatar, name and a small line under it ("Direct message" / members). */
function drawHeader() {
  const isGroup = currentChat.startsWith('group:');
  $('chatTitle').textContent = chatName(currentChat);
  paintAvatar($('chatAvatar'), chatName(currentChat), isGroup);
  let sub = 'Direct message';
  if (isGroup) {
    const g = groupsById[currentChat.slice(6)];
    if (g) sub = g.members.map(id => Number(id) === myId ? 'You' : (usersById[id] || 'User ' + id)).join(', ');
  }
  $('chatSub').textContent = sub;
}

/** goBack(): the ← button on phones. Slides back to the list. */
function goBack() {
  document.body.classList.remove('chat-open');
  currentChat = null;
  $('text').blur();
  drawSidebar();
}

/**
 * openGroupDialog() + createGroup()
 * WHAT: shows the "New group" popup with one checkable row per user, then
 *       POST /api/groups { session_token, name, members:[ids] }.
 * WHY:  groups are one of our extra features. I add myself to members so the
 *       creator is always in the group (harmless if the server adds me too).
 */
function openGroupDialog() {
  $('groupName').value = '';
  $('groupMembers').innerHTML = '';
  Object.entries(usersById).forEach(([id, name]) => {
    if (Number(id) === myId) return;
    const label = document.createElement('label');
    const avatar = document.createElement('div');
    paintAvatar(avatar, name, false);
    avatar.classList.add('small');
    const box = document.createElement('input');
    box.type = 'checkbox';
    box.value = id;
    label.append(avatar, el('span', '', name), box);
    $('groupMembers').append(label);
  });
  $('groupDialog').showModal();
}

async function createGroup() {
  const name = $('groupName').value.trim();
  const members = [...$('groupMembers').querySelectorAll('input:checked')].map(b => Number(b.value));
  if (!name || members.length === 0) return toast('Give the group a name and pick at least one member.');
  members.push(myId);
  try {
    const data = await api('/api/groups', {
      method: 'POST',
      body: JSON.stringify({ session_token: token, name, members })
    });
    await loadLists();
    openChat('group:' + data.group_id);
    toast('Group "' + name + '" created');
  } catch (e) { toast('Could not create the group.'); }
}

/* =====================================================================
   PART 4: RECEIVING MESSAGES  (the heart of the client)
   ===================================================================== */

/**
 * chatKey(m)
 * WHAT: decides which chat log a message belongs to.
 * WHY:  the rubric wants a SEPARATE log per user and per group.
 *   - group message  (to = 'group:1')            -> 'group:1'
 *   - I sent it      (to = 'user:3')             -> 'user:3' (the person I wrote to)
 *   - someone sent it to me (from_id = 3)        -> 'user:3' (the person who wrote)
 */
function chatKey(m) {
  if (m.to.startsWith('group:')) return m.to;
  if (Number(m.from_id) === myId) return m.to;
  return 'user:' + m.from_id;
}

/**
 * handleMessage(m)   <-- EVERY received message, from BOTH protocols, comes here.
 * m looks like: { id, from, from_id, to, ts, body }
 *
 * WHAT it does, in order:
 *   1. DEDUPE: if we've seen this id, stop. (Replay + live WS, or HTTP + WS,
 *      can deliver the same message twice. The id comes from the database, so
 *      it's the same everywhere: a perfect "have I seen this?" key.)
 *   2. Update lastSeenId, so a future replay starts after this message.
 *   3. Put the message in the right chat log (chatKey).
 *   4. Draw it if that chat is open, otherwise count it as unread.
 */
function handleMessage(m) {
  if (m == null || m.id == null) return;
  if (seenIds.has(m.id)) return;                 // 1. dedupe
  seenIds.add(m.id);

  if (m.id > lastSeenId) lastSeenId = m.id;      // 2. remember progress

  const key = chatKey(m);                        // 3. pick the chat log
  if (!chats[key]) chats[key] = [];
  chats[key].push(m);
  chats[key].sort((a, b) => a.id - b.id);        // ids are in server order

  if (key === currentChat) {                     // 4. draw or count
    drawMessages();
  } else if (Number(m.from_id) !== myId) {
    unread[key] = (unread[key] || 0) + 1;
  }
  drawSidebarSoon();                             // update previews / order / badges

  // Someone we don't know yet (brand-new user or group)? Refresh the lists.
  if (listsLoaded && (!usersById[m.from_id] || (key.startsWith('group:') && !groupsById[key.slice(6)]))) loadLists();

  saveCacheSoon();
}

/** drawSidebarSoon(): a replay of 100 messages redraws the sidebar ONCE, not 100 times. */
let sidebarTimer = null;
function drawSidebarSoon() {
  clearTimeout(sidebarTimer);
  sidebarTimer = setTimeout(drawSidebar, 50);
}

/**
 * drawMessages()
 * WHAT: redraws the open chat: a "Today"/"Yesterday" pill when the day changes,
 *       then each bubble; then our pending ones ("sending...").
 *       Bubbles from the same person within 5 minutes are grouped together
 *       (class "cont"), like in modern chat apps.
 */
function drawMessages() {
  const box = $('msgs');
  const nearBottom = box.scrollHeight - box.scrollTop - box.clientHeight < 120;
  const oldScroll = box.scrollTop;
  box.innerHTML = '';                 // emptying only
  if (!currentChat) return;

  const isGroup = currentChat.startsWith('group:');
  let prev = null;
  (chats[currentChat] || []).forEach(m => {
    if (!prev || dayLabel(prev.ts) !== dayLabel(m.ts)) {
      box.append(el('div', 'day', dayLabel(m.ts)));
      prev = null;                    // a new day always starts a new group
    }
    const cont = prev && prev.from_id === m.from_id && m.ts - prev.ts < 5 * 60 * 1000;
    box.append(makeBubble(m, { cont, isGroup }));
    prev = m;
  });

  pending.forEach(p => {
    if (p.to !== currentChat) return;
    const fake = { from_id: myId, from: myName, body: p.body, ts: Date.now() };
    const cont = prev && Number(prev.from_id) === myId;
    box.append(makeBubble(fake, { cont, isGroup, pending: true, ref: p.client_ref }));
    prev = fake;
  });

  // Jump to the newest message (unless the user scrolled up to read old ones)
  if (nearBottom || box.dataset.chat !== currentChat) box.scrollTop = box.scrollHeight;
  else box.scrollTop = oldScroll;
  box.dataset.chat = currentChat;
}

/**
 * makeBubble(m, opts): one message bubble.
 *   - sender name: only in groups, only on the first bubble of a run
 *   - body: textContent  <-- RULE 4
 *   - time (or a clock icon while sending)
 */
function makeBubble(m, opts) {
  const mine = Number(m.from_id) === myId;
  const div = el('div', 'msg' + (mine ? ' mine' : '') + (opts.cont ? ' cont' : '') + (opts.pending ? ' pending' : ''));

  // Animate only the FIRST time we draw this message (not on every redraw)
  const animKey = opts.pending ? 'p:' + opts.ref : m.id;
  if (!animated.has(animKey)) { animated.add(animKey); div.classList.add('pop'); }

  if (opts.isGroup && !mine && !opts.cont) {
    div.append(el('span', 'sender', m.from));
  }

  const time = el('span', 'time');
  if (opts.pending) {
    time.innerHTML = '<svg viewBox="0 0 24 24"><circle cx="12" cy="12" r="9"/><path d="M12 7v5l3 2"/></svg>';  // our own icon, not user text
    time.title = 'Sending...';
  } else {
    time.textContent = shortTime(m.ts);
    const lat = latencyById.get(m.id);           // only for messages WE sent in this session
    if (lat) {
      const tag = el('span', 'lat', lat.ms + ' ms · ' + lat.proto);
      tag.title = 'Round trip: sent -> server saved it -> confirmation back, over ' + lat.proto;
      time.append(tag);
    }
  }
  div.append(time, el('span', 'body', m.body));   // body = textContent, see el()
  return div;
}

/*
  The CACHE: we keep the messages in localStorage (one cache per user id).
  WHY: after a page refresh we still have the history, and lastSeenId lets us
  ask the server only for NEWER messages (replay since_id = lastSeenId).
*/
// The cache belongs to ONE login session (the token), not just the user id.
// WHY: if the server's database is wiped, user ids and message ids start again
// from 1. A cache keyed by user id would then hold OLD messages with the same
// ids, and the dedupe would wrongly ignore the new ones. A wiped database makes
// our token invalid -> we log out -> the next login has a new token -> new cache.
function cacheKey() { return 'cache_' + token; }

function loadCache() {
  try {
    const saved = JSON.parse(localStorage.getItem(cacheKey()) || '[]');
    saved.forEach(m => animated.add(m.id));   // old messages don't need to "pop"
    saved.forEach(handleMessage);             // same door as every other message
    Object.keys(unread).forEach(k => { unread[k] = 0; });   // old = already read
  } catch (e) { /* broken cache: ignore, replay will rebuild it */ }
}

let saveTimer = null;
function saveCacheSoon() {            // wait a bit, so a replay of 100 messages saves once
  clearTimeout(saveTimer);
  saveTimer = setTimeout(() => {
    const all = Object.values(chats).flat();
    try { localStorage.setItem(cacheKey(), JSON.stringify(all.slice(-2000))); } catch (e) {}
  }, 300);
}

/* =====================================================================
   PART 5: SENDING (one send() for both protocols)
   ===================================================================== */

/**
 * sendMessage()
 * WHAT: takes the typed text, gives it a client_ref, and sends it with the
 *       protocol chosen in the toggle.
 * WHY client_ref: a random id WE create. The server puts it in the "ack", so we
 *       know WHICH of our messages was saved, and if we send the same message
 *       twice (retry after a drop) the server can spot the repeat.
 * WHY pending: if we are offline, the message waits in `pending` and is sent
 *       again automatically when the connection comes back (flushPending).
 */
function sendMessage(event) {
  event.preventDefault();             // stop the <form> from reloading the page
  const body = $('text').value;
  if (!body.trim() || !currentChat) return;

  const msg = { client_ref: makeRef(), to: currentChat, body };
  pending.set(msg.client_ref, msg);
  $('text').value = '';
  growTextarea();
  $('msgs').scrollTop = $('msgs').scrollHeight;
  drawMessages();                     // show it right away as "sending..."
  flushPending();
}

/** makeRef(): crypto.randomUUID only works on https/localhost, so we have a fallback for phones on http://192.168... */
function makeRef() {
  if (window.crypto && crypto.randomUUID) return crypto.randomUUID();
  return Date.now().toString(36) + Math.random().toString(36).slice(2);
}

/**
 * flushPending()
 * WHAT: tries to send every pending message with the current protocol.
 * WHY:  called after sending, after the WebSocket (re)opens, and on every
 *       HTTP poll, so nothing typed while offline is forgotten.
 */
function flushPending() {
  pending.forEach(p => {
    if (mode === 'ws') sendViaWS(p);
    else sendViaHTTP(p);
  });
}

/** confirmSent(p, id, ts): the server saved our message. Move it from pending to the real chat log. */
function confirmSent(p, id, ts) {
  if (!pending.has(p.client_ref)) return;    // already confirmed (a duplicate ack)
  pending.delete(p.client_ref);
  // LATENCY LABEL: time from the moment we sent it (sentAt) until the server
  // confirmed it was saved (ack over WS, or the POST reply over HTTP).
  // This is a full round trip: phone -> server -> database -> phone.
  if (p.sentAt) latencyById.set(id, { ms: Math.round(performance.now() - p.sentAt), proto: p.proto });
  animated.add(id);                   // it already popped in as "sending"; don't pop twice
  handleMessage({ id, from: myName, from_id: myId, to: p.to, ts: ts || Date.now(), body: p.body });
  drawMessages();
}

/* =====================================================================
   PART 6: PROTOCOL A: WEBSOCKET  (one long-lived, two-way connection)
   ===================================================================== */

/**
 * startWS()
 * WHAT: opens ws://<same host>/ws and sets up 4 event handlers.
 *   onopen    -> send "hello" (log in on this connection with our token),
 *                then "replay" since lastSeenId (get what we missed), then
 *                send anything still pending.
 *   onmessage -> the server pushes frames: "msg", "ack" or "error".
 *   onclose   -> the connection died (wifi off, server restart...): try again
 *                in 1.5 s. This is AUTO-RECONNECT. It keeps trying forever.
 *   onerror   -> nothing to do; onclose always follows an error.
 * WHY location.host: the page and the WebSocket are served by the same Javalin
 *   server, so this works on localhost AND on a phone using the laptop's IP.
 */
function startWS() {
  clearTimeout(reconnectTimer);
  const scheme = location.protocol === 'https:' ? 'wss://' : 'ws://';
  ws = new WebSocket(scheme + location.host + '/ws');

  ws.onopen = () => {
    setStatus('Online · WebSocket', true);
    ws.send(JSON.stringify({ type: 'hello', session_token: token }));
    ws.send(JSON.stringify({ type: 'replay', since_id: lastSeenId }));
    flushPending();
    startPing();
  };

  ws.onmessage = (event) => {
    let f;
    try { f = JSON.parse(event.data); } catch (e) { return; }   // ignore garbage
    if (f.type === 'msg') {
      handleMessage(f);
    } else if (f.type === 'ack') {
      const p = pending.get(f.client_ref);
      if (p) confirmSent(p, f.id, f.ts);
    } else if (f.type === 'error') {
      console.warn('Server error:', f.code, f.message);
      if (f.code === 'AUTH_FAILED') logout();                     // token no longer valid
    }
  };

  ws.onclose = () => {
    stopPing();
    setStatus('Offline · reconnecting...', false);
    if (mode === 'ws') reconnectTimer = setTimeout(startWS, 1500); // AUTO-RECONNECT
  };

  ws.onerror = () => { /* onclose will run next and handle it */ };
}

/** stopWS(): closes the socket ON PURPOSE (toggle/logout), so onclose must NOT reconnect. */
function stopWS() {
  clearTimeout(reconnectTimer);
  stopPing();
  if (ws) {
    ws.onclose = null;     // remove the reconnect handler first
    ws.close();
    ws = null;
  }
}

/**
 * startPing() / stopPing(): the KEEP-ALIVE.
 * WHAT: while the WebSocket is open, send {"type":"ping"} every 5 seconds.
 *       The server ignores it (no answer); it only proves "I am still here".
 * WHY:  the server closes a WebSocket that has been silent for 12 s (its idle timeout).
 *   - A phone that is open but quiet keeps pinging, so it is NEVER kicked out.
 *   - A phone that vanishes (airplane mode, tab killed) stops pinging, so the
 *     server notices within ~12 s and the active-connection count goes down.
 *     Without this, a vanished phone looked "connected" for 30 s or more.
 */
let pingTimer = null;

function startPing() {
  stopPing();
  pingTimer = setInterval(() => {
    if (ws && ws.readyState === WebSocket.OPEN) ws.send(JSON.stringify({ type: 'ping' }));
  }, 5000);
}

function stopPing() { clearInterval(pingTimer); pingTimer = null; }

/** sendViaWS(p): only sends if the socket is open. Otherwise p stays pending until onopen. */
function sendViaWS(p) {
  if (ws && ws.readyState === WebSocket.OPEN) {
    p.sentAt = performance.now(); p.proto = 'WS';      // start the latency stopwatch
    ws.send(JSON.stringify({ type: 'send', client_ref: p.client_ref, to: p.to, body: p.body }));
  }
}

/* =====================================================================
   PART 7: PROTOCOL B: HTTP POLLING  (ask "anything new?" every second)
   ===================================================================== */

let polling = false;   // true while a poll request is still travelling

/**
 * pollOnce()
 * WHAT: GET /api/messages?session_token=...&since_id=lastSeenId
 *       and feed every returned message to handleMessage().
 * WHY:  HTTP cannot PUSH to us, so we PULL. since_id=lastSeenId means we only
 *       download what we don't have yet. The same request also acts as the
 *       "replay" after being offline: lastSeenId never moved while we were away.
 *       The `polling` flag stops a slow network from piling up requests.
 */
async function pollOnce() {
  if (polling) return;
  polling = true;
  try {
    const list = await api('/api/messages?session_token=' + encodeURIComponent(token) +
                           '&since_id=' + lastSeenId);
    list.forEach(handleMessage);
    setStatus('Online · HTTP polling', true);
    flushPending();                   // retry anything that failed while offline
  } catch (e) {
    setStatus('Offline · retrying...', false);   // next tick tries again
  } finally {
    polling = false;
  }
}

function startPolling() {
  pollOnce();
  pollTimer = setInterval(pollOnce, 1000);
}

function stopPolling() { clearInterval(pollTimer); pollTimer = null; }

const sendingNow = new Set();   // client_refs with an HTTP POST already on the way

/**
 * sendViaHTTP(p)
 * WHAT: POST /api/messages { session_token, client_ref, to, body } -> { id, ts }
 * WHY:  same message, same database id as the WebSocket path; only the
 *       "envelope" differs. If it fails (offline), p stays pending and the next
 *       poll retries it.
 */
async function sendViaHTTP(p) {
  if (sendingNow.has(p.client_ref)) return;
  sendingNow.add(p.client_ref);
  p.sentAt = performance.now(); p.proto = 'HTTP';      // start the latency stopwatch
  try {
    const data = await api('/api/messages', {
      method: 'POST',
      body: JSON.stringify({ session_token: token, client_ref: p.client_ref, to: p.to, body: p.body })
    });
    confirmSent(p, data.id, data.ts);
  } catch (e) { /* stays pending */ }
  finally { sendingNow.delete(p.client_ref); }
}

/* =====================================================================
   PART 8: THE PROTOCOL TOGGLE
   ===================================================================== */

/** startTransport(): starts whichever protocol `mode` says. */
function startTransport() {
  setStatus('Connecting...', true);
  if (mode === 'ws') startWS();
  else startPolling();
}

/** stopTransport(): stops BOTH, so we never run two at once by accident. */
function stopTransport() {
  stopWS();
  stopPolling();
}

/**
 * switchMode()
 * WHAT: runs when the dropdown changes. Stop the old protocol, start the new one.
 * WHY:  lastSeenId and seenIds are shared, so the new protocol continues exactly
 *       where the old one stopped: no lost and no doubled messages.
 */
function switchMode() {
  mode = $('mode').value;
  localStorage.setItem('mode', mode);
  stopTransport();
  startTransport();
  toast(mode === 'ws' ? 'Switched to WebSocket' : 'Switched to HTTP polling');
}

/** setStatus(text, ok): the line under my name. Green dot online, red dot offline. */
function setStatus(text, ok) {
  $('status').textContent = text;
  $('status').classList.toggle('online', ok && text.startsWith('Online'));
  $('status').classList.toggle('offline', !ok);
}

/* =====================================================================
   PART 9: LOOK & FEEL HELPERS
   ===================================================================== */

/**
 * toggleTheme()
 * WHAT: flips <html data-theme="..."> between "light" and "dark" and saves it.
 * WHY:  styles.css defines every color as a variable, twice (light + dark).
 *       Changing ONE attribute re-colors the whole app instantly.
 */
function toggleTheme() {
  const next = document.documentElement.dataset.theme === 'dark' ? 'light' : 'dark';
  document.documentElement.dataset.theme = next;
  localStorage.setItem('theme', next);
}

// If the user never picked a theme, follow the phone/laptop when IT changes.
matchMedia('(prefers-color-scheme: dark)').addEventListener('change', e => {
  if (!localStorage.getItem('theme')) document.documentElement.dataset.theme = e.matches ? 'dark' : 'light';
});

/**
 * toneOf(name): turns a name into a number 0..4 (one of the 5 avatar "tones"
 * in styles.css, all made from our palette).
 * WHY: the same name ALWAYS gets the same color, on every phone, with no
 *      database column needed. (It's a tiny "hash" function.)
 */
function toneOf(name) {
  let h = 0;
  for (const ch of String(name)) h = (h * 31 + ch.codePointAt(0)) % 1000;
  return h % 5;
}

/** paintAvatar(div, name, isGroup): colored circle (square for groups) with initials. */
function paintAvatar(div, name, isGroup) {
  const words = String(name).trim().split(/\s+/);
  const initials = words.length > 1 ? [...words[0]][0] + [...words[1]][0] : [...String(name)].slice(0, 2).join('');
  div.className = 'avatar tone-' + toneOf(name) + (isGroup ? ' group' : '');
  div.textContent = initials || '?';
}

/** el(tag, className, text): makes an element. Text ALWAYS goes in via textContent (rule 4). */
function el(tag, className, text) {
  const e = document.createElement(tag);
  if (className) e.className = className;
  if (text != null) e.textContent = text;
  return e;
}

/** shortTime(ts): "14:05" for today, "Mon" this week, "09/12" older. */
function shortTime(ts) {
  const d = new Date(ts);
  const now = new Date();
  if (d.toDateString() === now.toDateString()) return d.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });
  if (now - d < 6 * 864e5) return d.toLocaleDateString([], { weekday: 'short' });
  return d.toLocaleDateString([], { day: '2-digit', month: '2-digit' });
}

/** dayLabel(ts): "Today", "Yesterday", or a date, for the separator pills. */
function dayLabel(ts) {
  const d = new Date(ts).toDateString();
  if (d === new Date().toDateString()) return 'Today';
  if (d === new Date(Date.now() - 864e5).toDateString()) return 'Yesterday';
  return new Date(ts).toLocaleDateString([], { weekday: 'long', day: 'numeric', month: 'long' });
}

/** toast(text): a small message that slides up from the bottom for 2.5 s. */
let toastTimer = null;
function toast(text) {
  $('toast').textContent = text;
  $('toast').classList.add('show');
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => $('toast').classList.remove('show'), 2500);
}

/** growTextarea(): the text box gets taller as you type more lines (up to a limit in CSS). */
function growTextarea() {
  const t = $('text');
  t.style.height = 'auto';
  t.style.height = t.scrollHeight + 'px';
}

/* =====================================================================
   PART 10: WIRING (connect the page to the functions) + START
   ===================================================================== */

$('loginBtn').onclick = () => auth('login');
$('registerBtn').onclick = () => auth('register');
$('pass').addEventListener('keydown', e => { if (e.key === 'Enter') auth('login'); });
$('user').addEventListener('keydown', e => { if (e.key === 'Enter') $('pass').focus(); });

document.querySelectorAll('.theme-toggle').forEach(b => { b.onclick = toggleTheme; });
$('logoutBtn').onclick = logout;
$('mode').onchange = switchMode;
$('backBtn').onclick = goBack;
$('composer').onsubmit = sendMessage;
$('search').oninput = drawSidebar;

// LAPTOP: Enter sends, Shift+Enter makes a new line.
// PHONE (touch screen): the keyboard's return key makes a new line, and the
// orange button sends. Phones have no Shift+Enter, so this is the only way
// to type multi-line messages (\n) there, which the TA tests.
const isTouch = matchMedia('(pointer: coarse)').matches;
$('text').addEventListener('keydown', e => {
  if (e.key === 'Enter' && !e.shiftKey && !isTouch) { e.preventDefault(); $('composer').requestSubmit(); }
});
$('text').addEventListener('input', growTextarea);

$('newGroupBtn').onclick = openGroupDialog;
$('groupDialog').addEventListener('close', () => {
  if ($('groupDialog').returnValue === 'ok') createGroup();
});

// When the phone gets its network back (airplane mode off), reconnect NOW
// instead of waiting for the next retry.
window.addEventListener('online', () => {
  if (!token) return;
  if (mode === 'ws' && (!ws || ws.readyState !== WebSocket.OPEN)) { stopWS(); startWS(); }
  if (mode === 'http') pollOnce();
});

// START: if we already have a token (page refresh), skip the login screen.
if (token) showChat();
