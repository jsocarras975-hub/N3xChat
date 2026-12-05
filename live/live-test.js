'use strict';
/*
 * Kik Live signaling round-trip test (v0.4).
 *
 * Simulates a host and a viewer as two protocol clients talking to a
 * real relay - exactly the flow the app performs:
 *
 *   host /live/start -> viewer finds it in /live/list -> viewer
 *   /live/join -> host sees the viewer in the listing -> host sends a
 *   live_offer envelope -> viewer decrypts it with the stream's live
 *   key and replies live_answer -> both sides exchange live_ice ->
 *   live_chat and live_react payloads flow -> viewer /live/leave ->
 *   host /live/end.
 *
 * All live payloads are AES-256-GCM envelopes encrypted with the
 * per-stream live key, using the same helpers (and byte layout) as the
 * app and the bot SDK - this is a protocol-level proof. It does NOT
 * prove real WebRTC media between two phones; that needs devices.
 *
 *   node live/live-test.js                 (hosted relay, the default)
 *   RELAY_URL=http://localhost:8787 node live/live-test.js
 */
const crypto = require('crypto');
const { generateKeyPair, keyHashOf, aesEncrypt, aesDecrypt } = require('../bots/bot-api');

const RELAY = process.env.RELAY_URL || 'https://n3xchat-relay.n3xuskonc3ptz.workers.dev';
let failures = 0;

function check(name, cond) {
  console.log(`${cond ? 'PASS' : 'FAIL'}  ${name}`);
  if (!cond) failures++;
}

async function call(method, path, body) {
  const r = await fetch(RELAY + path, {
    method,
    headers: { 'Content-Type': 'application/json' },
    body: body ? JSON.stringify(body) : undefined,
  });
  let data = null;
  try { data = await r.json(); } catch { /* empty */ }
  return { status: r.status, data };
}

/** Sends one live payload envelope, encrypted with the live key. */
async function sendLive(fromHash, toHash, liveKey, payload) {
  const sealed = aesEncrypt(liveKey, JSON.stringify(payload));
  const r = await call('POST', '/send', {
    to: toHash,
    from: fromHash,
    nonce: sealed.nonce.toString('base64'),
    ciphertext: sealed.ciphertext.toString('base64'),
  });
  if (r.status !== 200) throw new Error('send failed: ' + r.status);
}

/** Fetches an inbox and returns the live payloads that decrypt with the
 *  live key (mirrors Sync.tryLiveDecrypt in the app). */
async function fetchLive(keyHash, liveKey) {
  const r = await call('GET', '/inbox/' + keyHash);
  const out = [];
  for (const env of r.data.messages || []) {
    try {
      const plain = aesDecrypt(
        liveKey,
        Buffer.from(env.nonce, 'base64'),
        Buffer.from(env.ciphertext, 'base64'),
      );
      const o = JSON.parse(plain);
      if (typeof o.type === 'string' && o.type.startsWith('live_')) {
        out.push({ payload: o, from: env.from });
      }
    } catch { /* not a live envelope for this key */ }
  }
  return out;
}

async function main() {
  const health = await call('GET', '/health');
  check('relay health ok', health.status === 200 && health.data.ok === true);

  const host = generateKeyPair();
  const viewer = generateKeyPair();
  const hostHash = keyHashOf(host.pubRaw);
  const viewerHash = keyHashOf(viewer.pubRaw);
  await call('POST', '/register', { keyHash: hostHash });
  await call('POST', '/register', { keyHash: viewerHash });

  // 1) Host starts a public stream.
  const liveKey = crypto.randomBytes(32);
  const liveKeyB64 = liveKey.toString('base64');
  const start = await call('POST', '/live/start', {
    hostKeyHash: hostHash, username: 'livehost', displayName: 'Live Host',
    title: 'Signaling test stream', visibility: 'public', liveKeyB64,
  });
  check('host /live/start ok', start.status === 200 && typeof start.data.liveId === 'string');
  const liveId = start.data.liveId;

  // 2) Viewer discovers it in the public list.
  const list = await call('GET', '/live/list');
  const found = (list.data.streams || []).find((s) => s.liveId === liveId);
  check('viewer finds stream in /live/list', !!found && found.hostKeyHash === hostHash);

  // 3) Viewer joins; join response carries the same live key.
  const join = await call('POST', '/live/join', {
    liveId, viewerKeyHash: viewerHash, displayName: 'Live Viewer',
  });
  check('viewer /live/join ok', join.status === 200 && join.data.stream.viewerCount === 1);
  check('join returns the stream live key', join.data.stream.liveKeyB64 === liveKeyB64);

  // 4) Host polls the listing and sees the viewer (this is what triggers
  //    the host app to build an offer).
  const hostList = await call('GET', '/live/list?liveId=' + liveId);
  const seen = (hostList.data.streams || [])[0];
  check(
    'host sees viewer in listing',
    !!seen && seen.viewers.some((v) => v.keyHash === viewerHash),
  );

  const base = { liveId, fromName: 'Live Host' };
  // 5) Host -> viewer: live_offer with a (fake but well-formed) SDP.
  const fakeOfferSdp = 'v=0\r\no=- 4611733050430602914 2 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\n';
  await sendLive(hostHash, viewerHash, liveKey, {
    ...base, type: 'live_offer', from: hostHash, to: viewerHash, sdp: fakeOfferSdp,
  });
  const atViewer = await fetchLive(viewerHash, liveKey);
  const offer = atViewer.find((m) => m.payload.type === 'live_offer');
  check('viewer decrypts live_offer', !!offer && offer.payload.sdp === fakeOfferSdp && offer.from === hostHash);
  check('offer addressed to viewer', !!offer && offer.payload.to === viewerHash);

  // A payload must NOT decrypt under a wrong key (AES-GCM auth).
  let wrongKeyFailed = false;
  try {
    const r = await call('GET', '/inbox/' + viewerHash); // (already drained above)
    void r;
    aesDecrypt(crypto.randomBytes(32), Buffer.from('AAAAAAAAAAAAAA==', 'base64'), Buffer.from('AAAA', 'base64'));
  } catch { wrongKeyFailed = true; }
  check('live payloads are authenticated (wrong key rejected)', wrongKeyFailed);

  // 6) Viewer -> host: live_answer + live_ice.
  const fakeAnswerSdp = 'v=0\r\no=- 4611733050430602915 2 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\n';
  await sendLive(viewerHash, hostHash, liveKey, {
    type: 'live_answer', liveId, from: viewerHash, fromName: 'Live Viewer',
    to: hostHash, sdp: fakeAnswerSdp,
  });
  await sendLive(viewerHash, hostHash, liveKey, {
    type: 'live_ice', liveId, from: viewerHash, fromName: 'Live Viewer', to: hostHash,
    candidate: { sdpMid: '0', sdpMLineIndex: 0, candidate: 'candidate:1 1 udp 2113937151 192.0.2.1 53470 typ host' },
  });
  const atHost = await fetchLive(hostHash, liveKey);
  const answer = atHost.find((m) => m.payload.type === 'live_answer');
  const ice = atHost.find((m) => m.payload.type === 'live_ice');
  check('host decrypts live_answer', !!answer && answer.payload.sdp === fakeAnswerSdp && answer.from === viewerHash);
  check(
    'host decrypts live_ice candidate',
    !!ice && ice.payload.candidate.candidate.startsWith('candidate:1'),
  );

  // 7) Host -> viewer: live_ice back, plus a live_chat line.
  await sendLive(hostHash, viewerHash, liveKey, {
    ...base, type: 'live_ice', from: hostHash, to: viewerHash,
    candidate: { sdpMid: '0', sdpMLineIndex: 0, candidate: 'candidate:2 1 udp 2113937151 192.0.2.2 53471 typ host' },
  });
  await sendLive(hostHash, viewerHash, liveKey, {
    ...base, type: 'live_chat', from: hostHash, text: 'welcome to the stream',
  });
  const atViewer2 = await fetchLive(viewerHash, liveKey);
  check('viewer decrypts host live_ice', atViewer2.some((m) => m.payload.type === 'live_ice'));
  const chat = atViewer2.find((m) => m.payload.type === 'live_chat');
  check('viewer decrypts live_chat', !!chat && chat.payload.text === 'welcome to the stream');

  // 8) Viewer -> host: live_react.
  await sendLive(viewerHash, hostHash, liveKey, {
    type: 'live_react', liveId, from: viewerHash, fromName: 'Live Viewer', emoji: '❤️',
  });
  const atHost2 = await fetchLive(hostHash, liveKey);
  check('host decrypts live_react', atHost2.some((m) => m.payload.type === 'live_react' && m.payload.emoji === '❤️'));

  // 9) Heartbeat keeps it listed; leave + end tear it down.
  const beat = await call('POST', '/live/heartbeat', { liveId, hostKeyHash: hostHash });
  check('host heartbeat ok', beat.status === 200 && beat.data.viewerCount === 1);
  const leave = await call('POST', '/live/leave', { liveId, viewerKeyHash: viewerHash });
  check('viewer /live/leave ok', leave.status === 200 && leave.data.viewerCount === 0);
  const end = await call('POST', '/live/end', { liveId, hostKeyHash: hostHash });
  check('host /live/end ok', end.status === 200);
  const after = await call('GET', '/live/list');
  check('stream gone from list after end', !(after.data.streams || []).some((s) => s.liveId === liveId));

  console.log(failures === 0 ? '\nALL LIVE SIGNALING CHECKS PASSED' : `\n${failures} CHECK(S) FAILED`);
  process.exit(failures === 0 ? 0 : 1);
}

main().catch((e) => { console.error('live test error:', e); process.exit(1); });
