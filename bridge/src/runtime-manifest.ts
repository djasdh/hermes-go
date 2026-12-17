import manifest from '../runtime.json' with { type: 'json' }

// Android 打包器和 Node 宿主读取同一份协议、版本与上游来源清单。
export type HeadlessRuntimeManifest = typeof manifest
export const HEADLESS_RUNTIME_MANIFEST = manifest

export function runtimeManifestJson(): HeadlessRuntimeManifest {
  return structuredClone(manifest)
}
