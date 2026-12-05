'use strict';
/*
 * N3xChat Bot API - a dependency-free Node.js SDK for building N3xChat bots.
 *
 * A bot is a normal N3xChat identity (an X25519 keypair) flagged isBot in
 * the directory. The bot program holds its private key, exactly like a
 * phone, so bot chats stay end-to-end encrypted with the same pairwise
 * scheme as the app:
 *
 *   pairwise key = SHA-256( X25519(myPriv, theirPub) )
 *   message      = AES-256-GCM(pairwise key, fresh 12-byte nonce),
 *                  ciphertext bytes = cipher output || 16-byte GCM tag
 *                  (exactly what Java's Cipher.doFinal produces)
 *   keyHash      = hex SHA-256( raw 32-byte public key )
 *   public keys on the wire are base64 of the raw 32 bytes.
 *
 * Identity modes (both self-serve, no approval, no allowlist):
 *   1. Token mode (BotFather):  new Bot({ token })  - token from the app's
 *      "N3x BotFather" chat, format "n3xbot1_" + base64url(JSON).
 *   2. Key-file mode:           new Bot({ relayUrl, username, ... })
 *      generates a keypair on first run and stores it in a local JSON file.
 *
 * See BOT_API.md for the full guide and docs/PROTOCOL.md for the wire spec.
 */
const crypto = require('crypto');
const fs = require('fs');

const GROUP_INVITE_MARKER = '\u0001GROUP_INVITE:';
// v0.3: the hosted N3xChat server. Used when neither the options, the
// bot token, nor the N3XCHAT_RELAY env var specify a relay - bots work
// out of the box with no self-hosted relay (Kik-style). Self-hosters
// override with relayUrl / N3XCHAT_RELAY / a token minted against
// their own relay.
const DEFAULT_RELAY_URL = 'https://n3xchat-relay.n3xuskonc3ptz.workers.dev';
const USERNAME_RE = /^[a-z0-9_]{3,20}$/;

// ---------- low-level crypto (must match app Crypto.kt exactly) ----------

function b64(buf) { return Buffer.from(buf).toString('base64'); }
function unb64(text) { return Buffer.from(String(text).trim(), 'base64'); }
function b64url(buf) { return Buffer.from(buf).toString('base64url'); }

function keyHashOf(pubRaw) {
  return crypto.createHash('sha256').update(pubRaw).digest('hex');
}

function pubKeyObject(pubRaw) {
  return crypto.createPublicKey({
    key: { kty: 'OKP', crv: 'X25519', x: b64url(pubRaw) },
    format: 'jwk',
  });
}

function privKeyObject(privRaw, pubRaw) {
  return crypto.createPrivateKey({
    key: { kty: 'OKP', crv: 'X25519', x: b64url(pubRaw), d: b64url(privRaw) },
    format: 'jwk',
  });
}

function generateKeyPair() {
  const { publicKey, privateKey } = crypto.generateKeyPairSync('x25519');
  const pubJwk = publicKey.export({ format: 'jwk' });
  const privJwk = privateKey.export({ format: 'jwk' });
  return {
    pubRaw: Buffer.from(pubJwk.x, 'base64url'),
    privRaw: Buffer.from(privJwk.d, 'base64url'),
  };
}

function pairwiseKey(myPrivRaw, myPubRaw, theirPubRaw) {
  const shared = crypto.diffieHellman({
    privateKey: privKeyObject(myPrivRaw, myPubRaw),
    publicKey: pubKeyObject(theirPubRaw),
  });
  return crypto.createHash('sha256').update(shared).digest();
}

function aesEncrypt(key, plaintext) {
  const nonce = crypto.randomBytes(12);
  const cipher = crypto.createCipheriv('aes-256-gcm', key, nonce);
  const ct = Buffer.concat([cipher.update(plaintext, 'utf8'), cipher.final()]);
  const tag = cipher.getAuthTag();
  return { nonce, ciphertext: Buffer.concat([ct, tag]) };
}

function aesDecrypt(key, nonce, ciphertextWithTag) {
  const tag = ciphertextWithTag.subarray(ciphertextWithTag.length - 16);
  const ct = ciphertextWithTag.subarray(0, ciphertextWithTag.length - 16);
  const decipher = crypto.createDecipheriv('aes-256-gcm', key, nonce);
  decipher.setAuthTag(tag);
  return Buffer.concat([decipher.update(ct), decipher.final()]).toString('utf8');
}

// ---------- bot tokens (same format the app's BotFather issues) ----------

function makeToken({ username, pubRaw, privRaw, relayUrl }) {
  const json = JSON.stringify({
    v: 1, username, pub: b64(pubRaw), priv: b64(privRaw), relay: relayUrl || '',
  });
  return 'n3xbot1_' + Buffer.from(json, 'utf8').toString('base64url');
}

function parseToken(token) {
  const t = String(token || '').trim();
  if (!t.startsWith('n3xbot1_')) throw new Error('not an n3xbot1_ token');
  const o = JSON.parse(Buffer.from(t.slice('n3xbot1_'.length), 'base64url').toString('utf8'));
  if (!o.username || !o.pub || !o.priv) throw new Error('token is missing fields');
  return { username: o.username, pubRaw: unb64(o.pub), privRaw: unb64(o.priv), relayUrl: o.relay || '' };
}

// ---------- the Bot ----------

class Bot {
  /**
   * Token mode:  new Bot({ token, displayName?, commands?, mentionOnly? })
   * Key-file mode: new Bot({ relayUrl, username, displayName?, bio?,
   *                         commands?, keyFile?, isBot?, mentionOnly? })
   * commands: [{command, description}] published in the directory entry.
   * mentionOnly: SDK-side convenience ONLY (not a platform restriction):
   *   when true, group messages that do not mention @username are not
   *   dispatched to handlers. Default false = full group rights.
   */
  constructor(opts = {}) {
    this.commands = Array.isArray(opts.commands) ? opts.commands : [];
    this.mentionOnly = opts.mentionOnly === true;
    this.isBot = opts.isBot !== false;
    this.bio = opts.bio || '';
    this._handlers = { message: null, callback: null, groupInvite: null };
    this._commandHandlers = new Map();
    this._peers = new Map(); // keyHash -> {pubRaw, username, displayName}
    this._groups = new Map(); // groupId -> {groupId, name, keyRaw, members:[{keyHash,displayName}]}
    this._timer = null;

    if (opts.token) {
      const parsed = parseToken(opts.token);
      this.username = parsed.username;
      this.pubRaw = parsed.pubRaw;
      this.privRaw = parsed.privRaw;
      this.relayUrl = (opts.relayUrl || process.env.N3XCHAT_RELAY || parsed.relayUrl || DEFAULT_RELAY_URL).replace(/\/$/, '');
      this.displayName = opts.displayName || parsed.username;
    } else {
      this.relayUrl = (opts.relayUrl || process.env.N3XCHAT_RELAY || DEFAULT_RELAY_URL).replace(/\/$/, '');
      this.username = (opts.username || '').toLowerCase();
      this.displayName = opts.displayName || this.username;
      const keyFile = opts.keyFile || './bot-key.json';
      if (fs.existsSync(keyFile)) {
        const saved = JSON.parse(fs.readFileSync(keyFile, 'utf8'));
        this.pubRaw = unb64(saved.pub);
        this.privRaw = unb64(saved.priv);
      } else {
        const pair = generateKeyPair();
        this.pubRaw = pair.pubRaw;
        this.privRaw = pair.privRaw;
        fs.writeFileSync(keyFile, JSON.stringify({ pub: b64(this.pubRaw), priv: b64(this.privRaw) }), { mode: 0o600 });
      }
    }
    if (!this.relayUrl) throw new Error('relayUrl could not be resolved');
    if (!USERNAME_RE.test(this.username || '')) throw new Error('username must match ^[a-z0-9_]{3,20}$');
    this.keyHash = keyHashOf(this.pubRaw);
  }

  get publicKeyB64() { return b64(this.pubRaw); }

  /** This bot's token (token mode or not) - treat it like a password. */
  token() {
    return makeToken({ username: this.username, pubRaw: this.pubRaw, privRaw: this.privRaw, relayUrl: this.relayUrl });
  }

  async _post(path, body) {
    const res = await fetch(this.relayUrl + path, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(body),
    });
    return res;
  }

  async _getJson(path) {
    const res = await fetch(this.relayUrl + path);
    if (!res.ok) return null;
    return res.json();
  }

  /** Registers with the relay and (re)publishes the directory entry.
   *  Self-serve: no approval, no allowlist. Throws on a 409 username clash. */
  async register() {
    await this._post('/register', { keyHash: this.keyHash });
    const res = await this._post('/directory/register', {
      username: this.username,
      keyHash: this.keyHash,
      pubKey: this.publicKeyB64,
      displayName: this.displayName,
      bio: this.bio,
      isBot: this.isBot,
      commands: this.commands,
    });
    if (res.status === 409) throw new Error(`username @${this.username} is taken by a different key`);
    if (!res.ok) throw new Error(`directory register failed: HTTP ${res.status}`);
    return this;
  }

  /** Resolves a username or keyHash to a peer (public key), via the directory. */
  async resolvePeer(target) {
    const t = String(target).trim();
    if (/^[0-9a-f]{64}$/.test(t)) {
      if (this._peers.has(t)) return this._peers.get(t);
      const o = await this._getJson('/directory/byhash?keyHash=' + t);
      if (!o || !o.entry) return null;
      return this._cachePeer(o.entry);
    }
    const username = t.replace(/^@/, '').toLowerCase();
    const o = await this._getJson('/directory/lookup?username=' + encodeURIComponent(username));
    if (!o || !o.entry) return null;
    return this._cachePeer(o.entry);
  }

  _cachePeer(entry) {
    const peer = {
      keyHash: entry.keyHash,
      pubRaw: unb64(entry.pubKey),
      username: entry.username || '',
      displayName: entry.displayName || '',
    };
    this._peers.set(peer.keyHash, peer);
    return peer;
  }

  _encryptFor(peer, wireText) {
    const key = pairwiseKey(this.privRaw, this.pubRaw, peer.pubRaw);
    return aesEncrypt(key, wireText);
  }

  async _sendEnvelope(toHash, nonce, ciphertext) {
    const res = await this._post('/send', {
      to: toHash, from: this.keyHash, nonce: b64(nonce), ciphertext: b64(ciphertext),
    });
    return res.ok;
  }

  /**
   * Sends a message to a user/bot (username, @username, or keyHash).
   * opts: { kind: 'text'|'sticker', buttons: [{label, data}] }
   * Plain text with no options is sent as raw text (v0.1-compatible);
   * anything else uses the v0.2 JSON payload the app understands.
   */
  async send(target, text, opts = {}) {
    const peer = await this.resolvePeer(target);
    if (!peer) throw new Error(`cannot resolve recipient: ${target}`);
    let wire;
    if (opts.buttons || (opts.kind && opts.kind !== 'text')) {
      const payload = { kind: opts.kind || 'text', text: String(text) };
      if (opts.buttons) payload.buttons = opts.buttons;
      wire = JSON.stringify(payload);
    } else {
      wire = String(text);
    }
    const sealed = this._encryptFor(peer, wire);
    return this._sendEnvelope(peer.keyHash, sealed.nonce, sealed.ciphertext);
  }

  async sendSticker(target, emoji, opts = {}) {
    return this.send(target, emoji, { ...opts, kind: 'sticker' });
  }

  /** Sends a message to a group this bot belongs to (key learned from the
   *  group invite). Fans out one group-key envelope per member. */
  async sendGroup(groupId, text, opts = {}) {
    const group = this._groups.get(groupId);
    if (!group) throw new Error(`bot is not in group ${groupId}`);
    const payload = JSON.stringify({
      type: 'group', groupId, senderName: this.displayName, senderHash: this.keyHash,
      text: String(text), kind: opts.kind || 'text', ts: Date.now(),
    });
    const sealed = aesEncrypt(group.keyRaw, payload);
    let any = false;
    for (const m of group.members) {
      if (m.keyHash === this.keyHash) continue;
      if (await this._sendEnvelope(m.keyHash, sealed.nonce, sealed.ciphertext)) any = true;
    }
    return any;
  }

  onMessage(fn) { this._handlers.message = fn; return this; }
  onCallback(fn) { this._handlers.callback = fn; return this; }
  onGroupInvite(fn) { this._handlers.groupInvite = fn; return this; }
  command(name, fn) { this._commandHandlers.set(String(name).replace(/^\//, '').toLowerCase(), fn); return this; }

  _shouldDispatchGroup(text) {
    if (!this.mentionOnly) return true;
    return String(text).toLowerCase().includes('@' + this.username);
  }

  async _dispatch(ctx) {
    if (ctx.isGroup && !this._shouldDispatchGroup(ctx.text)) return;
    if (!ctx.isGroup || true) {
      const m = /^\/([a-z0-9_]+)\b\s*([\s\S]*)$/i.exec(ctx.text.trim());
      if (m) {
        const fn = this._commandHandlers.get(m[1].toLowerCase());
        if (fn) {
          ctx.args = m[2] || '';
          ctx.command = m[1].toLowerCase();
          await fn(ctx);
          return;
        }
      }
    }
    if (this._handlers.message) await this._handlers.message(ctx);
  }

  _makeCtx(base) {
    const bot = this;
    return {
      ...base,
      args: '',
      command: null,
      async reply(text, opts = {}) {
        if (base.groupId && base.viaGroupKey) return bot.sendGroup(base.groupId, text, opts);
        return bot.send(base.fromHash, text, opts);
      },
      async replySticker(emoji) {
        if (base.groupId && base.viaGroupKey) return bot.sendGroup(base.groupId, emoji, { kind: 'sticker' });
        return bot.sendSticker(base.fromHash, emoji);
      },
    };
  }

  /** One inbox pass (fetch + decrypt + dispatch). Returns messages handled. */
  async pollOnce() {
    const data = await this._getJson('/inbox/' + this.keyHash);
    const messages = (data && data.messages) || [];
    let handled = 0;
    for (const env of messages) {
      try {
        if (await this._handleEnvelope(env)) handled++;
      } catch {
        // Undecryptable / unknown sender: drop, same as the app.
      }
    }
    return handled;
  }

  async _handleEnvelope(env) {
    const nonce = unb64(env.nonce);
    const ct = unb64(env.ciphertext);

    // 1) Group-key envelopes (groups this bot has joined via invite).
    for (const group of this._groups.values()) {
      let plain = null;
      try { plain = aesDecrypt(group.keyRaw, nonce, ct); } catch { continue; }
      let o = null;
      try { o = JSON.parse(plain); } catch { continue; }
      if (!o || o.type !== 'group' || o.groupId !== group.groupId) continue;
      if (o.senderHash === this.keyHash) return true;
      await this._dispatch(this._makeCtx({
        text: o.text || '', kind: o.kind || 'text',
        fromHash: o.senderHash || env.from, fromName: o.senderName || '',
        isGroup: true, viaGroupKey: true, groupId: group.groupId, groupName: group.name,
      }));
      return true;
    }

    // 2) Pairwise envelopes: need the sender's public key.
    const peer = await this.resolvePeer(env.from);
    if (!peer) return false;
    const key = pairwiseKey(this.privRaw, this.pubRaw, peer.pubRaw);
    const body = aesDecrypt(key, nonce, ct);

    if (body.startsWith(GROUP_INVITE_MARKER)) {
      const o = JSON.parse(body.slice(GROUP_INVITE_MARKER.length));
      const group = {
        groupId: o.groupId,
        name: o.groupName || 'Group',
        keyRaw: unb64(o.groupKeyB64),
        members: Array.isArray(o.members) ? o.members : [],
      };
      this._groups.set(group.groupId, group);
      if (this._handlers.groupInvite) {
        await this._handlers.groupInvite(this._makeCtx({
          text: '', kind: 'text', fromHash: env.from, fromName: peer.displayName,
          isGroup: true, viaGroupKey: true, groupId: group.groupId, groupName: group.name,
        }));
      }
      return true;
    }

    if (body.startsWith('{')) {
      let o = null;
      try { o = JSON.parse(body); } catch { o = null; }
      if (o && o.type === 'callback') {
        if (this._handlers.callback) {
          await this._handlers.callback(this._makeCtx({
            text: '', kind: 'callback', data: o.data || '', label: o.label || '',
            fromHash: env.from, fromName: peer.displayName, isGroup: false, viaGroupKey: false,
          }));
        }
        return true;
      }
      if (o && typeof o.text === 'string') {
        await this._dispatch(this._makeCtx({
          text: o.text, kind: o.kind || 'text', buttons: o.buttons || null,
          fromHash: env.from, fromName: peer.displayName, isGroup: false, viaGroupKey: false,
        }));
        return true;
      }
    }

    // Group copies fanned out by the app arrive as plain pairwise text with
    // a "[Group: name] sender:" prefix - the bot's full-rights group feed.
    const groupCopy = /^\[Group: ([^\]]+)\] ([^:]+): ([\s\S]*)$/.exec(body);
    if (groupCopy) {
      await this._dispatch(this._makeCtx({
        text: groupCopy[3], kind: 'text',
        fromHash: env.from, fromName: groupCopy[2],
        isGroup: true, viaGroupKey: false, groupId: null, groupName: groupCopy[1],
      }));
      return true;
    }

    await this._dispatch(this._makeCtx({
      text: body, kind: 'text',
      fromHash: env.from, fromName: peer.displayName, isGroup: false, viaGroupKey: false,
    }));
    return true;
  }

  /** Starts polling the inbox (default every 5 s). Returns this bot. */
  start(pollMs = 5000) {
    if (this._timer) return this;
    const tick = () => { this.pollOnce().catch(() => {}); };
    tick();
    this._timer = setInterval(tick, pollMs);
    return this;
  }

  stop() {
    if (this._timer) clearInterval(this._timer);
    this._timer = null;
  }
}

module.exports = {
  Bot,
  makeToken,
  parseToken,
  generateKeyPair,
  keyHashOf,
  pairwiseKey,
  aesEncrypt,
  aesDecrypt,
  GROUP_INVITE_MARKER,
};
