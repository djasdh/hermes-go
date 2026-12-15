# Vendored `@hermes/shared` (official Hermes Gateway client)

This directory contains the non-test source of `apps/shared` from
[NousResearch/hermes-agent](https://github.com/NousResearch/hermes-agent),
vendored so the Hermes Go Node Bridge can use the official `GatewayClient`
without an npm package (upstream `@hermes/shared` is `private: true` and not
published to npm).

- Upstream commit: `446e305fe5508432c6980f06e43d92dab74d0ba0`
- Upstream path: `apps/shared`
- Verified unchanged against `main` at `d64a09f5465fc07990ae74aba088cab718726f38` (2026-12-15)
- License: MIT (see `LICENSE` in this directory)
- Vendored on: 2026-12-15

Only non-test source files were copied. Do not edit files here; upgrade by
re-syncing from the pinned upstream commit and re-running `bridge` tests.

Entry points used by the bridge:

```text
src/node/gateway-client.ts   GatewayClient (renderer-free Node client)
src/json-rpc-channel.ts      JSON-RPC channel, heartbeat, server requests
src/gateway-canonical.ts     hermes-gateway-v1 request/result/event translation
src/gateway-events.ts        GatewayEvent envelope and event names
src/gateway-contract.generated.ts  generated request/event contract types
```
