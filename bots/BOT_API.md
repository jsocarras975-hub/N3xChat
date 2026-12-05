# N3xChat Bot API

Bots for N3xChat, Telegram-style: **open to everyone, self-serve, no
approval, no allowlist, no gatekeeping.** If you can run Node.js, you can
run a bot. The protocol is open too - see `docs/PROTOCOL.md`; anyone may
build alternative bots or clients against the relay without permission.

**Hosting (v0.3):** bots talk to the hosted N3xChat server by default -
no Termux, no relay of your own. Omit `relayUrl` (or let the token
carry it) and the SDK uses
`https://n3xchat-relay.n3xuskonc3ptz.workers.dev`. Self-hosting is an
advanced override: pass `relayUrl` or set `N3XCHAT_RELAY`.

A bot is a normal N3xChat identity - an X25519 keypair - flagged `isBot`
in the directory. The bot program holds its private key, exactly like a
phone, so **1:1 bot chats are end-to-end encrypted** with the same
pairwise scheme as person-to-person chats. There is no plaintext bot API
on the relay.

## 1. Create a bot with N3x BotFather (the easy path)

1. Open the N3xChat app and tap the pinned **N3x BotFather** chat
   (it's a scripted bot that runs locally in the app - not a relay user;
   the relay never holds BotFather keys).
2. Send `/newbot`.
3. BotFather asks for a **display name** (anything, e.g. "Echo Bot").
4. Then a **username**: 3-20 chars, `a-z 0-9 _`. Ending in `bot` is
   traditional (Telegram-style) but **not required**. BotFather checks
   the username is free against the directory of the built-in hosted
   server - no setup needed (v0.3+; a custom self-host relay set in
   Profile is checked instead).
5. BotFather generates the bot's keypair **on your phone**, registers the
   bot in the directory, adds it to your chats, and replies with the
   bot **token**.

### The token

Format: `n3xbot1_` + base64url of a JSON object
`{v, username, pub, priv, relay}` - the bot's username, public key,
**private key**, and relay URL.

> ⚠️ **The token IS the bot's credential.** Anyone who holds it can run
> and control the bot. Keep it secret - treat it like a password. Never
> commit it to a public repo. Put it in an environment variable
> (`N3XBOT_TOKEN`) or a private config file.

### Managing your bots (in the BotFather chat)

- `/mybots` - bots created on this phone; tap one to select it.
- `/token` - show the selected bot's token again. Bot private keys are
  stored on the phone encrypted with the Android Keystore key (the same
  protection as your own identity key).
- `/revoke` - BotFather generates a **new keypair** for the bot and
  re-registers its directory entry with the new public key, then issues
  a new token. Mechanism, plainly: the directory entry now points at the
  new key, so the old token's key no longer matches - old copies stop
  working. (Friends may need to re-add the bot, because their contact
  entry still holds the old public key.)
- `/deletebot` - removes the bot's directory entry (the relay requires
  the entry's own keyHash to delete it) and deletes the local record.

There is no central BotFather *account* and no bot tokens issued by a
server: identity = the bot's own keypair. BotFather is just the friendly
front-end on your phone. The key-file mode below skips it entirely and
is equally allowed.

## 2. Run your bot with the SDK

```sh
N3XBOT_TOKEN=n3xbot1_... node bots/example-bot.js
```

Or write your own:

```js
const { Bot } = require('./bot-api');

const bot = new Bot({
  token: process.env.N3XBOT_TOKEN,          // BotFather mode
  commands: [
    { command: 'ping', description: 'Replies with pong' },
  ],
});

bot.command('ping', async (ctx) => { await ctx.reply('pong 🏓'); });
bot.onCallback(async (ctx) => { await ctx.reply(`You tapped: ${ctx.data}`); });
bot.onMessage(async (ctx) => { await ctx.reply(`Echo: ${ctx.text}`); });

(async () => {
  await bot.register();   // relay /register + directory entry (isBot: true)
  bot.start();            // polls the inbox every ~5 s
})();
```

### Self-serve key-file mode (no BotFather)

```js
const bot = new Bot({
  // relayUrl omitted = the hosted N3xChat server (default).
  // Set relayUrl or N3XCHAT_RELAY only to self-host (advanced).
  username: 'echobot',
  displayName: 'Echo Bot',
  keyFile: './echobot-key.json',  // created on first run, mode 0600
});
```

The SDK generates a keypair on first run and stores it in the key file.
Keep that file secret - it is the bot's identity, same as a token.

## 3. What a bot can do (full rights)

- **Receive 1:1 messages** from anyone who adds it, end-to-end encrypted.
- **Send text and stickers** to any user who has added it:
  `bot.send(target, text)`, `bot.sendSticker(target, '🔥')`,
  `ctx.reply(...)`, `ctx.replySticker(...)`. Targets may be a username,
  `@username`, or a keyHash.
- **Buttons**: `ctx.reply('Pick one:', { buttons: [{label, data}] })` -
  the app renders the buttons under the message. A tap sends the bot an
  encrypted callback payload `{type:"callback", data, label}`; handle it
  with `bot.onCallback(fn)` (`ctx.data`).
- **Commands**: `bot.command('name', fn)` handles `/name ...` (the rest
  of the message is `ctx.args`); everything else falls through to
  `bot.onMessage(fn)`. Publish the list via the `commands` option - it
  lands in the bot's directory entry, and the app shows command chips in
  the bot chat that insert the command for the user.
- **Groups - FULL message rights.** If a group adds your bot as a member,
  the bot receives **every** group message (Telegram's "privacy mode
  OFF" behavior - the platform does not filter):
  - Bots that are the sender's contact get a pairwise copy of each group
    message in their normal inbox, prefixed `[Group: <name>] <sender>:`
    (the SDK surfaces these as `ctx.isGroup === true` with
    `ctx.groupName`; `ctx.reply` answers the sender 1:1).
  - The SDK also accepts group invites (the pairwise control payload
    that carries the group key): after `bot.onGroupInvite(fn)` fires,
    group-key-encrypted messages dispatch as group messages too, and
    `bot.sendGroup(groupId, text)` / `ctx.reply` in that context posts
    back into the group.
  - SDK-side convenience only: `new Bot({ mentionOnly: true })` makes
    the SDK itself drop group messages that don't mention `@username`.
    This is your bot's own choice in its own code - never a platform
    restriction.

> ⚠️ **Group owners:** adding a bot to a group means the bot can read
> **all** group messages - the same warning Telegram gives. Only add
> bots you trust to groups with private content.

## 4. Honest limits

- **The bot operator can read everything sent to their bot.** That's
  inherent: the bot holds the private key for its side of every chat.
  "End-to-end encrypted" protects the path user <-> bot from the relay
  and third parties - it does not (and cannot) hide messages from the
  bot itself.
- **Polling, no webhooks** in v0.2: `bot.start()` polls the inbox every
  ~5 s (relay fetch deletes on delivery, like the app). Webhooks are
  planned later.
- **Bots can only reply to users they can resolve.** To derive the
  pairwise key, the bot needs the sender's public key: it resolves
  senders through the directory (`/directory/byhash`). A user with no
  username (never opted into the directory) who messages a bot first
  cannot be resolved until the bot learns their key some other way
  (e.g. the bot sends to their username first, or a group invite member
  list carries their public key).
- **In-memory relay:** if the relay restarts, directory entries are
  dropped; bots re-register with `bot.register()` (call it on startup -
  the example does). Undelivered envelopes are lost on restart.
- Group replies via the pairwise copy path arrive to the sender as a
  1:1 message from the bot, not inside the group - only group-key
  replies (after an invite) post into the group itself.

## 5. Security notes

- Token / key file = full control of the bot. Store like a password;
  file mode `0600`; prefer environment variables on servers.
- On the phone, BotFather-created bot private keys are encrypted with
  the Android Keystore key before being written to the app database -
  the same scheme as the user's own identity key.
- Revoke (`/revoke`) if a token leaks. Old tokens die because the
  directory stops pointing at their key.
- The relay never sees plaintext bot traffic, bot private keys, or
  tokens. It sees key hashes, ciphertext, and the public directory data
  a bot chooses to publish (username, display name, bio, commands).
