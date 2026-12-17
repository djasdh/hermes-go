/** Canonical Node entrypoint for the Flutter -> Gateway headless runtime. */
export {
  HeadlessRuntimeHost,
  HermesBridge,
  normalizeConnectParams,
} from './bridge.ts'
export type {
  ConnectParams,
  ConnectResult,
  HermesBridgeOptions,
} from './bridge.ts'
export { HEADLESS_RUNTIME_MANIFEST, runtimeManifestJson } from './runtime-manifest.ts'
