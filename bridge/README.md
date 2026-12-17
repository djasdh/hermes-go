# Hermes Go Headless Runtime Host

JSON Lines stdio host that wraps the **official Hermes `GatewayClient`**
(`@hermes/shared`, vendored in `third_party/hermes-shared`) so Kotlin/Flutter
can drive Hermes Agent without reimplementing the WebSocket JSON-RPC protocol.

The host is the runtime boundary between Flutter and Hermes. It reuses the
Node-safe upstream `@hermes/shared` gateway/canonical/reconnect code directly;
Electron, Chromium, React, browser globals and renderer stores are deliberately
not loaded. It can run standalone on a desktop against a Hermes Gateway and is
ready to be started inside the PRoot runtime alongside Hermes.

## Layout

```text
bridge/
├── src/
│   ├── main.ts       stdin/stdout entry, stderr diagnostics, bridge.ready
│   ├── bridge.ts     HeadlessRuntimeHost implementation (legacy export retained)
│   ├── headless-runtime.ts canonical headless host entrypoint
│   ├── gateway-attach.ts canonical attach seam
│   ├── attach.ts     attach grants: LocalCliAttachProvider + DirectAttachProvider
│   ├── runtime-manifest.ts runtime provenance and capabilities
│   ├── official.ts   single import point for vendored @hermes/shared
│   ├── websocket.ts  ws-backed DOM-compatible WebSocket (compression disabled)
│   └── protocol.ts   wire types, BridgeError, error mapping
├── test/             node:test suites with an in-process fake Hermes Gateway
├── scripts/build.mjs esbuild bundle -> dist/bridge.cjs
└── package.json
```

Built artifact: `dist/bridge.cjs` (single CJS file, runtime deps bundled).
In the Android PRoot runtime it is intended to live at
`/opt/hermes-go/bridge/bridge.cjs` and run as:

```bash
HERMES_HOME=/home/hermes/.hermes node /opt/hermes-go/bridge/bridge.cjs
```

The host exposes `runtime.describe` for diagnostics and runtime selection. Its
response includes the Hermes source commit, vendored shared-client commit,
Node version, and the exact Node-safe capabilities loaded by the bundle.

## Build & test

```bash
cd bridge
npm install
npm test          # builds dist/bridge.cjs, then runs node --test with tsx
npm run build     # only bundles dist/bridge.cjs
```

Requires Node.js >= 24 (same major as the DSH Go PRoot runtime).

## Protocol (JSON Lines on stdin/stdout)

Rules:

- One JSON object per line in each direction (UTF-8).
- `stdout` carries **only** protocol messages; all logs go to `stderr`.
- The first stdout line is always `bridge.ready`.
- Calls are concurrent by `id`; wait for a call's `result`/`error` before
  sending calls that depend on it (for example, wait for `connect` before
  `gateway.request`).

### Outbound (bridge → parent)

```jsonc
{"type":"event","event":"bridge.ready","data":{"protocolVersion":1,"runtime":"hermes-headless","pid":123,"node":"v24.x","version":"0.2.0"}}
{"type":"result","id":"1","result":{...}}
{"type":"error","id":"1","error":{"code":"...","message":"...","data":{...}}}
{"type":"event","event":"connection.state","data":{"state":"connected","canonical":true,"profileId":"default","instanceId":"..."}}
{"type":"event","event":"gateway.event","data":{ /* official GatewayEvent: {type, session_id, payload, ...} */ }}
{"type":"event","event":"gateway.server_request","data":{"requestId":"srv-1","method":"approval.request","params":{...},"replayed":false}}
```

`connection.state` states: `idle`, `connecting`, `connected`, `reconnecting`,
`disconnected`, `error`.

### Inbound (parent → bridge)

All inbound calls use `{"type":"call","id":<string|number>,"method":"...","params":{...}}`.

| method | params | result |
| --- | --- | --- |
| `ping` | — | `{pong:true, protocolVersion:1, state, version}` |
| `status` | — | `{state, connected, canonical, profileId, instanceId, pendingServerRequests, mode}` |
| `connect` | see below | `{connected:true, state:"connected", canonical, profileId?, instanceId?}` |
| `disconnect` | — | `{state:"disconnected"}` |
| `gateway.request` | `{method:string, params?:object, timeoutMs?:number}` | official GatewayClient result (canonical translation applied) |
| `gateway.respond` | `{requestId:string, result?:object}` or `{requestId:string, error:{code?:number, message:string}}` | `{delivered:true}` |
| `logs` | `{limit?:number}` | `{lines:string[]}` (tail of GatewayClient diagnostics) |

### `connect` params

```jsonc
// Local PRoot mode (default): runs `hermes gateway attach [--start|--recover] --json`
{
  "mode": "local",
  "profile": "default",       // optional, passed as --profile
  "hermesBin": "hermes",      // optional, defaults to $HERMES_BIN or "hermes"
  "source": "gui",            // session.create policy label (default "gui")
  "timeoutMs": 30000,
  "startupTimeoutMs": 30000,
  "requestTimeoutMs": 120000,
  "clientName": "hermes-go",
  "clientVersion": "0.1.0"
}

// Direct grant mode (tests, pre-authenticated URL, remote server)
{
  "mode": "direct",
  "url": "ws://127.0.0.1:18642/api/ws",
  "protocols": ["hermes-gateway-v1"],
  "profileId": "default",
  "instanceId": "hermes-go-bridge",
  "timeoutMs": 5000
}
```

For `direct` mode, omit `protocols` to offer the canonical
`hermes-gateway-v1` subprotocol, or pass `[]` to dial **without** any
subprotocol. Remote token gateways (`hermes webapp --host … --no-open` with
`HERMES_DASHBOARD_SESSION_TOKEN`) accept the WebSocket without echoing a
subprotocol; Node's `ws` rejects such a handshake with `Server sent
no subprotocol` if one was offered, so remote connections use `protocols: []`
and put the session token in the URL query (`…/api/ws?token=<token>`).

`connect` resolves only after the official client reports `gateway.ready`
(which on canonical gateways means the socket opened and `runtime.describe`
succeeded). On reconnect, the official `GatewayClient` calls the attach
provider again with `(start=false, recover=true)` so a fresh ticket is minted.

### Error codes

| code | meaning |
| --- | --- |
| `INVALID_JSON` / `INVALID_REQUEST` / `INVALID_PARAMS` | malformed bridge input |
| `UNKNOWN_METHOD` | unknown bridge method |
| `ALREADY_CONNECTING` / `ALREADY_CONNECTED` | lifecycle misuse; `disconnect` first |
| `NOT_CONNECTED` | `gateway.request` before `connect` or after `disconnect` |
| `CONNECT_FAILED` / `CONNECT_TIMEOUT` / `ATTACH_FAILED` / `ATTACH_TIMEOUT` | connect or `hermes gateway attach` failed |
| `GATEWAY_RPC_ERROR` | Hermes gateway JSON-RPC error; `data.rpcCode` / `data.rpcData` carry details |
| `UNKNOWN_SERVER_REQUEST` / `RESPONSE_NOT_DELIVERED` | `gateway.respond` for an unknown id, or transport unavailable |
| `DISCONNECTED` / `BRIDGE_SHUTTING_DOWN` | connect aborted by `disconnect` / shutdown |
| `INTERNAL_ERROR` | unexpected error |

## Interaction with Hermes Gateway

```text
Kotlin/Flutter ──stdin/stdout JSON Lines──> bridge/src/main.ts
                                               │
                                        HermesBridge (src/bridge.ts)
                                               │  official GatewayClient
                                               ▼
                                 ws://127.0.0.1:<port>/api/ws
                                 subprotocols: hermes-gateway-v1
                                               │
                                       Hermes Gateway (Python)
```

- Official `GatewayClient` is constructed with `source: "gui"` and client
  identity `{name: "hermes-go", version: "0.1.0"}` (overridable in `connect`).
- Gateway→client requests (`approval.request`, `clarify.request`, …) are
  buffered by the official channel and delivered as `gateway.server_request`.
  The bridge holds the official `ServerRequest` object in a map keyed by
  `requestId`; `gateway.respond` calls its `respond()` / `fail()` and returns
  `{delivered:true}` only when the frame was actually written to the socket.
- Reconnects, heartbeat and owner-recovery limits are owned by the official
  client; the bridge only mirrors `connection.state` and re-emits events.
- On `disconnect`/shutdown the bridge calls `GatewayClient.kill()` (detach
  only; it never stops the Hermes Gateway owner process).

## P0-1 verification status

Verified locally on Windows with Node 24.21.0 (`npm test`, 9 tests, `npm run typecheck` clean):

- protocol validation errors (`INVALID_JSON`, `INVALID_REQUEST`, `UNKNOWN_METHOD`, …)
- `connect` direct against an in-process fake canonical WebSocket gateway
  (official `GatewayClient` performs `runtime.describe` and emits `gateway.ready`)
- `gateway.request` `test.echo` and `session.create` with canonical translation
  (`source:"gui"`, generated `request_id`, `client:{name,version}`)
- `gateway.event` forwarding for `message.delta`
- `gateway.server_request` + `gateway.respond` (result and error forms)
- transport drop → `reconnecting` → reconnect with `(start=false, recover=true)` →
  `connected` → RPC and events work again
- connect failure (`CONNECT_FAILED`) and hang (`CONNECT_TIMEOUT`)
- built `dist/bridge.cjs` spawned as a child process speaking JSON Lines on stdio

Real local Hermes smoke test (`node scripts/smoke-local.mjs --hermes-bin
"<path-to-hermes>"`), both against an already-running Gateway and from a cold
Gateway (`attach --start` starts it):

```text
bridge.ready protocol=1 node=v24.21.0
connected canonical=true profile=C:\Users\Lenovo\AppData\Local\hermes instance=62e2cd39d704476bafba166adc4aa333
runtime.describe sources=acp,cli,gui,oneshot,tool,tui capabilities=13
session.list sessions=0
disconnected
SMOKE OK
```

- Tested server: **Hermes Agent v1.0.4** (latest release, upstream tag
  `v1.0.4`; local install updated from the release archive and
  `hermes pm install` synced the new PM environment).
- Vendored official client: `apps/shared` from `NousResearch/hermes-agent`
  main; `gateway-client.ts`, `json-rpc-channel.ts`, `gateway-canonical.ts` are
  byte-identical to release `v1.0.4`.
- v1.0.4 compatibility fixes required in the bridge:
  1. `hermes gateway attach --start` can report `state:"starting"` until its
     deadline even though the gateway is listening. The local provider now
     discovers first, starts only when needed, and polls discovery until ready.
  2. v1.0.4's gateway closes Node's built-in WebSocket with code 1006 when it
     offers `permessage-deflate`. The bridge installs a `ws`-backed DOM
     WebSocket with compression disabled and bundles it into `dist/bridge.cjs`
     (CJS, so `ws`'s dynamic `require` works in a single file).
  3. Updating the local install to v1.0.4 requires `hermes pm install` (it
     downloads the current chromium/cua-driver tool payload).

Not yet verified in P0-1:

- running `dist/bridge.cjs` inside Android PRoot alongside Hermes Gateway
- `gateway.server_request` approval flow against a real agent turn
- latest Hermes `main` (newer than v1.0.4) as the server; the vendored client
  contract is already from `main`

## License / provenance

- Official client sources: MIT, see `third_party/hermes-shared/LICENSE` and
  `third_party/hermes-shared/NOTICE.md`.
- Bridge code: AGPL-3.0, same as the Hermes Go repository.

