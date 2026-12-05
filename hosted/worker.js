'use strict';
/*
 * N3xChat relay - hosted edition (Cloudflare Worker + Durable Object).
 *
 * This is a faithful port of server/server.js (the self-host Node relay)
 * to Cloudflare. Same paths, same request/response JSON, same validation
 * and caps. The only difference is storage: the Node version keeps Maps
 * in process memory (restart = data gone); this version routes every
 * request to a single Durable Object whose SQLite-backed storage is
 * strongly consistent and persistent, so directory entries, public group
 * listings and pending envelopes survive restarts and redeploys, and
 * delete-on-fetch / username-conflict semantics match the Node relay
 * exactly (an earlier KV-backed port failed those checks: KV deletes and
 * writes can take up to a minute to become visible worldwide).
 *
 * Storage layout (Durable Object storage, one key per record):
 *   inbox:{keyHash}   -> JSON array of envelopes {from, nonce, ciphertext, ts}
 *   known:{keyHash}   -> "1" (registered key hashes, for /health counts)
 *   dir:{username}    -> directory entry JSON
 *   dirhash:{keyHash} -> username (index for /directory/byhash)
 *   group:{groupId}   -> public group listing JSON
 *   live:{liveId}     -> live stream record JSON (v0.4 Kik Live)
 */

const MAX_BODY = 256 * 1024;
const MAX_CIPHERTEXT = 200 * 1000;
const MAX_INBOX = 1000;
const KEY_HASH_RE = /^[0-9a-f]{64}$/;
const USERNAME_RE = /^[a-z0-9_]{3,20}$/;
const LIVE_ID_RE = /^[0-9a-f]{16,64}$/;
const LIVE_TTL_MS = 60 * 1000; // streams with no heartbeat for >60s expire
const LIVE_MAX_VIEWERS = 8;    // small-circle mesh Live: hard cap per stream

function json(code, obj) {
  return new Response(JSON.stringify(obj), {
    status: code,
    headers: { 'Content-Type': 'application/json' },
  });
}

function cleanStr(v, max) {
  return typeof v === 'string' ? v.slice(0, max) : '';
}

async function readJson(req) {
  const text = await req.text();
  if (text.length > MAX_BODY) return { tooBig: true };
  try {
    return { body: JSON.parse(text || '{}') };
  } catch {
    return { bad: true };
  }
}

// The relay logic, written against a tiny async store interface so it
// reads almost exactly like server.js. `store` is backed by Durable
// Object storage in RelayDO below.
async function handle(req, store) {
  const url = new URL(req.url);
  const path = url.pathname;

  if (req.method === 'GET' && path === '/health') {
    const [keys, directory, publicGroups, live] = await Promise.all([
      store.count('known:'),
      store.count('dir:'),
      store.count('group:'),
      store.count('live:'),
    ]);
    return json(200, { ok: true, service: 'n3xchat-relay', keys, directory, publicGroups, live });
  }

  if (req.method === 'POST' && path === '/register') {
    const { body, bad, tooBig } = await readJson(req);
    if (tooBig) return json(413, { error: 'body too large' });
    if (bad) return json(400, { error: 'invalid json' });
    if (!KEY_HASH_RE.test(body.keyHash || '')) {
      return json(400, { error: 'keyHash must be a sha256 hex string' });
    }
    await store.put('known:' + body.keyHash, '1');
    const box = await store.getJson('inbox:' + body.keyHash);
    if (!box) await store.put('inbox:' + body.keyHash, '[]');
    return json(200, { ok: true });
  }

  if (req.method === 'POST' && path === '/send') {
    const { body, bad, tooBig } = await readJson(req);
    if (tooBig) return json(413, { error: 'body too large' });
    if (bad) return json(400, { error: 'invalid json' });
    const { to, from, nonce, ciphertext } = body;
    if (!KEY_HASH_RE.test(to || '') || !KEY_HASH_RE.test(from || '')) {
      return json(400, { error: 'to/from must be sha256 hex strings' });
    }
    if (typeof nonce !== 'string' || typeof ciphertext !== 'string' ||
        nonce.length === 0 || ciphertext.length === 0 ||
        ciphertext.length > MAX_CIPHERTEXT) {
      return json(400, { error: 'bad envelope' });
    }
    const box = (await store.getJson('inbox:' + to)) || [];
    if (box.length >= MAX_INBOX) {
      return json(429, { error: 'inbox full' });
    }
    box.push({ from, nonce, ciphertext, ts: Date.now() });
    await store.put('inbox:' + to, JSON.stringify(box));
    return json(200, { ok: true });
  }

  const inboxMatch = path.match(/^\/inbox\/([0-9a-f]{64})$/);
  if (req.method === 'GET' && inboxMatch) {
    const keyHash = inboxMatch[1];
    const messages = (await store.getJson('inbox:' + keyHash)) || [];
    await store.delete('inbox:' + keyHash); // delete on fetch
    return json(200, { messages });
  }

  // ---- username directory ----
  if (req.method === 'POST' && path === '/directory/register') {
    const { body, bad, tooBig } = await readJson(req);
    if (tooBig) return json(413, { error: 'body too large' });
    if (bad) return json(400, { error: 'invalid json' });
    const username = cleanStr(body.username, 20).toLowerCase();
    if (!USERNAME_RE.test(username)) {
      return json(400, { error: 'username must match ^[a-z0-9_]{3,20}$' });
    }
    if (!KEY_HASH_RE.test(body.keyHash || '')) {
      return json(400, { error: 'keyHash must be a sha256 hex string' });
    }
    if (typeof body.pubKey !== 'string' || body.pubKey.length === 0 || body.pubKey.length > 200) {
      return json(400, { error: 'pubKey must be a base64 string' });
    }
    const existing = await store.getJson('dir:' + username);
    if (existing && existing.keyHash !== body.keyHash) {
      return json(409, { error: 'username taken' });
    }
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
    await store.put('dir:' + username, JSON.stringify(entry));
    await store.put('dirhash:' + body.keyHash, username);
    await store.put('known:' + body.keyHash, '1');
    return json(200, { ok: true, entry });
  }

  if (req.method === 'POST' && path === '/directory/remove') {
    const { body, bad, tooBig } = await readJson(req);
    if (tooBig) return json(413, { error: 'body too large' });
    if (bad) return json(400, { error: 'invalid json' });
    const username = cleanStr(body.username, 20).toLowerCase();
    const entry = await store.getJson('dir:' + username);
    if (!entry) return json(404, { error: 'not found' });
    if (entry.keyHash !== body.keyHash) {
      return json(403, { error: 'keyHash does not match this entry' });
    }
    await store.delete('dir:' + username);
    await store.delete('dirhash:' + entry.keyHash);
    return json(200, { ok: true });
  }

  if (req.method === 'GET' && path === '/directory/lookup') {
    const username = (url.searchParams.get('username') || '').toLowerCase();
    const entry = await store.getJson('dir:' + username);
    if (!entry) return json(404, { error: 'not found' });
    return json(200, { entry });
  }

  if (req.method === 'GET' && path === '/directory/byhash') {
    const keyHash = url.searchParams.get('keyHash') || '';
    const username = await store.get('dirhash:' + keyHash);
    if (username) {
      const entry = await store.getJson('dir:' + username);
      if (entry) return json(200, { entry });
    }
    const entries = await store.listJson('dir:', 500);
    for (const entry of entries) {
      if (entry.keyHash === keyHash) return json(200, { entry });
    }
    return json(404, { error: 'not found' });
  }

  if (req.method === 'GET' && path === '/directory/search') {
    const q = (url.searchParams.get('q') || '').toLowerCase();
    if (!q) return json(200, { results: [] });
    const entries = await store.listJson('dir:', 500);
    const results = [];
    for (const entry of entries) {
      if (entry.username.includes(q) || (entry.displayName || '').toLowerCase().includes(q)) {
        results.push(entry);
        if (results.length >= 20) break;
      }
    }
    return json(200, { results });
  }

  // ---- public groups ----
  if (req.method === 'POST' && path === '/groups/public') {
    const { body, bad, tooBig } = await readJson(req);
    if (tooBig) return json(413, { error: 'body too large' });
    if (bad) return json(400, { error: 'invalid json' });
    const groupId = cleanStr(body.groupId, 80);
    if (!groupId || typeof body.groupKeyB64 !== 'string' || body.groupKeyB64.length === 0) {
      return json(400, { error: 'groupId and groupKeyB64 required' });
    }
    if (!KEY_HASH_RE.test(body.creatorKeyHash || '')) {
      return json(400, { error: 'creatorKeyHash must be a sha256 hex string' });
    }
    const existing = await store.getJson('group:' + groupId);
    const members = existing ? existing.members : [];
    const group = {
      groupId,
      name: cleanStr(body.name, 80) || (existing ? existing.name : 'Group'),
      topic: cleanStr(body.topic, 80),
      creatorKeyHash: body.creatorKeyHash,
      groupKeyB64: body.groupKeyB64,
      members,
    };
    await store.put('group:' + groupId, JSON.stringify(group));
    return json(200, { ok: true, group });
  }

  if (req.method === 'POST' && path === '/groups/public/join') {
    const { body, bad, tooBig } = await readJson(req);
    if (tooBig) return json(413, { error: 'body too large' });
    if (bad) return json(400, { error: 'invalid json' });
    const group = await store.getJson('group:' + cleanStr(body.groupId, 80));
    if (!group) return json(404, { error: 'group not found' });
    if (!KEY_HASH_RE.test(body.keyHash || '')) {
      return json(400, { error: 'keyHash must be a sha256 hex string' });
    }
    const found = group.members.find((m) => m.keyHash === body.keyHash);
    if (!found) {
      group.members.push({ keyHash: body.keyHash, displayName: cleanStr(body.displayName, 60) });
    } else if (body.displayName) {
      found.displayName = cleanStr(body.displayName, 60);
    }
    await store.put('group:' + group.groupId, JSON.stringify(group));
    return json(200, { ok: true, group });
  }

  if (req.method === 'GET' && path === '/groups/public') {
    const groups = await store.listJson('group:', 500);
    return json(200, { groups });
  }

  // ---- v0.4: Kik Live directory ----
  // A stream record: { liveId, hostKeyHash, username, displayName, title,
  // visibility ("public"|"group"), groupId, liveKeyB64, startedAt,
  // lastBeat, viewers: [{keyHash, displayName}] }.
  // liveKeyB64 is a per-stream AES key the host generates; it keys the
  // live_chat / live_offer / live_answer / live_ice / live_react envelope
  // payloads (see docs/PROTOCOL.md). It is handed to anyone who can see
  // the listing, so Live payloads are NOT end-to-end encrypted - the docs
  // and the app say so plainly. WebRTC media itself is DTLS-encrypted in
  // transit by the WebRTC stack.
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
  const liveFresh = (s) => s && (Date.now() - s.lastBeat) <= LIVE_TTL_MS;
  async function getLive(liveId) {
    const s = await store.getJson('live:' + liveId);
    if (!s) return null;
    if (!liveFresh(s)) {
      await store.delete('live:' + liveId); // lazily expire
      return null;
    }
    return s;
  }

  if (req.method === 'POST' && path === '/live/start') {
    const { body, bad, tooBig } = await readJson(req);
    if (tooBig) return json(413, { error: 'body too large' });
    if (bad) return json(400, { error: 'invalid json' });
    if (!KEY_HASH_RE.test(body.hostKeyHash || '')) {
      return json(400, { error: 'hostKeyHash must be a sha256 hex string' });
    }
    const visibility = body.visibility === 'group' ? 'group' : 'public';
    const groupId = cleanStr(body.groupId, 80);
    if (visibility === 'group' && !groupId) {
      return json(400, { error: 'groupId required for group streams' });
    }
    if (typeof body.liveKeyB64 !== 'string' || body.liveKeyB64.length === 0 || body.liveKeyB64.length > 200) {
      return json(400, { error: 'liveKeyB64 required' });
    }
    let liveId = cleanStr(body.liveId, 64);
    if (!LIVE_ID_RE.test(liveId)) {
      const bytes = new Uint8Array(16);
      crypto.getRandomValues(bytes);
      liveId = Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('');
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
    await store.put('live:' + liveId, JSON.stringify(stream));
    return json(200, { ok: true, liveId, stream: liveView(stream) });
  }

  if (req.method === 'POST' && path === '/live/heartbeat') {
    const { body, bad, tooBig } = await readJson(req);
    if (tooBig) return json(413, { error: 'body too large' });
    if (bad) return json(400, { error: 'invalid json' });
    const s = await getLive(cleanStr(body.liveId, 64));
    if (!s) return json(404, { error: 'stream not found' });
    if (s.hostKeyHash !== body.hostKeyHash) {
      return json(403, { error: 'hostKeyHash does not match this stream' });
    }
    s.lastBeat = Date.now();
    await store.put('live:' + s.liveId, JSON.stringify(s));
    return json(200, { ok: true, viewerCount: s.viewers.length });
  }

  if (req.method === 'POST' && path === '/live/end') {
    const { body, bad, tooBig } = await readJson(req);
    if (tooBig) return json(413, { error: 'body too large' });
    if (bad) return json(400, { error: 'invalid json' });
    const s = await getLive(cleanStr(body.liveId, 64));
    if (!s) return json(404, { error: 'stream not found' });
    if (s.hostKeyHash !== body.hostKeyHash) {
      return json(403, { error: 'hostKeyHash does not match this stream' });
    }
    await store.delete('live:' + s.liveId);
    return json(200, { ok: true });
  }

  if (req.method === 'POST' && path === '/live/join') {
    const { body, bad, tooBig } = await readJson(req);
    if (tooBig) return json(413, { error: 'body too large' });
    if (bad) return json(400, { error: 'invalid json' });
    if (!KEY_HASH_RE.test(body.viewerKeyHash || '')) {
      return json(400, { error: 'viewerKeyHash must be a sha256 hex string' });
    }
    const s = await getLive(cleanStr(body.liveId, 64));
    if (!s) return json(404, { error: 'stream not found' });
    if (body.viewerKeyHash !== s.hostKeyHash &&
        !s.viewers.some((v) => v.keyHash === body.viewerKeyHash)) {
      if (s.viewers.length >= LIVE_MAX_VIEWERS) {
        return json(409, { error: 'stream full', viewerCount: s.viewers.length });
      }
      s.viewers.push({ keyHash: body.viewerKeyHash, displayName: cleanStr(body.displayName, 60) });
      await store.put('live:' + s.liveId, JSON.stringify(s));
    }
    return json(200, { ok: true, stream: liveView(s) });
  }

  if (req.method === 'POST' && path === '/live/leave') {
    const { body, bad, tooBig } = await readJson(req);
    if (tooBig) return json(413, { error: 'body too large' });
    if (bad) return json(400, { error: 'invalid json' });
    const s = await getLive(cleanStr(body.liveId, 64));
    if (!s) return json(404, { error: 'stream not found' });
    const before = s.viewers.length;
    s.viewers = s.viewers.filter((v) => v.keyHash !== body.viewerKeyHash);
    if (s.viewers.length !== before) {
      await store.put('live:' + s.liveId, JSON.stringify(s));
    }
    return json(200, { ok: true, viewerCount: s.viewers.length });
  }

  if (req.method === 'GET' && path === '/live/list') {
    const groupId = url.searchParams.get('groupId') || '';
    const liveId = url.searchParams.get('liveId') || '';
    const all = await store.listJson('live:', 500);
    const streams = [];
    for (const s of all) {
      if (!liveFresh(s)) {
        await store.delete('live:' + s.liveId); // lazily expire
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
    return json(200, { streams });
  }

  return json(404, { error: 'not found' });
}

// Durable Object holding all relay state in its persistent storage.
// A single global instance ("global") serializes every request, which is
// what makes read-modify-write inbox/directory operations exact.
export class RelayDO {
  constructor(ctx, env) {
    const storage = ctx.storage;
    this.store = {
      async get(key) {
        const v = await storage.get(key);
        return v === undefined ? null : v;
      },
      async getJson(key) {
        const v = await storage.get(key);
        if (v === undefined || v === null) return null;
        try { return JSON.parse(v); } catch { return null; }
      },
      async put(key, value) { await storage.put(key, value); },
      async delete(key) { await storage.delete(key); },
      async count(prefix) {
        const map = await storage.list({ prefix });
        return map.size;
      },
      async listJson(prefix, cap) {
        const map = await storage.list({ prefix });
        const out = [];
        for (const v of map.values()) {
          if (out.length >= cap) break;
          try { out.push(JSON.parse(v)); } catch { /* skip */ }
        }
        return out;
      },
    };
  }

  async fetch(req) {
    return handle(req, this.store);
  }
}

export default {
  async fetch(req, env) {
    const id = env.RELAY.idFromName('global');
    const stub = env.RELAY.get(id);
    return stub.fetch(req);
  },
};
