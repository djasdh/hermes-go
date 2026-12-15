// Single import point for the vendored official Hermes shared client.
// Pinned upstream: NousResearch/hermes-agent@446e305fe5508432c6980f06e43d92dab74d0ba0
// Source: apps/shared (MIT). See third_party/hermes-shared/NOTICE.md.
export { GatewayClient } from '../../third_party/hermes-shared/src/node/gateway-client.ts'
export type {
  GatewayClientOptions,
  GatewayConnection,
  ConnectGateway,
} from '../../third_party/hermes-shared/src/node/gateway-client.ts'
export type { ServerRequest, JsonRpcTransport } from '../../third_party/hermes-shared/src/json-rpc-channel.ts'
export type { AnyGatewayEvent } from '../../third_party/hermes-shared/src/gateway-types.ts'
