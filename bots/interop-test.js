'use strict';
/*
 * Interop smoke test: proves the Node Bot SDK's crypto matches the app's
 * scheme (Crypto.kt) at the protocol level, through the real relay.
 *
 *   node bots/interop-test.js            (spawns the local self-host relay)
 *   RELAY_URL=https://host node bots/interop-test.js   (hosted relay)
 *
 * It spawns the relay on a scratch port, registers a simulated app user
 * (a second SDK instance with isBot:false - the SDK implements the exact
 * app wire protocol) and a bot, then checks:
 *   1. user -> bot encrypted message decrypts correctly at the bot
 *   2. bot -> user encrypted reply decrypts correctly at the user
 *   3. bot commands (/ping) dispatch
 *   4. bot buttons payload arrives; user callback payload reaches the bot
 *   5. bot token round-trip (makeToken -> new Bot({token}) -> same keyHash)
 *   6. group invite -> bot stores group key -> group-key message decrypts
 *      and dispatches; bot group reply decrypts at the user
 *
 * This is a protocol-level test with two SDK instances. It does NOT prove
 * live phone-to-bot delivery - that needs a real phone running the app.
 */
const { spawn } = require('child_process');
const fs = require('fs');
const os = require('os');
const path = require('path');
const {
  Bot, makeToken, aesEncrypt, unb64Safe,
} = require('./bot-api');
const api = require('./bot-api');

const PORT = 18799;
// RELAY_URL env: test against an already-running relay (e.g. the hosted
// production relay) instead of spawning the local self-host server.
const RELAY = process.env.RELAY_URL || `http://localhost:${PORT}`;
let failures = 0;

function check(name, cond) {
  console.log(`${cond ? 'PASS' : 'FAIL'}  ${name}`);
  if (!cond) failures++;
}

function waitFor(fn, timeoutMs = 20000) {
  return new Promise((resolve, reject) => {
    const t0 = Date.now();
    const tick = async () => {
      try {
        const v = await fn();
        if (v) return resolve(v);
      } catch { /* keep waiting */ }
      if (Date.now() - t0 > timeoutMs) return reject(new Error('timeout'));
      setTimeout(tick, 200);
    };
    tick();
  });
}

async function main() {
  const serverPath = path.join(__dirname, '..', 'server', 'server.js');
  const relay = process.env.RELAY_URL ? null : spawn('node', [serverPath], { env: { ...process.env, PORT: String(PORT) }, stdio: 'pipe' });
  try {
    await waitFor(async () => {
      const r = await fetch(RELAY + '/health');
      return r.ok;
    });

    const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'n3xchat-interop-'));
    const user = new Bot({
      relayUrl: RELAY, username: 'testuser', displayName: 'Test User',
      keyFile: path.join(tmp, 'user-key.json'), isBot: false,
    });
    const bot = new Bot({
      relayUrl: RELAY, username: 'echobot', displayName: 'Echo Bot',
      keyFile: path.join(tmp, 'bot-key.json'),
      commands: [{ command: 'ping', description: 'Replies with pong' }],
    });
    await user.register();
    await bot.register();
    check('both identities registered in directory', true);

    // Bot behavior under test (mirrors example-bot.js).
    const botInbox = [];
    bot.command('ping', async (ctx) => { await ctx.reply('pong'); });
    bot.onCallback(async (ctx) => { botInbox.push({ callback: ctx.data }); await ctx.reply('tapped:' + ctx.data); });
    bot.onMessage(async (ctx) => { botInbox.push(ctx); await ctx.reply('Echo: ' + ctx.text); });

    const userInbox = [];
    user.onMessage(async (ctx) => { userInbox.push(ctx); });
    user.onCallback(async () => {});

    // 1) user -> bot
    await user.send('echobot', 'hello bot');
    await waitFor(async () => { await bot.pollOnce(); return botInbox.length >= 1; });
    check('user -> bot message decrypted by bot', botInbox[0] && botInbox[0].text === 'hello bot');

    // 2) bot -> user (the echo reply)
    await waitFor(async () => { await user.pollOnce(); return userInbox.length >= 1; });
    check('bot -> user reply decrypted by user', userInbox[0] && userInbox[0].text === 'Echo: hello bot');

    // 3) /ping command
    await user.send('echobot', '/ping');
    await waitFor(async () => { await bot.pollOnce(); return true; });
    await waitFor(async () => { await user.pollOnce(); return userInbox.some((m) => m.text === 'pong'); });
    check('/ping command dispatched, pong received', true);

    // 4) buttons + callback
    await bot.send('testuser', 'Pick one:', { buttons: [{ label: 'Red', data: 'color:red' }] });
    await waitFor(async () => { await user.pollOnce(); return userInbox.some((m) => m.buttons && m.buttons[0] && m.buttons[0].data === 'color:red'); });
    check('buttons payload delivered to user', true);
    // User taps the button: callback payload, same JSON the app sends.
    const peer = await user.resolvePeer('echobot');
    const sealedCb = api.aesEncrypt(api.pairwiseKey(user.privRaw, user.pubRaw, peer.pubRaw),
      JSON.stringify({ type: 'callback', data: 'color:red', label: 'Red', from: user.keyHash }));
    await fetch(RELAY + '/send', {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ to: bot.keyHash, from: user.keyHash, nonce: sealedCb.nonce.toString('base64'), ciphertext: sealedCb.ciphertext.toString('base64') }),
    });
    await waitFor(async () => { await bot.pollOnce(); return botInbox.some((m) => m.callback === 'color:red'); });
    check('button callback payload reached bot', true);

    // 5) token round-trip
    const token = makeToken({ username: bot.username, pubRaw: bot.pubRaw, privRaw: bot.privRaw, relayUrl: RELAY });
    const bot2 = new Bot({ token });
    check('token round-trip preserves identity', bot2.keyHash === bot.keyHash && bot2.username === 'echobot' && bot2.relayUrl === RELAY);

    // 6) group invite + group-key message + bot group reply
    const groupKey = api.generateKeyPair().pubRaw; // any 32 random bytes would do; use raw random instead below
    const groupKeyRaw = require('crypto').randomBytes(32);
    void groupKey;
    const groupId = 'testgroup1';
    const members = [
      { keyHash: user.keyHash, displayName: 'Test User', pub: user.publicKeyB64 },
      { keyHash: bot.keyHash, displayName: 'Echo Bot', pub: bot.publicKeyB64 },
    ];
    const invite = api.GROUP_INVITE_MARKER + JSON.stringify({
      type: 'group_invite', groupId, groupName: 'Test Group',
      groupKeyB64: groupKeyRaw.toString('base64'), isPublic: false, topic: '', members,
    });
    const sealedInvite = api.aesEncrypt(api.pairwiseKey(user.privRaw, user.pubRaw, bot.pubRaw), invite);
    await fetch(RELAY + '/send', {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ to: bot.keyHash, from: user.keyHash, nonce: sealedInvite.nonce.toString('base64'), ciphertext: sealedInvite.ciphertext.toString('base64') }),
    });
    const groupSeen = [];
    bot.onMessage(async (ctx) => { if (ctx.isGroup) groupSeen.push(ctx); });
    await waitFor(async () => { await bot.pollOnce(); return bot._groups.has(groupId); });
    check('bot accepted group invite and stored group key', true);

    const payload = JSON.stringify({
      type: 'group', groupId, senderName: 'Test User', senderHash: user.keyHash,
      text: 'hi group', kind: 'text', ts: Date.now(),
    });
    const sealedGroup = aesEncrypt(groupKeyRaw, payload);
    await fetch(RELAY + '/send', {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ to: bot.keyHash, from: user.keyHash, nonce: sealedGroup.nonce.toString('base64'), ciphertext: sealedGroup.ciphertext.toString('base64') }),
    });
    await waitFor(async () => { await bot.pollOnce(); return groupSeen.length >= 1; });
    check('group-key message decrypted + dispatched at bot', groupSeen[0] && groupSeen[0].text === 'hi group');

    // Bot replies into the group; the "user" decrypts with the group key
    // directly (the app does the same via its group key store).
    let groupReplyText = null;
    bot.onMessage(async (ctx) => { if (ctx.isGroup) await ctx.reply('bot group reply'); });
    const payload2 = JSON.stringify({
      type: 'group', groupId, senderName: 'Test User', senderHash: user.keyHash,
      text: 'again', kind: 'text', ts: Date.now(),
    });
    const sealedGroup2 = aesEncrypt(groupKeyRaw, payload2);
    await fetch(RELAY + '/send', {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ to: bot.keyHash, from: user.keyHash, nonce: sealedGroup2.nonce.toString('base64'), ciphertext: sealedGroup2.ciphertext.toString('base64') }),
    });
    await bot.pollOnce();
    // Fetch user's inbox raw and try group-key decrypt (like the app does).
    await waitFor(async () => {
      const r = await fetch(RELAY + '/inbox/' + user.keyHash);
      const data = await r.json();
      for (const env of data.messages || []) {
        try {
          const plain = api.aesDecrypt(groupKeyRaw, Buffer.from(env.nonce, 'base64'), Buffer.from(env.ciphertext, 'base64'));
          const o = JSON.parse(plain);
          if (o.type === 'group' && o.text === 'bot group reply') groupReplyText = o.text;
        } catch { /* not a group envelope */ }
      }
      return groupReplyText;
    });
    check('bot group reply decrypted by user with group key', groupReplyText === 'bot group reply');
    void unb64Safe;
  } finally {
    if (relay) relay.kill();
  }
  console.log(failures === 0 ? '\nALL INTEROP CHECKS PASSED' : `\n${failures} CHECK(S) FAILED`);
  process.exit(failures === 0 ? 0 : 1);
}

main().catch((e) => { console.error('interop test error:', e); process.exit(1); });
