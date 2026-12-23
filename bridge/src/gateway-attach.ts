/** Direct grant provider seam (including remote Cookie mode and legacy token mode). */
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
