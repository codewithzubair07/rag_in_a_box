---
layout: page
title: WebSocket API
parent: API Reference
nav_order: 15
---

# WebSocket API
{: .no_toc }

Real-time server-to-client updates for administrators: ingestion progress and index statistics.
The admin UI's ingestion page uses it.
{: .fs-6 .fw-300 }

```
GET /ws   (WebSocket upgrade)
```

**Auth:** Authenticated, like every API route. Browsers cannot set headers on a WebSocket
handshake, so besides the usual headers and the OIDC session cookie this path (and only this
path) also accepts the credential as a query parameter:

```
ws://localhost:8080/ws?access_token=<API_KEY | rat_ token | JWT>
```

In `open` mode without an `API_KEY` no credential is needed.

**Origin check:** browsers send cookies on cross-site WebSocket handshakes and WebSockets are not
subject to CORS, so a handshake that carries an `Origin` header is only accepted from the
server's own origin (its `Host`, or `X-Forwarded-Host` behind a reverse proxy) or an origin in
`ALLOWED_ORIGINS`; anything else gets `403`. Clients that send no `Origin` (scripts, CLI tools)
are unaffected.

## Who receives what

Every message below goes to **administrators only** (admin users, the `API_KEY`, access tokens with
the `admin` scope, and everyone in `open` mode without an `API_KEY`): they carry source names, error
messages and totals over every collection, which the REST API also shows to administrators only.

Any other authenticated client may connect and stays connected, but receives only the ping.

The server checks the credentials the client connected with again **every 30 seconds**, with the
ping, by the same rules as any request:

- No longer valid (the user was deleted, their password was changed or reset, the JWT or SSO session
  expired or was logged out, the access token was revoked, expired or deleted with its user): the
  server closes the connection with code **`3000`** and the reason `Unauthorized`. Do not reconnect
  with the same credentials; the admin UI goes to its login page.
- Valid, but the client has become or is no longer an administrator: it gets the messages, or stops
  getting them, on the same connection.
- Not checkable, because the database does not answer: the connection stays open, but gets no
  messages until a check succeeds. Messages sent meanwhile are lost.

So a client that loses its rights can receive messages for up to 30 seconds, or 40 if the database is
slow to answer. For an access token, each check counts as a use (`lastUsedAt`).

With several servers, it does not matter which one a client is connected to: the messages about a run reach the clients of every
server, under the rules above. Between servers they travel through PostgreSQL (`NOTIFY`), so on the other servers:

- error messages are shortened to 500 characters, with URLs and passwords in them masked, as in the [run history](/api/ingestion#runs)
- messages are missed while a server has no connection to the database, or if that goes through a connection pooler in transaction mode

**Use messages as hints, and read the [status](/api/ingestion) for what is true**, as the admin UI does every few seconds. No message is sent
again.

## Messages

Every message is a JSON text frame:

```json
{ "type": "stats_update", "payload": { ... }, "timestamp": "2026-01-15T10:30:00Z" }
```

| `type` | `payload` | Sent |
|--------|-----------|------|
| `ingestion_progress` | `{"source", "status", "progress", "message"}` | While a source is ingested (`status` is `running` until the run ends) |
| `stats_update` | `{"documentCount", "chunkCount", "collectionCount"}` | When an ingestion run ends |

The server also sends a WebSocket ping every 30 seconds. Messages from the client are ignored.
A client that falls behind by more than 256 messages misses the newer ones.

## Example

```javascript
const ws = new WebSocket(`ws://${location.host}/ws?access_token=${token}`);
ws.onmessage = (event) => {
  const msg = JSON.parse(event.data);
  if (msg.type === "ingestion_progress") console.log(msg.payload.source, msg.payload.status);
};
```
