'use strict';
/*
 * N3xChat relay - a tiny store-and-forward server.
 *
 * What it does:
 *   - Clients "register" with the SHA-256 hash of their public key.
 *   - A sender POSTs an encrypted envelope addressed to a recipient's
 *     key hash.
 *   - A recipient GETs their pending envelopes; the server deletes them
 *     as they are delivered.
 *
 * What it NEVER sees: plaintext messages, private keys, or display names.
 * Envelopes are just { from: keyHash, nonce, ciphertext, ts } - the
 * ciphertext is AES-256-GCM output from the app and is opaque here.
 *
 * Storage is in-memory on purpose for v1: restart = pending envelopes are
 * gone (senders' apps keep their local history; undelivered messages are
 * simply lost). Run it behind HTTPS (a reverse proxy or a host that gives
 * you TLS) before real use - the app expects an https:// relay URL.
 *
 * Run:  node server.js          (PORT env var, default 8787)
 */
const http = require('http');

const PORT = process.env.PORT || 8787;
const MAX_BODY = 256 * 1024;        // bytes per request
const MAX_CIPHERTEXT = 200 * 1000;  // base64 chars per envelope
const MAX_INBOX = 1000;             // envelopes per recipient
const KEY_HASH_RE = /^[0-9a-f]{64}$/;

const inboxes = new Map(); // keyHash -> [envelope]
const knownKeys = new Set();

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

const server = http.createServer((req, res) => {
  const url = new URL(req.url, 'http://localhost');

  if (req.method === 'GET' && url.pathname === '/health') {
    return sendJson(res, 200, { ok: true, service: 'n3xchat-relay', keys: knownKeys.size });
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

  sendJson(res, 404, { error: 'not found' });
});

server.listen(PORT, () => {
  console.log(`n3xchat-relay listening on port ${PORT}`);
});
