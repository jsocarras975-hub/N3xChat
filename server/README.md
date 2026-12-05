# N3xChat relay server

A tiny store-and-forward relay for the N3xChat Android app. It has **zero
dependencies** - just Node.js (v16+).

## Run it

```sh
node server.js
# or choose a port:
PORT=8787 node server.js
```

Check it: `curl http://localhost:8787/health` -> `{"ok":true,...}`

## Deploy it

Anywhere Node runs: a VPS, Render/Railway/Fly (set the start command to
`node server.js` and let the platform set `PORT`), or a home box / phone
server with a tunnel. Two things matter:

1. **HTTPS.** Put it behind TLS (the host's built-in HTTPS, a reverse
   proxy like Caddy/nginx, or a Cloudflare tunnel). The app should be
   given an `https://` relay URL.
2. **Tell the app.** In N3xChat: Settings -> Relay server URL -> your
   `https://...` address. Regenerate/share fresh invites afterwards so
   they carry the right relay URL too.

## How it works

| Route | What happens |
|---|---|
| `POST /register` `{keyHash}` | Notes that a key exists (a key hash is the SHA-256 of a public key). |
| `POST /send` `{to, from, nonce, ciphertext}` | Queues one encrypted envelope for `to`. |
| `GET /inbox/:keyHash` | Returns all pending envelopes for that key and deletes them. |

Storage is **in-memory**: restarting the server drops undelivered
envelopes. The server never sees plaintext, private keys, or display
names - only key hashes and ciphertext.
