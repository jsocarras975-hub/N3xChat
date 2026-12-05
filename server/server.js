'use strict';
/*
 * N3xChat relay - a tiny store-and-forward server.
 *
 * v0.1 routes (unchanged, backward compatible):
 *   - Clients "register" with the SHA-256 hash of their public key.
 *   - A sender POSTs an encrypted envelope addressed to a recipient's
 *     key hash.
 *   - A recipient GETs their pending envelopes; the server deletes them
 *     as they are delivered.
 *
 * v0.2 additions:
 *   - Username directory (OPT-IN): users who choose a username publish
 *     { username, keyHash, pubKey, displayName, bio } so others can find
 *     and add them without an invite code. The relay therefore DOES learn
 *     username/display name/public key for directory users only.
 *   - Public group listings: { groupId, name, topic, creatorKeyHash,
 *     groupKeyB64, members }. The group key is published on purpose so
 *     anyone can join - public groups are NOT private.
 *
 * Storage is in-memory on purpose: restart = pending envelopes, directory
 * entries and public group listings are gone (apps re-register on start).
 * Run it behind HTTPS before real use.
 *
 * Run:  node server.js          (PORT env var, default 8787)
 */
const http = require('http');

const PORT = process.env.PORT || 8787;
const MAX_BODY = 256 * 1024;
const MAX_CIPHERTEXT = 200 * 1000;
const MAX_INBOX = 1000;
const KEY_HASH_RE = /^[0-9a-f]{64}$/;
const USERNAME_RE = /^[a-z0-9_]{3,20}$/;

const inboxes = new Map(); // keyHash -> [envelope]
const knownKeys = new Set();
const directory = new Map(); // username -> {username, keyHash, pubKey, displayName, bio}
const publicGroups = new Map(); // groupId -> {groupId, name, topic, creatorKeyHash, groupKeyB64, members:[{keyHash, displayName}]}
const liveStreams = new Map(); // liveId -> v0.4 live stream record (see /live/* below)
const LIVE_ID_RE = /^[0-9a-f]{16,64}$/;
const LIVE_TTL_MS = 60 * 1000; // streams with no heartbeat for >60s expire
const LIVE_MAX_VIEWERS = 8;    // small-circle mesh Live: hard cap per stream

function sendJson(res, code, obj) {
  const body = JSON.stringify(obj);
  res.writeHead(code, { 'Content-Type': 'application/json' });
  res.end(body);
}

function readJson(req, res, cb) {
  let size = 0;
  const chunks = [];
  req.on('data', (chunk) => {
    size += chunk.length;
    if (size > MAX_BODY) {
      sendJson(res, 413, { error: 'body too large' });
      req.destroy();
      return;
    }
    chunks.push(chunk);
  });
  req.on('end', () => {
    try {
      cb(JSON.parse(Buffer.concat(chunks).toString('utf8') || '{}'));
    } catch {
      sendJson(res, 400, { error: 'invalid json' });
    }
  });
  req.on('error', () => {});
}

function cleanStr(v, max) {
  return typeof v === 'string' ? v.slice(0, max) : '';
}

const server = http.createServer((req, res) => {
  const url = new URL(req.url, 'http://localhost');

  if (req.method === 'GET' && url.pathname === '/health') {
    return sendJson(res, 200, { ok: true, service: 'n3xchat-relay', keys: knownKeys.size, directory: directory.size, publicGroups: publicGroups.size, live: liveStreams.size });
  }

  if (req.method === 'POST' && url.pathname === '/register') {
    return readJson(req, res, (body) => {
      if (!KEY_HASH_RE.test(body.keyHash || '')) {
        return sendJson(res, 400, { error: 'keyHash must be a sha256 hex string' });
      }
      knownKeys.add(body.keyHash);
      if (!inboxes.has(body.keyHash)) inboxes.set(body.keyHash, []);
      sendJson(res, 200, { ok: true });
    });
  }

  if (req.method === 'POST' && url.pathname === '/send') {
    return readJson(req, res, (body) => {
      const { to, from, nonce, ciphertext } = body;
      if (!KEY_HASH_RE.test(to || '') || !KEY_HASH_RE.test(from || '')) {
        return sendJson(res, 400, { error: 'to/from must be sha256 hex strings' });
      }
      if (typeof nonce !== 'string' || typeof ciphertext !== 'string' ||
          nonce.length === 0 || ciphertext.length === 0 ||
          ciphertext.length > MAX_CIPHERTEXT) {
        return sendJson(res, 400, { error: 'bad envelope' });
      }
      if (!inboxes.has(to)) inboxes.set(to, []);
      const box = inboxes.get(to);
      if (box.length >= MAX_INBOX) {
        return sendJson(res, 429, { error: 'inbox full' });
      }
      box.push({ from, nonce, ciphertext, ts: Date.now() });
      sendJson(res, 200, { ok: true });
    });
  }

  const inboxMatch = url.pathname.match(/^\/inbox\/([0-9a-f]{64})$/);
  if (req.method === 'GET' && inboxMatch) {
    const keyHash = inboxMatch[1];
    const messages = inboxes.get(keyHash) || [];
    inboxes.set(keyHash, []); // delete on fetch
    return sendJson(res, 200, { messages });
  }

  // ---- v0.2: username directory ----
  if (req.method === 'POST' && url.pathname === '/directory/register') {
    return readJson(req, res, (body) => {
      const username = cleanStr(body.username, 20).toLowerCase();
      if (!USERNAME_RE.test(username)) {
        return sendJson(res, 400, { error: 'username must match ^[a-z0-9_]{3,20}$' });
      }
      if (!KEY_HASH_RE.test(body.keyHash || '')) {
        return sendJson(res, 400, { error: 'keyHash must be a sha256 hex string' });
      }
      if (typeof body.pubKey !== 'string' || body.pubKey.length === 0 || body.pubKey.length > 200) {
        return sendJson(res, 400, { error: 'pubKey must be a base64 string' });
      }
      const existing = directory.get(username);
      if (existing && existing.keyHash !== body.keyHash) {
        return sendJson(res, 409, { error: 'username taken' });
      }
      // Bots may publish a command list ([{command, description}]); the app
      // shows these as quick chips in the bot chat. Self-serve: no approval,
      // no allowlist - bot registration works exactly like user registration.
      let commands = [];
      if (Array.isArray(body.commands)) {
        commands = body.commands.slice(0, 20).filter((c) =>
          c && /^[a-z0-9_]{1,32}$/.test(c.command || '')).map((c) => ({
          command: c.command,
          description: cleanStr(c.description, 100),
        }));
      }
      const entry = {
        username,
        keyHash: body.keyHash,
        pubKey: body.pubKey,
        displayName: cleanStr(body.displayName, 60),
        bio: cleanStr(body.bio, 200),
        isBot: body.isBot === true,
        commands,
        ownerKeyHash: KEY_HASH_RE.test(body.ownerKeyHash || '') ? body.ownerKeyHash : '',
      };
      directory.set(username, entry);
      knownKeys.add(body.keyHash);
      sendJson(res, 200, { ok: true, entry });
    });
  }

  // v0.2 BotFather: remove a directory entry. The caller must present the
  // entry's own keyHash (i.e. the bot/user identity itself) - a mismatched
  // keyHash cannot delete someone else's entry.
  if (req.method === 'POST' && url.pathname === '/directory/remove') {
    return readJson(req, res, (body) => {
      const username = cleanStr(body.username, 20).toLowerCase();
      const entry = directory.get(username);
      if (!entry) return sendJson(res, 404, { error: 'not found' });
      if (entry.keyHash !== body.keyHash) {
        return sendJson(res, 403, { error: 'keyHash does not match this entry' });
      }
      directory.delete(username);
      sendJson(res, 200, { ok: true });
    });
  }

  if (req.method === 'GET' && url.pathname === '/directory/lookup') {
    const username = (url.searchParams.get('username') || '').toLowerCase();
    const entry = directory.get(username);
    if (!entry) return sendJson(res, 404, { error: 'not found' });
    return sendJson(res, 200, { entry });
  }

  // v0.2 bot support: resolve a directory entry by key hash. Bots use this
  // to learn a sender's public key so they can derive the pairwise key and
  // reply. Only directory (opt-in) users can be resolved this way.
  if (req.method === 'GET' && url.pathname === '/directory/byhash') {
    const keyHash = url.searchParams.get('keyHash') || '';
    for (const entry of directory.values()) {
      if (entry.keyHash === keyHash) return sendJson(res, 200, { entry });
    }
    return sendJson(res, 404, { error: 'not found' });
  }

  if (req.method === 'GET' && url.pathname === '/directory/search') {
    const q = (url.searchParams.get('q') || '').toLowerCase();
    if (!q) return sendJson(res, 200, { results: [] });
    const results = [];
    for (const entry of directory.values()) {
      if (entry.username.includes(q) || entry.displayName.toLowerCase().includes(q)) {
        results.push(entry);
        if (results.length >= 20) break;
      }
    }
    return sendJson(res, 200, { results });
  }

  // ---- v0.2: public groups ----
  if (req.method === 'POST' && url.pathname === '/groups/public') {
    return readJson(req, res, (body) => {
      const groupId = cleanStr(body.groupId, 80);
      if (!groupId || typeof body.groupKeyB64 !== 'string' || body.groupKeyB64.length === 0) {
        return sendJson(res, 400, { error: 'groupId and groupKeyB64 required' });
      }
      if (!KEY_HASH_RE.test(body.creatorKeyHash || '')) {
        return sendJson(res, 400, { error: 'creatorKeyHash must be a sha256 hex string' });
      }
      const existing = publicGroups.get(groupId);
      const members = existing ? existing.members : [];
      const group = {
        groupId,
        name: cleanStr(body.name, 80) || (existing ? existing.name : 'Group'),
        topic: cleanStr(body.topic, 80),
        creatorKeyHash: body.creatorKeyHash,
        groupKeyB64: body.groupKeyB64,
        members,
      };
      publicGroups.set(groupId, group);
      sendJson(res, 200, { ok: true, group });
    });
  }

  if (req.method === 'POST' && url.pathname === '/groups/public/join') {
    return readJson(req, res, (body) => {
      const group = publicGroups.get(cleanStr(body.groupId, 80));
      if (!group) return sendJson(res, 404, { error: 'group not found' });
      if (!KEY_HASH_RE.test(body.keyHash || '')) {
        return sendJson(res, 400, { error: 'keyHash must be a sha256 hex string' });
      }
      if (!group.members.some((m) => m.keyHash === body.keyHash)) {
        group.members.push({ keyHash: body.keyHash, displayName: cleanStr(body.displayName, 60) });
      } else {
        const m = group.members.find((x) => x.keyHash === body.keyHash);
        if (m && body.displayName) m.displayName = cleanStr(body.displayName, 60);
      }
      sendJson(res, 200, { ok: true, group });
    });
  }

  if (req.method === 'GET' && url.pathname === '/groups/public') {
    return sendJson(res, 200, { groups: Array.from(publicGroups.values()) });
  }

  // ---- v0.4: Kik Live directory (parity with hosted/worker.js) ----
  // liveKeyB64 is a per-stream AES key generated by the host; it keys the
  // live payload envelopes (docs/PROTOCOL.md). It is visible to anyone who
  // can see the listing, so Live payloads are NOT end-to-end encrypted.
  const liveView = (s) => ({
    liveId: s.liveId,
    hostKeyHash: s.hostKeyHash,
    username: s.username,
    displayName: s.displayName,
    title: s.title,
    visibility: s.visibility,
    groupId: s.groupId,
    liveKeyB64: s.liveKeyB64,
    startedAt: s.startedAt,
    viewerCount: s.viewers.length,
    viewers: s.viewers,
  });
  const getLive = (liveId) => {
    const s = liveStreams.get(liveId);
    if (!s) return null;
    if (Date.now() - s.lastBeat > LIVE_TTL_MS) {
      liveStreams.delete(liveId); // lazily expire
      return null;
    }
    return s;
  };

  if (req.method === 'POST' && url.pathname === '/live/start') {
    return readJson(req, res, (body) => {
      if (!KEY_HASH_RE.test(body.hostKeyHash || '')) {
        return sendJson(res, 400, { error: 'hostKeyHash must be a sha256 hex string' });
      }
      const visibility = body.visibility === 'group' ? 'group' : 'public';
      const groupId = cleanStr(body.groupId, 80);
      if (visibility === 'group' && !groupId) {
        return sendJson(res, 400, { error: 'groupId required for group streams' });
      }
      if (typeof body.liveKeyB64 !== 'string' || body.liveKeyB64.length === 0 || body.liveKeyB64.length > 200) {
        return sendJson(res, 400, { error: 'liveKeyB64 required' });
      }
      let liveId = cleanStr(body.liveId, 64);
      if (!LIVE_ID_RE.test(liveId)) {
        liveId = require('crypto').randomBytes(16).toString('hex');
      }
      const now = Date.now();
      const stream = {
        liveId,
        hostKeyHash: body.hostKeyHash,
        username: cleanStr(body.username, 20).toLowerCase(),
        displayName: cleanStr(body.displayName, 60),
        title: cleanStr(body.title, 80) || 'Live',
        visibility,
        groupId,
        liveKeyB64: body.liveKeyB64,
        startedAt: now,
        lastBeat: now,
        viewers: [],
      };
      liveStreams.set(liveId, stream);
      sendJson(res, 200, { ok: true, liveId, stream: liveView(stream) });
    });
  }

  if (req.method === 'POST' && url.pathname === '/live/heartbeat') {
    return readJson(req, res, (body) => {
      const s = getLive(cleanStr(body.liveId, 64));
      if (!s) return sendJson(res, 404, { error: 'stream not found' });
      if (s.hostKeyHash !== body.hostKeyHash) {
        return sendJson(res, 403, { error: 'hostKeyHash does not match this stream' });
      }
      s.lastBeat = Date.now();
      sendJson(res, 200, { ok: true, viewerCount: s.viewers.length });
    });
  }

  if (req.method === 'POST' && url.pathname === '/live/end') {
    return readJson(req, res, (body) => {
      const s = getLive(cleanStr(body.liveId, 64));
      if (!s) return sendJson(res, 404, { error: 'stream not found' });
      if (s.hostKeyHash !== body.hostKeyHash) {
        return sendJson(res, 403, { error: 'hostKeyHash does not match this stream' });
      }
      liveStreams.delete(s.liveId);
      sendJson(res, 200, { ok: true });
    });
  }

  if (req.method === 'POST' && url.pathname === '/live/join') {
    return readJson(req, res, (body) => {
      if (!KEY_HASH_RE.test(body.viewerKeyHash || '')) {
        return sendJson(res, 400, { error: 'viewerKeyHash must be a sha256 hex string' });
      }
      const s = getLive(cleanStr(body.liveId, 64));
      if (!s) return sendJson(res, 404, { error: 'stream not found' });
      if (body.viewerKeyHash !== s.hostKeyHash &&
          !s.viewers.some((v) => v.keyHash === body.viewerKeyHash)) {
        if (s.viewers.length >= LIVE_MAX_VIEWERS) {
          return sendJson(res, 409, { error: 'stream full', viewerCount: s.viewers.length });
        }
        s.viewers.push({ keyHash: body.viewerKeyHash, displayName: cleanStr(body.displayName, 60) });
      }
      sendJson(res, 200, { ok: true, stream: liveView(s) });
    });
  }

  if (req.method === 'POST' && url.pathname === '/live/leave') {
    return readJson(req, res, (body) => {
      const s = getLive(cleanStr(body.liveId, 64));
      if (!s) return sendJson(res, 404, { error: 'stream not found' });
      s.viewers = s.viewers.filter((v) => v.keyHash !== body.viewerKeyHash);
      sendJson(res, 200, { ok: true, viewerCount: s.viewers.length });
    });
  }

  if (req.method === 'GET' && url.pathname === '/live/list') {
    const groupId = url.searchParams.get('groupId') || '';
    const liveId = url.searchParams.get('liveId') || '';
    const streams = [];
    for (const s of Array.from(liveStreams.values())) {
      if (Date.now() - s.lastBeat > LIVE_TTL_MS) {
        liveStreams.delete(s.liveId); // lazily expire
        continue;
      }
      if (liveId) {
        if (s.liveId === liveId) streams.push(liveView(s));
      } else if (groupId) {
        if (s.visibility === 'group' && s.groupId === groupId) streams.push(liveView(s));
      } else if (s.visibility === 'public') {
        streams.push(liveView(s));
      }
    }
    return sendJson(res, 200, { streams });
  }

  sendJson(res, 404, { error: 'not found' });
});

server.listen(PORT, () => {
  console.log(`n3xchat-relay listening on port ${PORT}`);
});
