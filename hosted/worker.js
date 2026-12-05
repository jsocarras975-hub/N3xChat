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
 */

const MAX_BODY = 256 * 1024;
const MAX_CIPHERTEXT = 200 * 1000;
const MAX_INBOX = 1000;
const KEY_HASH_RE = /^[0-9a-f]{64}$/;
const USERNAME_RE = /^[a-z0-9_]{3,20}$/;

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
    const [keys, directory, publicGroups] = await Promise.all([
      store.count('known:'),
      store.count('dir:'),
      store.count('group:'),
    ]);
    return json(200, { ok: true, service: 'n3xchat-relay', keys, directory, publicGroups });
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
