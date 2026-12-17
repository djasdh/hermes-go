// @ts-nocheck

// MIT · apps/desktop/src/app/chat/composer/hooks/use-mic-recorder.ts · SHA-256 0a384fbce27db9367b005fbb1f35a86a1857a99afc590e20aea20035d81b7c74

const hostHas = (_capability: string): boolean => false

export interface MicRecorderErrorCopy {
  microphoneAccessDenied: string
  microphoneConstraintsUnsupported: string
  microphoneInUse: string
  microphoneNeedsHttps: string
  microphonePermissionDenied: string
  microphoneStartFailed: string
  microphoneUnsupported: string
  noMicrophone: string
}

function unsupportedMicrophone(copy: MicRecorderErrorCopy): string {
  return hostHas('webappCopy') && window.isSecureContext === false
    ? copy.microphoneNeedsHttps
    : copy.microphoneUnsupported
}

export function micError(error: unknown, copy: MicRecorderErrorCopy): Error {
  const name = error instanceof DOMException ? error.name : ''

  if (name === 'NotAllowedError' || name === 'SecurityError') {
    return new Error(copy.microphonePermissionDenied)
  }

  if (name === 'NotFoundError' || name === 'DevicesNotFoundError') {
    return new Error(copy.noMicrophone)
  }

  if (name === 'NotReadableError' || name === 'TrackStartError') {
    return new Error(copy.microphoneInUse)
  }

  if (name === 'OverconstrainedError') {
    return new Error(copy.microphoneConstraintsUnsupported)
  }

  if (name === 'NotSupportedError') {
    return new Error(unsupportedMicrophone(copy))
  }

  if (error instanceof DOMException) {
    return new Error(copy.microphoneStartFailed)
  }

  if (error instanceof Error) {
    return error
  }

  return new Error(copy.microphoneStartFailed)
}
