// @ts-nocheck
// 无界面宿主适配层：为自动提取的官方 use-message-stream 模块提供最小的
// React hooks、原子 store 与界面副作用占位；不实现或替代任何消息流业务。

const inertSubscribe = () => () => {}

function makeAtom(initial: any) {
  let value = initial
  return {
    get: () => value,
    set: (next: any) => {
      value = next
    },
    subscribe: inertSubscribe,
  }
}

export const $activeGatewayProfile = makeAtom('default')
export const $activeSessionId = makeAtom(null)
export const $autoSpeakReplies = makeAtom(false)
export const $connection = makeAtom(null)
export const $currentCwd = makeAtom('')
export const $currentModel = makeAtom('')
export const $currentProvider = makeAtom('')
export const $focusedStoredSessionId = makeAtom(null)
export const $selectedStoredSessionId = makeAtom(null)
export const $sessionStates = makeAtom({})
export const $sessions = makeAtom([])
export const $setupGuideOnboarding = makeAtom(true)
export const $todosBySession = makeAtom({})
export const $voicePlayback = makeAtom({ status: 'idle' })
export const $voiceStreamPaintOwners = makeAtom(0)

let hookContext: { slots: any[] } | null = null
export function runWithHookContext<T>(ctx: { slots: any[] }, fn: () => T): T {
  const previous = hookContext
  hookContext = ctx
  try {
    return fn()
  } finally {
    hookContext = previous
  }
}

export function useRef<T>(initial: T) {
  if (!hookContext) return { current: initial }
  const index = hookContext.slots.length
  if (!(index in hookContext.slots)) hookContext.slots[index] = { current: initial }
  return hookContext.slots[index]
}

export function useCallback<T>(fn: T, _deps?: unknown[]): T {
  return fn
}

export function useEffect(_effect: () => void | (() => void), _deps?: unknown[]): void {}

export function isRecord(value: unknown): value is Record<string, unknown> {
  return Boolean(value && typeof value === 'object' && !Array.isArray(value))
}

export function translateNow(key: string, ..._args: unknown[]): string {
  return String(key ?? '')
}

export function runtimeTranslations() {
  return { assistant: { thread: {} } }
}

export function errorCardText(_thread: unknown, _surface: unknown) {
  return { title: 'Error', body: '' }
}

export function isSessionNotOwnedError(error: unknown): boolean {
  const message = error instanceof Error ? error.message : String(error ?? '')
  return /\bSESSION_NOT_OWNED\b/.test(message)
}

export function isDiskFullErrorMessage(message: unknown): boolean {
  return /disk full|no space left|ENOSPC/i.test(String(message ?? ''))
}

export function isProviderSetupErrorCode(code: unknown): boolean {
  return code === 'provider_not_configured'
}

export function isProviderSetupErrorMessage(message: unknown): boolean {
  return /provider.*(?:not configured|missing)|not configured.*provider/i.test(String(message ?? ''))
}

export function isLiveTailReplyId(id: string): boolean {
  return typeof id === 'string' && (id.startsWith('assistant-stream-') || id.startsWith('inflight-assistant-'))
}

export function formatRefValue(value: string): string {
  return value
}

export function splitLeadingAttachmentRefs(text: string) {
  return { refs: [] as string[], text }
}

export function unquoteReferenceValue(raw: string): string {
  if (raw.length < 2) return raw
  const head = raw[0]
  const tail = raw[raw.length - 1]
  return (head === '`' && tail === '`') || (head === '"' && tail === '"') || (head === "'" && tail === "'")
    ? raw.slice(1, -1)
    : raw
}

export function unwrapReferenceValue(raw: string): string {
  const value = unquoteReferenceValue(raw)
  return value === raw ? value.replace(/[,.;!?]+$/, '') : value
}

export function extractImageRefs(text: string) {
  return { cleanedText: text, refs: [] as string[] }
}

export function splitFencedCode(text: string) {
  return [{ code: false, text }]
}

export function liftMediaHints(text: string) {
  return { text, refs: [] as string[] }
}

export function desktopFsCacheKey(...args: unknown[]) {
  return args.join(':')
}

export function isReadFileErrorResult(_value: unknown): boolean {
  return false
}

export async function readDesktopFileDataUrl(): Promise<string> {
  return ''
}

export function hostHas(_capability: string): boolean {
  return false
}

export function ambientOwnerConnectionId(): string {
  return 'default'
}

export function capabilityScoped() {
  return { connectionId: null, profile: 'default' }
}

export const hermesApi: Record<string, any> = {}

export function sessionFileOwnerScope() {
  return {}
}

export function isPreviewableTarget(_target: unknown): boolean {
  return false
}

export function toolPreviewOutcome(_part: unknown) {
  return { status: 'success', previewTarget: null }
}

export function setupBeatResult(_result: unknown) {
  return {}
}

export function isTerminalSubagentCompletion(_type: string, _payload: unknown): boolean {
  return false
}

export function modelPickKey(sessionId: string, connectionId?: unknown, profile?: unknown, active?: unknown): string {
  return JSON.stringify([sessionId, connectionId ?? null, profile ?? null, active ?? true])
}

export function noteAuthoritativeModel(..._args: unknown[]): void {}

export function noteHeldConfirmedPolicy(..._args: unknown[]): void {}

export function shouldHoldBackSessionInfoModel(..._args: unknown[]): boolean {
  return false
}

export function sessionInfoApprovalOwner(sessionId: string, connectionId?: unknown, profile?: unknown) {
  return { sessionId, connectionId: connectionId ?? null, profile: profile ?? null }
}

export function modelOptionsQueryKey(...args: unknown[]) {
  return ['model-options', ...args]
}

export function releaseCatalogPick(..._args: unknown[]): boolean {
  return false
}

export function pendingSnapshotFence(..._args: unknown[]): unknown {
  return undefined
}

export function sessionMatchesStoredId(..._args: unknown[]): boolean {
  return false
}

export function handleServerRequest(..._args: unknown[]): boolean {
  return false
}

export function registerStreamDeltaFlush(_fn: (sessionId: string) => void) {
  return () => {}
}

export function anySttLeaseActive(): boolean {
  return false
}

export function anyTtsLeaseActive(): boolean {
  return false
}

export function toolMayMutateFiles(_payload: unknown): boolean {
  return false
}

export function toolChangedPath(_payload: unknown): string {
  return ''
}

export function runtimeSessionOwner(_sessionId: string): unknown {
  return null
}

export function storedSessionIdForRuntimeId(_sessionId: string): string | undefined {
  return undefined
}

export function takeCompressDeferred(_sessionId: string): unknown {
  return undefined
}

export function nativeNoticeInput(..._args: unknown[]): unknown {
  return null
}

export function providerWaitText(text: unknown): string {
  return String(text ?? '')
}

export function playCompletionSound(_sessionId: string): void {}
export function triggerHaptic(_kind: string): void {}
export function burstVibeHearts(): void {}
export function leaveIntroOnLayout(): void {}
export function invalidateSlashCompletions(): void {}
export function rememberSentImageSource(..._args: unknown[]): void {}
export function markReviewArrival(..._args: unknown[]): void {}
export function retireStop(_sessionId: string): void {}

export function notify(..._args: unknown[]): void {}
export function notifyError(..._args: unknown[]): void {}
export function dispatchNativeNotification(..._args: unknown[]): void {}
export function noteTurnSettled(..._args: unknown[]): void {}
export function noteFreeTierTurnComplete(..._args: unknown[]): void {}
export function noteSkillManageComplete(..._args: unknown[]): void {}
export function noteTaskFinished(..._args: unknown[]): void {}
export function pruneDelegateFallbackSubagents(..._args: unknown[]): void {}
export function pruneFinishedSessionSubagents(..._args: unknown[]): void {}
export function refreshBackgroundProcesses(..._args: unknown[]): void {}
export function refreshSupportedSessionControlAfterTurn(..._args: unknown[]): void {}
export function reportInstallMethodWarning(..._args: unknown[]): void {}
export function requestDesktopOnboarding(..._args: unknown[]): void {}
export function requestDesktopOnboardingForCredentialWarning(..._args: unknown[]): void {}
export function broadcastSessionsChanged(..._args: unknown[]): void {}
export function broadcastTranscriptChanged(..._args: unknown[]): void {}
export function lightDesktopMessagingCompletion(..._args: unknown[]): void {}
export function reconcileApprovalModeForOwner(..._args: unknown[]): void {}
export function reconcilePendingSubmissions(..._args: unknown[]): void {}
export function reconcileSessionCompacting(..._args: unknown[]): void {}
export function recordPreviewArtifact(..._args: unknown[]): void {}
export function reofferPreviewArtifact(..._args: unknown[]): void {}
export function restoreSessionTodosFromSnapshot(..._args: unknown[]): void {}
export function clearActiveSessionTodos(..._args: unknown[]): void {}
export function clearAgentNotice(..._args: unknown[]): void {}
export function clearAllPrompts(..._args: unknown[]): void {}
export function clearBillingBlock(..._args: unknown[]): void {}
export function clearSessionToolProgress(..._args: unknown[]): void {}
export function clearSettledClarifyRequest(..._args: unknown[]): void {}
export function clearToolProgress(..._args: unknown[]): void {}
export function continueReplyPause(..._args: unknown[]): void {}
export function endContinuedReplyPause(..._args: unknown[]): void {}
export function markReplyPaused(..._args: unknown[]): void {}
export function markPetUnread(..._args: unknown[]): void {}
export function showAgentNotice(..._args: unknown[]): void {}
export function followActiveSessionCwd(..._args: unknown[]): void {}
export function notifyWorkspaceChanged(..._args: unknown[]): void {}
export function applyGoalStatusText(..._args: unknown[]): void {}
export function applySessionTitle(..._args: unknown[]): void {}
export function billingCtaLabel(..._args: unknown[]): string {
  return ''
}
export function runBillingRecovery(..._args: unknown[]): void {}
export function setActiveSessionId(..._args: unknown[]): void {}
export function setBillingBlock(..._args: unknown[]): void {}
export function setCurrentBranch(..._args: unknown[]): void {}
export function setCurrentCwdTransient(..._args: unknown[]): void {}
export function setCurrentFastMode(..._args: unknown[]): void {}
export function setCurrentPersonality(..._args: unknown[]): void {}
export function setCurrentReasoningEffort(..._args: unknown[]): void {}
export function setCurrentReasoningEffortWire(..._args: unknown[]): void {}
export function setCurrentServiceTier(..._args: unknown[]): void {}
export function setCurrentUsage(..._args: unknown[]): void {}
export function setPetActivity(..._args: unknown[]): void {}
export function setSessionCompacting(..._args: unknown[]): void {}
export function setSessionDraftingTool(..._args: unknown[]): void {}
export function setSessionProviderWait(..._args: unknown[]): void {}
export function setSessionTodos(..._args: unknown[]): void {}
export function setTerminalBackend(..._args: unknown[]): void {}
export function setToolProgress(..._args: unknown[]): void {}
export function setTurnStartedAt(..._args: unknown[]): void {}
export function setWorkspaceCwdOwner(..._args: unknown[]): void {}
export function setYoloActive(..._args: unknown[]): void {}
export function upsertSubagent(..._args: unknown[]): void {}
export function flashPetActivity(..._args: unknown[]): void {}
