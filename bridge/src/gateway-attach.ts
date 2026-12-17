/** Canonical attach seam used by the headless host. */
export {
  DirectAttachProvider,
  LocalCliAttachProvider,
  buildAttachArgs,
  connectionFromAttachPayload,
  parseLastJsonLine,
} from './attach.ts'
export type {
  AttachContext,
  DirectAttachOptions,
  GatewayAttachProvider,
  LocalCliAttachOptions,
} from './attach.ts'
