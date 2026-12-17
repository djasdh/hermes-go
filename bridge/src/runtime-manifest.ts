/**
 * Contract metadata for the Android headless host.
 *
 * This is deliberately a host manifest rather than a copy of the Desktop
 * renderer. The reusable Desktop-side protocol logic lives in the official
 * renderer-free @hermes/shared Node client; Electron, React and browser
 * stores are not part of this runtime.
 */
export interface HeadlessRuntimeManifest {
  schema: 1
  runtime: 'hermes-headless'
  hostVersion: string
  upstream: {
    project: 'NousResearch/hermes-agent'
    hermesVersion: string
    hermesCommit: string
    sharedCommit: string
  }
  node: {
    minimumMajor: number
    testedVersion: string
  }
  capabilities: readonly string[]
}

export const HEADLESS_RUNTIME_MANIFEST: HeadlessRuntimeManifest = {
  schema: 1,
  runtime: 'hermes-headless',
  hostVersion: '0.2.0',
  upstream: {
    project: 'NousResearch/hermes-agent',
    hermesVersion: '1.0.4',
    hermesCommit: '3158e0779add50282a6fa69e16e4eb2a26a9a623',
    sharedCommit: '446e305fe5508432c6980f06e43d92dab74d0ba0',
  },
  node: {
    // The headless bundle only loads the Node-safe shared client. The
    // Electron Desktop package currently declares Node >=26, but its
    // renderer/electron modules are intentionally not loaded here.
    minimumMajor: 24,
    testedVersion: '24.21.0',
  },
  capabilities: [
    'gateway-client',
    'gateway-canonical-protocol',
    'gateway-reconnect',
    'gateway-server-requests',
    'json-lines-host',
  ],
}

export function runtimeManifestJson(): Record<string, unknown> {
  return {
    ...HEADLESS_RUNTIME_MANIFEST,
    upstream: { ...HEADLESS_RUNTIME_MANIFEST.upstream },
    node: { ...HEADLESS_RUNTIME_MANIFEST.node },
    capabilities: [...HEADLESS_RUNTIME_MANIFEST.capabilities],
  }
}
