// @ts-nocheck
// MIT · NousResearch/hermes-agent · extract-transcript.mjs 自动生成，勿手改。
import { sameAttachmentTurn } from "./src/lib/chat-messages/attachment-turn.ts";
import { toChatMessages } from "./src/lib/chat-messages/hydration.ts";
import {
  appendAssistantTextPart,
  appendReasoningPart,
  assistantTextPart,
  branchableAt,
  branchRowSessions,
  chatMessageText,
  collectUnspokenTurnSpeech,
  completeOpenTimelineParts,
  dedupeRepeatedTextInParts,
  finalizeInterruptedMessages,
  lastTextPartText,
  mergeFinalAssistantText,
  messageRowIds,
  normalizeWs,
  partsText,
  reasoningPart,
  reasoningTextFromDetails,
  renderMediaTags,
  textPart,
  transcriptTipSession
} from "./src/lib/chat-messages/parts.ts";
import {
  branchGroupForUser,
  isLocalSystemNotice,
  preserveLocalAssistantErrors,
  preserveLocalSystemNotices,
  reconcileLocalAssistantTimeline,
  spliceOlderPreservedRows
} from "./src/lib/chat-messages/reconciliation.ts";
import { textFromUnknown, withStringText } from "./src/lib/chat-messages/text-coerce.ts";
import {
  concatPartsByToolCall,
  hasUnresolvedToolCall,
  isRedeliveredToolEvent,
  keepWaitingToolCallsRunning,
  markQueuedPromptStarted,
  parseStoredToolResult,
  QUESTION_CARD_TOOLS,
  queuedPromptAwaitsNextTurn,
  rearmRunningToolTail,
  restorePendingBlockingToolCall,
  restorePendingClarifyToolCall,
  sealOpenToolParts,
  settlePendingClarifyToolCall,
  stripPendingClarifyProjectionForCache,
  toolCallOwnerMessageId,
  toolEventOwnerMessageId,
  upsertToolPart,
  withUniqueToolCallIdsWithinMessage
} from "./src/lib/chat-messages/tool-parts.ts";
import { transcriptRowIds } from "./src/app/session/hooks/use-session-actions/pending-turn-identity.ts";
import { persistedTurnsEquivalent } from "./src/app/session/hooks/use-session-actions/pending-turn-identity.ts";
import { withoutPageTruncatedCoveredPrefix } from "./src/lib/chat-messages/coverage.ts";
import { conflictingTranscriptIdentity } from "./src/app/session/hooks/use-session-actions/pending-turn-identity.ts";
import { parseErrorSurface } from "./src/lib/error-surface.ts";
import {
  acknowledgedTranscriptBoundary,
  conflictingTranscriptIdentity as conflictingTranscriptIdentity2,
  transcriptRowIds as transcriptRowIds2
} from "./src/app/session/hooks/use-session-actions/pending-turn-identity.ts";
import { withoutCoveredAssistantPrefix } from "./src/lib/chat-messages/coverage.ts";
import { parseErrorSurface as parseErrorSurface2 } from "./src/lib/error-surface.ts";
import {
  withoutCoveredAssistantPrefix as withoutCoveredAssistantPrefix2,
  withoutPageTruncatedCoveredPrefix as withoutPageTruncatedCoveredPrefix2
} from "./src/lib/chat-messages/coverage.ts";
import { scheduleStreamWork } from "./src/lib/stream-work-clock.ts";
export function createTranscript(storagePort: Storage | null) {
var __getOwnPropNames = Object.getOwnPropertyNames;
var __esm = (fn, res, err) => function __init() {
  if (err) throw err[0];
  try {
    return fn && (res = (0, fn[__getOwnPropNames(fn)[0]])(fn = 0)), res;
  } catch (e) {
    throw err = [e], e;
  }
};

// lib/chat-messages/index.ts






var init_chat_messages = __esm({
  "lib/chat-messages/index.ts"() {
  }
});

// components/assistant-ui/reference-kinds.ts
function textWithoutReferenceLines(text) {
  return text.split("\n").filter((line) => !REFERENCE_LINE_RE.test(line.trimEnd())).join("\n").trim();
}
var FILE_PATHS, TERMINAL_PATHS, REFERENCE_STYLES, KNOWN, REFERENCE_PATTERN, REFERENCE_LINE_RE;
var init_reference_kinds = __esm({
  "components/assistant-ui/reference-kinds.ts"() {
    FILE_PATHS = [
      "M14 3v4a1 1 0 0 0 1 1h4",
      "M17 21h-10a2 2 0 0 1 -2 -2v-14a2 2 0 0 1 2 -2h7l5 5v11a2 2 0 0 1 -2 2",
      "M9 9l1 0",
      "M9 13l6 0",
      "M9 17l6 0"
    ];
    TERMINAL_PATHS = ["M5 7l5 5l-5 5", "M12 19l7 0"];
    REFERENCE_STYLES = {
      file: { codicon: "file", paths: FILE_PATHS, label: "Files" },
      folder: {
        codicon: "folder",
        paths: [
          "M5 19l2.757 -7.351a1 1 0 0 1 .936 -.649h12.307a1 1 0 0 1 .986 1.164l-.996 5.211a2 2 0 0 1 -1.964 1.625h-14.026a2 2 0 0 1 -2 -2v-11a2 2 0 0 1 2 -2h4l3 3h7a2 2 0 0 1 2 2v2"
        ],
        label: "Folders"
      },
      url: {
        codicon: "globe",
        paths: [
          "M9 15l6 -6",
          "M11 6l.463 -.536a5 5 0 0 1 7.071 7.072l-.534 .464",
          "M13 18l-.397 .534a5.068 5.068 0 0 1 -7.127 0a4.972 4.972 0 0 1 0 -7.071l.524 -.463"
        ],
        label: "Links"
      },
      image: {
        codicon: "file-media",
        paths: [
          "M15 8h.01",
          "M3 6a3 3 0 0 1 3 -3h12a3 3 0 0 1 3 3v12a3 3 0 0 1 -3 3h-12a3 3 0 0 1 -3 -3v-12",
          "M3 16l5 -5c.928 -.893 2.072 -.893 3 0l5 5",
          "M14 14l1 -1c.928 -.893 2.072 -.893 3 0l3 3"
        ],
        label: "Images"
      },
      tool: {
        codicon: "tools",
        paths: ["M7 10h3v-3l-3.5 -3.5a6 6 0 0 1 8 8l6 6a2 2 0 0 1 -3 3l-6 -6a6 6 0 0 1 -8 -8l3.5 3.5"],
        label: "Tools"
      },
      line: {
        codicon: "list-selection",
        paths: ["M5 9l14 0", "M5 15l14 0", "M11 4l-4 16", "M17 4l-4 16"],
        label: "Lines"
      },
      terminal: { codicon: "terminal", paths: TERMINAL_PATHS, label: "Terminal" },
      session: {
        codicon: "comment-discussion",
        paths: ["M4 4h16v2.172a2 2 0 0 1 -.586 1.414l-4.414 4.414v7l-6 2v-8.5l-4.48 -4.928a2 2 0 0 1 -.52 -1.345v-2.227"],
        label: "Sessions"
      },
      git: { codicon: "git-branch", paths: ["M7 18l0 -12", "M7 8a2 2 0 1 0 0 -4a2 2 0 0 0 0 4"], label: "Git" },
      diff: { codicon: "diff", paths: ["M12 5l0 14", "M5 12l14 0"], label: "Changes" },
      staged: { codicon: "diff-added", paths: ["M12 5l0 14", "M5 12l14 0"], label: "Staged" },
      command: { codicon: "terminal", paths: TERMINAL_PATHS, label: "Commands" },
      skill: { codicon: "zap", paths: ["M13 3l0 7l6 0l-8 11l0 -7l-6 0l8 -11"], label: "Skills" },
      theme: {
        codicon: "symbol-color",
        paths: [
          "M3 21v-4a4 4 0 1 1 4 4h-4",
          "M21 3a16 16 0 0 0 -12.8 10.2",
          "M21 3a16 16 0 0 1 -10.2 12.8",
          "M10.6 9a9 9 0 0 1 4.4 4.4"
        ],
        label: "Themes"
      },
      emoji: { codicon: "smiley", paths: [], label: "Emoji" },
      other: { codicon: "symbol-misc", paths: FILE_PATHS, label: "Other" }
    };
    KNOWN = new Set(Object.keys(REFERENCE_STYLES));
    REFERENCE_PATTERN = /@(file|folder|url|image|tool|line|terminal|session):(`[^`\n]+`|"[^"\n]+"|'[^'\n]+'|\S+)/;
    REFERENCE_LINE_RE = new RegExp(`^(?:${REFERENCE_PATTERN.source})$`);
  }
});

// lib/embedded-images.ts
function isImageMimeCode(code) {
  return code >= 48 && code <= 57 || code >= 65 && code <= 90 || code >= 97 && code <= 122 || code === 43 || code === 45 || code === 46 || code === 95;
}
function isBase64Code(code) {
  return code >= 48 && code <= 57 || code >= 65 && code <= 90 || code >= 97 && code <= 122 || code === 43 || code === 47 || code === 61;
}
function readDataImageUrl(text, start) {
  if (!text.startsWith(DATA_IMAGE_PREFIX, start)) {
    return null;
  }
  let cursor = start + DATA_IMAGE_PREFIX.length;
  while (cursor < text.length && isImageMimeCode(text.charCodeAt(cursor))) {
    cursor += 1;
  }
  if (cursor === start + DATA_IMAGE_PREFIX.length || !text.startsWith(BASE64_MARKER, cursor)) {
    return null;
  }
  cursor += BASE64_MARKER.length;
  const base64Start = cursor;
  while (cursor < text.length && isBase64Code(text.charCodeAt(cursor))) {
    cursor += 1;
  }
  if (cursor - base64Start < MIN_EMBEDDED_IMAGE_BASE64_LENGTH) {
    return null;
  }
  return { end: cursor, url: text.slice(start, cursor) };
}
function embeddedImageRemovalRange(text, dataStart, dataEnd) {
  let start = dataStart;
  let end = dataEnd;
  const openSearchStart = Math.max(0, dataStart - JSON_IMAGE_OPEN_MAX);
  const openMatch = text.slice(openSearchStart, dataStart).match(JSON_IMAGE_OPEN_RE);
  if (openMatch?.index !== void 0) {
    const close = text.slice(dataEnd, dataEnd + JSON_IMAGE_CLOSE_MAX).match(JSON_IMAGE_CLOSE_RE);
    if (close) {
      start = openSearchStart + openMatch.index;
      end = dataEnd + close[0].length;
    }
  }
  return { end, start };
}
function extractEmbeddedImages(text) {
  if (!text || !text.includes(DATA_IMAGE_PREFIX)) {
    return { cleanedText: text, images: [] };
  }
  const images = [];
  const pieces = [];
  let appendCursor = 0;
  let searchCursor = 0;
  while (searchCursor < text.length) {
    const dataStart = text.indexOf(DATA_IMAGE_PREFIX, searchCursor);
    if (dataStart === -1) {
      break;
    }
    const dataUrl = readDataImageUrl(text, dataStart);
    if (!dataUrl) {
      searchCursor = dataStart + DATA_IMAGE_PREFIX.length;
      continue;
    }
    const range = embeddedImageRemovalRange(text, dataStart, dataUrl.end);
    pieces.push(text.slice(appendCursor, range.start));
    images.push(dataUrl.url);
    appendCursor = range.end;
    searchCursor = range.end;
  }
  if (!images.length) {
    return { cleanedText: text, images: [] };
  }
  pieces.push(text.slice(appendCursor));
  return { cleanedText: pieces.join(""), images };
}
function embeddedImageUrls(text) {
  return extractEmbeddedImages(text).images;
}
function textWithoutEmbeddedImages(text) {
  return extractEmbeddedImages(text).cleanedText;
}
var DATA_IMAGE_PREFIX, BASE64_MARKER, MIN_EMBEDDED_IMAGE_BASE64_LENGTH, JSON_IMAGE_OPEN_RE, JSON_IMAGE_CLOSE_RE, JSON_IMAGE_OPEN_MAX, JSON_IMAGE_CLOSE_MAX;
var init_embedded_images = __esm({
  "lib/embedded-images.ts"() {
    DATA_IMAGE_PREFIX = "data:image/";
    BASE64_MARKER = ";base64,";
    MIN_EMBEDDED_IMAGE_BASE64_LENGTH = 64;
    JSON_IMAGE_OPEN_RE = /\{\s*"type"\s*:\s*"image_url"\s*,\s*"image_url"\s*:\s*\{\s*"url"\s*:\s*"$/;
    JSON_IMAGE_CLOSE_RE = /^"\s*\}\s*\}/;
    JSON_IMAGE_OPEN_MAX = 96;
    JSON_IMAGE_CLOSE_MAX = 16;
  }
});

// lib/spoken-reply.ts
function isLiveTailReplyId(id) {
  return id.startsWith("assistant-stream-") || id.startsWith("inflight-assistant-");
}
var init_spoken_reply = __esm({
  "lib/spoken-reply.ts"() {
  }
});

// store/admitted-submissions.ts
function noteListedSubmissions(key, inputIds) {
  const ids = new Set(inputIds);
  listed.set(key, ids);
  listeners.forEach((listener) => listener(key, ids));
}
var listed, listeners;
var init_admitted_submissions = __esm({
  "store/admitted-submissions.ts"() {
    listed = /* @__PURE__ */ new Map();
    listeners = /* @__PURE__ */ new Set();
  }
});

// store/pending-submissions.ts
function readPendingSubmissions(session) {
  const entries = { ...parse(storagePort.getItem(LEGACY_KEY), {})[session] };
  for (let index = 0; index < storagePort.length; index += 1) {
    const key = storagePort.key(index);
    if (!key?.startsWith(ENTRY_PREFIX)) {
      continue;
    }
    const [owner, id] = parse(key.slice(ENTRY_PREFIX.length), []);
    const entry = parse(storagePort.getItem(key), null);
    if (owner === session && typeof id === "string" && entry) {
      entries[id] = entry;
    }
  }
  return entries;
}
function readPendingSubmission(session, id) {
  return parse(storagePort.getItem(entryKey(session, id)), null) ?? parse(storagePort.getItem(LEGACY_KEY), {})[session]?.[id];
}
function writeEntries(session, before, after) {
  for (const id of Object.keys(before)) {
    if (!(id in after)) {
      storagePort.removeItem(entryKey(session, id));
    }
  }
  for (const [id, entry] of Object.entries(after)) {
    if (JSON.stringify(before[id]) !== JSON.stringify(entry)) {
      storagePort.setItem(entryKey(session, id), JSON.stringify(entry));
    }
  }
  const legacy = parse(storagePort.getItem(LEGACY_KEY), {});
  if (session in legacy) {
    for (const [id, entry] of Object.entries(after)) {
      storagePort.setItem(entryKey(session, id), JSON.stringify(entry));
    }
    delete legacy[session];
    if (Object.keys(legacy).length) {
      storagePort.setItem(LEGACY_KEY, JSON.stringify(legacy));
    } else {
      storagePort.removeItem(LEGACY_KEY);
    }
  }
}
function mergeReceipt(held, next) {
  if (!held) {
    return next;
  }
  const [strong, weak] = rank(next) >= rank(held) ? [next, held] : [held, next];
  if (strong.status === "retired") {
    return strong;
  }
  const seen = laterFence(strong.seen, weak.seen);
  return {
    ...weak,
    ...strong,
    text: strong.text || weak.text,
    displayText: strong.displayText ?? weak.displayText,
    ...seen ? { seen } : {}
  };
}
function adoptJournal(from, to) {
  const stray = from === to ? {} : readPendingSubmissions(from);
  if (!Object.keys(stray).length) {
    return;
  }
  const before = readPendingSubmissions(to);
  const merged = { ...before };
  for (const [id, entry] of Object.entries(stray)) {
    merged[id] = mergeReceipt(merged[id], entry);
  }
  writeEntries(to, before, merged);
  writeEntries(from, stray, {});
}
function trackPendingSubmission(storedId, entry) {
  const key = journalKey(storedId);
  const lineage = JSON.stringify([storedId, key]);
  if (storedId !== key && !adoptedLineages.has(lineage)) {
    adoptJournal(storedId, key);
    adoptedLineages.add(lineage);
  }
  const held = readPendingSubmission(key, entry.id);
  storagePort.setItem(entryKey(key, entry.id), JSON.stringify(mergeReceipt(held, entry)));
}
function collectReceipts(value, known) {
  const receipts = /* @__PURE__ */ new Map();
  const admissionByInput = /* @__PURE__ */ new Map();
  for (const raw of value) {
    if (!raw || typeof raw.admission_id !== "string" || !["queued", "started", "unknown"].includes(raw.status)) {
      continue;
    }
    const id = raw.admission_id;
    const stale = isStale(raw, known);
    if (stale && known[id]?.status === "retired") {
      continue;
    }
    if (typeof raw.input_id === "string") {
      admissionByInput.set(raw.input_id, id);
    }
    receipts.set(id, {
      ...known[id],
      id,
      text: typeof raw.user === "string" ? raw.user : known[id]?.text ?? "",
      status: stale ? known[id].status : raw.status,
      ...Array.isArray(raw.controls) ? { controls: raw.controls.filter((c) => typeof c === "string") } : {}
    });
  }
  return { receipts, admissionByInput };
}
function projectQueue(current, receipts, admissionByInput, stillPending) {
  const order = new Map([...receipts.keys()].map((id, index) => [id, index]));
  const next = [];
  for (const entry of current) {
    const submissionId = queuedSubmissionId(entry);
    const receipt = receipts.get(admissionByInput.get(submissionId) ?? submissionId);
    if (receipt) {
      if (receipt.status !== "started") {
        next.push({ ...entry, id: receipt.id, serverStatus: receipt.status, serverControls: receipt.controls });
      }
      receipts.delete(receipt.id);
    } else if (!entry.serverStatus || stillPending.has(entry.id)) {
      next.push(entry);
    }
  }
  for (const receipt of receipts.values()) {
    if (receipt.status !== "started") {
      next.push({
        id: receipt.id,
        text: receipt.text,
        displayText: receipt.displayText,
        attachments: [],
        queuedAt: Date.now(),
        serverStatus: receipt.status,
        serverControls: receipt.controls
      });
    }
  }
  return inOwnerOrder(next, order);
}
function inOwnerOrder(entries, order) {
  const slots = entries.flatMap((entry, index) => order.has(entry.id) ? [index] : []);
  const listed2 = slots.map((index) => entries[index]).sort((a, b) => (order.get(a.id) ?? 0) - (order.get(b.id) ?? 0));
  const next = [...entries];
  slots.forEach((slot, index) => {
    next[slot] = listed2[index];
  });
  return next;
}
function updateKnownReceipts(known, value, fence) {
  for (const [id, entry] of Object.entries(known)) {
    if (entry.status && entry.status !== "retired" && !value.some((raw) => raw?.admission_id === id) && !predates(fence, entry.seen)) {
      known[id] = { id, text: "", status: "retired" };
    }
  }
  const retired = Object.keys(known).filter((id) => known[id].status === "retired");
  for (const id of retired.slice(0, Math.max(0, retired.length - RETIRED_MEMORY))) {
    delete known[id];
  }
  for (const raw of value) {
    if (typeof raw?.admission_id === "string" && !isStale(raw, known)) {
      const previous = known[raw.admission_id];
      known[raw.admission_id] = {
        ...previous,
        id: raw.admission_id,
        text: raw.user ?? previous?.text ?? "",
        // A steer in transfer reads `started` but can still go back to its queue place: it never
        // raises the admission's rank, so the owner's later `queued` listing repaints its card.
        status: raw.steering === true ? previous?.status ?? "queued" : raw.status,
        ...fence && !predates(fence, previous?.seen) ? { seen: fence } : {}
      };
    }
  }
}
function reconcilePendingSubmissions(storedId, value, fence, held) {
  if (!Array.isArray(value)) {
    return;
  }
  const key = journalKey(storedId);
  adoptJournal(storedId, key);
  noteListedSubmissions(key, value.flatMap((raw) => typeof raw?.input_id === "string" ? [raw.input_id] : []));
  const before = readPendingSubmissions(key);
  const known = { ...before };
  const { receipts, admissionByInput } = collectReceipts(value, known);
  const stillPending = new Set(Object.values(known).filter((entry) => entry.status && entry.status !== "retired" && predates(fence, entry.seen) && !value.some((raw) => raw?.admission_id === entry.id)).map((entry) => entry.id));
  const current = getQueuedPrompts(key);
  const next = projectQueue(current, receipts, admissionByInput, stillPending);
  updateKnownReceipts(known, value, fence);
  writeEntries(key, before, known);
  if (JSON.stringify(current) !== JSON.stringify(next)) {
    writeSessionQueue(key, next);
  }
  reconcileQueueHold(key, held, fence);
}
function reconcileQueueHold(key, held, fence) {
  if (typeof held !== "boolean" || predates(fence, holdFences.get(key))) {
    return;
  }
  if (fence) {
    holdFences.set(key, fence);
  }
  reconcileOwnerQueueHold(key, held);
}
function pendingSnapshotFence(epoch, sequence) {
  return typeof epoch === "string" && epoch && typeof sequence === "number" && Number.isFinite(sequence) ? { epoch, sequence } : void 0;
}
function applyPending(key, rows, fence, held, current) {
  view = { queue: current?.queue ?? [], queueHeld: current?.queueHeld ?? false };
  try {
    reconcilePendingSubmissions(key, rows, fence, held);
    return view;
  } finally {
    view = void 0;
  }
}
var ENTRY_PREFIX, LEGACY_KEY, entryKey, parse, STATUS_RANK, journalKey, rank, laterFence, adoptedLineages, RETIRED_MEMORY, isStale, predates, holdFences, queuedSubmissionId, view, getQueuedPrompts, writeSessionQueue, reconcileOwnerQueueHold;
var init_pending_submissions = __esm({
  "store/pending-submissions.ts"() {
    init_admitted_submissions();
    ENTRY_PREFIX = "hermes.desktop.pendingSubmissions.v2:";
    LEGACY_KEY = "hermes.desktop.pendingSubmissions.v1";
    entryKey = (session, id) => `${ENTRY_PREFIX}${JSON.stringify([session, id])}`;
    parse = (raw, fallback) => {
      try {
        return raw ? JSON.parse(raw) : fallback;
      } catch {
        return fallback;
      }
    };
    STATUS_RANK = { queued: 0, started: 1, unknown: 2, retired: 3 };
    journalKey = (id) => id;
    rank = (entry) => STATUS_RANK[entry.status ?? ""] ?? -1;
    laterFence = (a, b) => a && b && a.epoch === b.epoch && b.sequence > a.sequence ? b : a ?? b;
    adoptedLineages = /* @__PURE__ */ new Set();
    RETIRED_MEMORY = 200;
    isStale = (raw, known) => (STATUS_RANK[raw.status] ?? 0) < (STATUS_RANK[known[raw.admission_id]?.status ?? ""] ?? -1);
    predates = (fence, seen) => Boolean(fence && seen && fence.epoch === seen.epoch && fence.sequence < seen.sequence);
    holdFences = /* @__PURE__ */ new Map();
    queuedSubmissionId = (entry) => entry.submissionId ?? entry.id;
    getQueuedPrompts = () => view.queue;
    writeSessionQueue = (_, rows) => view.queue = rows;
    reconcileOwnerQueueHold = (_, held) => view.queueHeld = held;
  }
});

// app/chat/transcript-backfill.ts

function unhideOpeningUserRows(messages) {
  const openingIndex = messages.findIndex((message) => message.role === "user");
  if (openingIndex < 0) {
    return messages;
  }
  const opening = messages[openingIndex];
  if (opening.display_kind !== "hidden") {
    return messages;
  }
  const content = opening.display_content ?? opening.content;
  if (content == null || content === "") {
    return messages;
  }
  return messages.map((message, index) => {
    if (index !== openingIndex) {
      return message;
    }
    const { display_kind: _hidden, ...rest } = message;
    return {
      ...rest,
      display_content: typeof content === "string" ? content : String(content)
    };
  });
}
function retiredOptimisticUserIndices(existing, olderPage) {
  const storedSubmissions = new Set(
    olderPage.flatMap(
      (message) => message.role === "user" && message.submissionId ? [`user-${message.submissionId}`] : []
    )
  );
  const retired = /* @__PURE__ */ new Set();
  if (storedSubmissions.size === 0) {
    return retired;
  }
  existing.forEach((message, index) => {
    if (message.role === "user" && message.rowId === void 0 && storedSubmissions.has(message.id)) {
      retired.add(index);
    }
  });
  return retired;
}
function mergeOlderTranscriptPage(existing, olderPage) {
  if (existing.length === 0 || olderPage.length === 0) {
    return existing;
  }
  const retired = retiredOptimisticUserIndices(existing, olderPage);
  const existingRowIndices = /* @__PURE__ */ new Map();
  const existingIdIndices = /* @__PURE__ */ new Map();
  const existingPartRowIndices = /* @__PURE__ */ new Map();
  existing.forEach((message, index) => {
    if (message.rowId !== void 0) {
      existingRowIndices.set(message.rowId, index);
    }
    for (const part of message.parts) {
      if (part.sourceRowId !== void 0) {
        existingPartRowIndices.set(part.sourceRowId, index);
      }
    }
    existingIdIndices.set(message.id, index);
  });
  const insertions = /* @__PURE__ */ new Map();
  let pending = [];
  let lastAnchor = -1;
  const heldRowAnchor = (row) => existingRowIndices.get(row) ?? existingPartRowIndices.get(row);
  const partRowAnchor = (message) => {
    const anchors = transcriptRowIds(message).map(heldRowAnchor);
    if (!anchors.length || anchors.includes(void 0)) {
      return void 0;
    }
    return message.rowId !== void 0 ? anchors[0] : anchors[anchors.length - 1];
  };
  for (const message of olderPage) {
    const anchor = (message.rowId !== void 0 ? existingRowIndices.get(message.rowId) : void 0) ?? existingIdIndices.get(message.id) ?? partRowAnchor(message);
    if (anchor === void 0) {
      pending.push(message);
      continue;
    }
    if (pending.length) {
      insertions.set(anchor, [...insertions.get(anchor) ?? [], ...pending]);
      pending = [];
    }
    lastAnchor = anchor;
  }
  if (pending.length) {
    const position = lastAnchor < 0 ? 0 : lastAnchor + 1;
    insertions.set(position, [...insertions.get(position) ?? [], ...pending]);
  }
  if (insertions.size === 0 && retired.size === 0) {
    return existing;
  }
  const merged = [];
  for (let index = 0; index <= existing.length; index++) {
    const additions = insertions.get(index);
    if (additions) {
      merged.push(...additions);
    }
    if (index < existing.length && !retired.has(index)) {
      merged.push(existing[index]);
    }
  }
  return merged;
}
var init_transcript_backfill = __esm({
  "app/chat/transcript-backfill.ts"() {
  }
});

// app/session/hooks/use-prompt-actions/utils.ts
function isForwardedReceipt(legacyAccepted, result) {
  return legacyAccepted && result?.forwarded === true && result.status === "queued";
}
function isVoiceStoppedReceipt(result) {
  return result?.voice_stopped === true;
}
var init_utils = __esm({
  "app/session/hooks/use-prompt-actions/utils.ts"() {
  }
});

// app/session/hooks/use-session-actions/committed-reply.ts
function isStrictAnswerTextExtension(next, previous) {
  const n = next.trim();
  const p = previous.trim();
  if (!p || !n) {
    return false;
  }
  return n.startsWith(p);
}
function replyAfterLastTool(message) {
  const lastTool = message.parts.findLastIndex((part) => part.type === "tool-call");
  return chatMessageText({ ...message, parts: message.parts.slice(lastTool + 1) });
}
function lastFoldedResponseText(message) {
  let afterTool = false;
  let text = "";
  for (const part of message.parts) {
    if (part.type === "tool-call") {
      afterTool = true;
      text = "";
      continue;
    }
    if (afterTool && part.type === "text") {
      text = textWithoutReferenceLines(part.text).trim();
    }
  }
  return afterTool ? text : "";
}
function committedFrom(message, live) {
  const opening = live.parts[0];
  if (opening?.type !== "tool-call") {
    return message;
  }
  const at = message.parts.findIndex((part) => part.type === "tool-call" && part.toolCallId === opening.toolCallId);
  return opening.toolCallId && at >= 0 ? { ...message, parts: message.parts.slice(at) } : null;
}
function committedReplyCovers(message, snapshot) {
  return Boolean(replyAfterLastTool(message).trim()) && isStrictAnswerTextExtension(spokenText(message), snapshot.replace(/\s+/g, " "));
}
function pageReplyCommittingLiveRow(page, committedNew, live, liveMessages) {
  if (live.role !== "assistant" || live.pending !== true || live.error || !isLiveTailReplyId(live.id)) {
    return -1;
  }
  const ownPrompt = liveMessages.slice(0, liveMessages.indexOf(live)).findLast((message) => message.role === "user");
  const pagePrompt = page.findLastIndex((message) => message.role === "user");
  if (pagePrompt < 0 || !promptText(ownPrompt) || promptText(ownPrompt) !== promptText(page[pagePrompt])) {
    return -1;
  }
  const said = spokenText(live).trim();
  return page.findIndex((message, index) => {
    const stored = index > pagePrompt && message.role === "assistant" && committedNew(message) ? committedFrom(message, live) : null;
    return stored !== null && committedReplyCovers(stored, said) && extendsBetweenWords(spokenText(stored).trim(), said);
  });
}
function extendsBetweenWords(stored, said) {
  const next = stored.charAt(said.length);
  return !next || !WORD_CHAR.test(next) || !WORD_CHAR.test(said.charAt(said.length - 1));
}
function storedTailPast(stored, streamed) {
  const shown = stored.trimStart();
  const said = streamed.trim();
  if (!shown.startsWith(said)) {
    return "";
  }
  const rest = shown.slice(said.length);
  const trailing = streamed.slice(streamed.trimEnd().length);
  return rest.startsWith(trailing) ? rest.slice(trailing.length) : rest;
}
function adoptStoredReply(live, stored) {
  const parts = [...stored.parts];
  const tail = parts.at(-1);
  const covered = tail?.type === "text" ? storedTailPast(rawText([tail]), rawTextAfterLastTool(live.parts)) : "";
  if (tail && covered) {
    parts[parts.length - 1] = {
      ...tail,
      storedTail: { end: rawText(live.parts).length + covered.length, text: covered }
    };
  }
  return { ...live, parts };
}
function livePlaceOnCommittedPage(page, committedNew, live, liveMessages) {
  const index = pageReplyCommittingLiveRow(page, committedNew, live, liveMessages);
  if (index < 0) {
    return null;
  }
  const stored = page[index];
  return { index, row: spokenText(stored).trim() === spokenText(live).trim() ? live : adoptStoredReply(live, stored) };
}
var spokenText, promptText, WORD_CHAR, rawText, rawTextAfterLastTool;
var init_committed_reply = __esm({
  "app/session/hooks/use-session-actions/committed-reply.ts"() {
    init_reference_kinds();
    init_chat_messages();
    init_spoken_reply();
    spokenText = (message) => message.parts.flatMap((part) => part.type === "text" ? [part.text] : []).join(" ").replace(/\s+/g, " ");
    promptText = (message) => message ? textWithoutReferenceLines(chatMessageText(message)).trim() : "";
    WORD_CHAR = /[\p{L}\p{N}_]/u;
    rawText = (parts) => parts.flatMap((part) => part.type === "text" ? [part.mediaSource ?? part.text] : []).join("");
    rawTextAfterLastTool = (parts) => rawText(parts.slice(parts.findLastIndex((part) => part.type === "tool-call") + 1));
  }
});

// app/session/hooks/use-session-actions/message-equivalence.ts

function chatPartsEquivalent(aPart, bPart) {
  if (aPart === bPart) {
    return true;
  }
  if (aPart.type !== bPart.type) {
    return false;
  }
  if (aPart.timestamp !== bPart.timestamp || aPart.completedAt !== bPart.completedAt) {
    return false;
  }
  if (aPart.type === "text" || aPart.type === "reasoning") {
    if (aPart.sourceRowId !== bPart.sourceRowId) {
      return false;
    }
    return aPart.text === bPart.text;
  }
  if (aPart.type === "tool-call") {
    const aCall = aPart;
    const bCall = bPart;
    if (aCall.toolCallId !== bCall.toolCallId || aCall.toolName !== bCall.toolName) {
      return false;
    }
    if (aCall.argsText !== bCall.argsText || aPart.clarifyRequestId !== bPart.clarifyRequestId) {
      return false;
    }
    const aHasResult = aCall.result !== void 0;
    const bHasResult = bCall.result !== void 0;
    return aHasResult === bHasResult;
  }
  const aPrimitive = aPart;
  const bPrimitive = bPart;
  const aKeys = Object.keys(aPrimitive).filter((k) => typeof aPrimitive[k] !== "object" || aPrimitive[k] === null);
  const bKeys = Object.keys(bPrimitive).filter((k) => typeof bPrimitive[k] !== "object" || bPrimitive[k] === null);
  if (aKeys.length !== bKeys.length) {
    return false;
  }
  return aKeys.every((k) => aPrimitive[k] === bPrimitive[k]);
}
function chatReactionsEquivalent(a, b) {
  const aList = a ?? [];
  const bList = b ?? [];
  if (aList === bList) {
    return true;
  }
  return aList.length === bList.length && aList.every((reaction, index) => reaction.emoji === bList[index].emoji && reaction.author === bList[index].author);
}
function chatMessagesEquivalent(a, b) {
  if (a.id !== b.id || a.rowId !== b.rowId || !persistedTurnsEquivalent(a.persistedTurn, b.persistedTurn) || a.role !== b.role || a.durableComplete !== b.durableComplete || a.recovered !== b.recovered || a.pending !== b.pending || a.error !== b.error || displayDescriptorsDiffer(a, b) || a.hidden !== b.hidden || a.branchGroupId !== b.branchGroupId || a.timestamp !== b.timestamp || a.completedAt !== b.completedAt || flagsDiffer(a, b) || !chatReactionsEquivalent(a.reactions, b.reactions)) {
    return false;
  }
  if (a.parts.length !== b.parts.length) {
    return false;
  }
  return a.parts.every((part, index) => chatPartsEquivalent(part, b.parts[index]));
}
var FLAG_FIELDS, flagsDiffer, displayDescriptorsDiffer;
var init_message_equivalence = __esm({
  "app/session/hooks/use-session-actions/message-equivalence.ts"() {
    FLAG_FIELDS = ["interim", "queuedTurnStarted", "continued", "voiceAside"];
    flagsDiffer = (a, b) => a.pluginCard?.cardId !== b.pluginCard?.cardId || FLAG_FIELDS.some((field) => (a[field] ?? false) !== (b[field] ?? false));
    displayDescriptorsDiffer = (a, b) => (a.errorSurface?.layer ?? null) !== (b.errorSurface?.layer ?? null) || (a.errorSurface?.code ?? null) !== (b.errorSurface?.code ?? null) || (a.errorSurface?.retryable ?? null) !== (b.errorSurface?.retryable ?? null) || // Safety-refused block: compare presence and notice.
    Boolean(a.contentRefused) !== Boolean(b.contentRefused) || (a.contentRefused?.notice ?? null) !== (b.contentRefused?.notice ?? null);
  }
});

// app/session/hooks/use-session-actions/optimistic-user-dedup.ts


function isLiveTailRow(message) {
  return message.pending === true || isLiveTailReplyId(message.id) || message.interim === true;
}
function isGatewaySystemMarker(message) {
  return message.role === "user" && chatMessageText(message).trimStart().startsWith("[System:");
}
function isPromptMessage(message) {
  return message.role === "user" && !isGatewaySystemMarker(message);
}
function latestPromptRunOf(messages, turnStartedAt) {
  const latestPromptIndex = messages.findLastIndex(isPromptMessage);
  const latestMarkerIndex = messages.findLastIndex(isGatewaySystemMarker);
  const latestPromptRun = [];
  if (latestPromptIndex >= 0 && latestMarkerIndex > latestPromptIndex && typeof turnStartedAt === "number" && messages.some(
    (candidate, index) => index > latestPromptIndex && index < latestMarkerIndex && candidate.role === "assistant" && !isLiveTailRow(candidate) && typeof candidate.timestamp === "number" && candidate.timestamp < turnStartedAt
  )) {
    return { latestPromptIndex, latestPromptRun };
  }
  for (let index = latestPromptIndex; index >= 0; index -= 1) {
    const candidate = messages[index];
    if (isPromptMessage(candidate)) {
      latestPromptRun.unshift(candidate);
      continue;
    }
    if (isGatewaySystemMarker(candidate) || candidate.role === "assistant" && isLiveTailRow(candidate)) {
      continue;
    }
    break;
  }
  return { latestPromptIndex, latestPromptRun };
}
function liveOptimisticUserRun(previousMessages, acknowledgedLocalIndex) {
  const newestOptimisticUser = [...previousMessages].reverse().find((message) => message.role === "user" && message.id.startsWith("user-"));
  const liveOptimisticUsers = /* @__PURE__ */ new Set();
  if (!newestOptimisticUser) {
    return liveOptimisticUsers;
  }
  for (let index = previousMessages.indexOf(newestOptimisticUser); index > acknowledgedLocalIndex; index -= 1) {
    const candidate = previousMessages[index];
    if (candidate.role === "user" && candidate.id.startsWith("user-")) {
      liveOptimisticUsers.add(candidate);
      continue;
    }
    if (candidate.role === "assistant" && isLiveTailRow(candidate)) {
      continue;
    }
    break;
  }
  return liveOptimisticUsers;
}
function refusedPromptCounterparts(messages) {
  return messages.filter((message) => message.role === "system" && message.contentRefused);
}
function optimisticUserAlreadyRepresented(message, liveOptimisticUsers, refusedCounterparts) {
  if (!liveOptimisticUsers.has(message)) {
    return true;
  }
  return refusedCounterparts.some(
    (refused) => textWithoutReferenceLines(chatMessageText(refused)) === textWithoutReferenceLines(chatMessageText(message))
  );
}
function optimisticUserMatchesCommitted(message, candidate) {
  return !conflictingTranscriptIdentity(message, candidate) && (candidate.submissionId !== void 0 && message.id === `user-${candidate.submissionId}` || textWithoutReferenceLines(chatMessageText(candidate)) === textWithoutReferenceLines(chatMessageText(message)) || sameAttachmentTurn(candidate, message));
}
function isOptimisticUserMessage(message) {
  return message.role === "user" && message.id.startsWith("user-");
}
function optimisticUserMatchedOnPage(message, lastStoredRowId, acknowledgedUserCandidates) {
  return message.rowId !== void 0 && message.rowId <= lastStoredRowId || acknowledgedUserCandidates.some((candidate) => optimisticUserMatchesCommitted(message, candidate));
}
function optimisticUserCoveredByTruncatedPage(previousMessages, index, nextMessages, hasCommittedNextUser) {
  if (hasCommittedNextUser) {
    return false;
  }
  const nextUserAfter = previousMessages.findIndex((candidate, at) => at > index && candidate.role === "user");
  const turnAssistants = previousMessages.slice(index + 1, nextUserAfter < 0 ? void 0 : nextUserAfter).filter((candidate) => candidate.role === "assistant");
  if (!turnAssistants.length) {
    return false;
  }
  const committedAssistants = nextMessages.filter((candidate) => candidate.role === "assistant" && !isLiveTailRow(candidate));
  return withoutPageTruncatedCoveredPrefix(committedAssistants, turnAssistants) !== null;
}
function optimisticUserPersistedOnPage(params) {
  const {
    acknowledgedUserCandidates,
    hasCommittedNextUser,
    index,
    lastStoredRowId,
    liveOptimisticUsers,
    message,
    nextMessages,
    previousMessages,
    refusedCounterparts
  } = params;
  if (optimisticUserAlreadyRepresented(message, liveOptimisticUsers, refusedCounterparts)) {
    return true;
  }
  if (optimisticUserMatchedOnPage(message, lastStoredRowId, acknowledgedUserCandidates)) {
    return true;
  }
  const laterPromptPersisted = previousMessages.some(
    (candidate, at) => at > index && isOptimisticUserMessage(candidate) && optimisticUserMatchedOnPage(candidate, lastStoredRowId, acknowledgedUserCandidates)
  );
  if (laterPromptPersisted) {
    return true;
  }
  return optimisticUserCoveredByTruncatedPage(previousMessages, index, nextMessages, hasCommittedNextUser);
}
function isInflightUserAlreadyPersisted(params) {
  const { inflightUser, latestUserIndex, latestUserRun, messages, safelyPersisted, turnStartedAt } = params;
  if (safelyPersisted === true) {
    return true;
  }
  if (!inflightUser) {
    return false;
  }
  if (latestUserRun.some(
    (message) => textWithoutReferenceLines(chatMessageText(message)) === textWithoutReferenceLines(inflightUser)
  )) {
    return true;
  }
  if (typeof turnStartedAt !== "number") {
    return false;
  }
  if (latestUserIndex < 0) {
    const lastCommittedAssistant = messages.findLast(
      (message) => message.role === "assistant" && !isLiveTailRow(message)
    );
    return typeof lastCommittedAssistant?.timestamp === "number" && lastCommittedAssistant.timestamp >= turnStartedAt;
  }
  return latestUserRun.some(
    (message) => !isLiveTailRow(message) && typeof message.timestamp === "number" && message.timestamp >= turnStartedAt
  );
}
var init_optimistic_user_dedup = __esm({
  "app/session/hooks/use-session-actions/optimistic-user-dedup.ts"() {
    init_reference_kinds();
    init_chat_messages();
    init_spoken_reply();
  }
});

// app/session/hooks/use-session-actions/plugin-card-overlay.ts
function withoutStoredPluginCards(stored, live) {
  const storedCards = new Set(
    stored.flatMap(
      (message) => message.pluginCard ? [JSON.stringify([message.pluginCard.pluginId, message.pluginCard.cardId])] : []
    )
  );
  return live.filter(
    (message) => !message.pluginCard || !storedCards.has(JSON.stringify([message.pluginCard.pluginId, message.pluginCard.cardId]))
  );
}
var init_plugin_card_overlay = __esm({
  "app/session/hooks/use-session-actions/plugin-card-overlay.ts"() {
  }
});

// app/session/hooks/use-session-actions/utils.ts


function withAppendedText(message, suffix) {
  let appended = false;
  const parts = message.parts.map((part) => {
    if (part.type !== "text" || appended) {
      return part;
    }
    appended = true;
    return { ...part, text: `${part.text}${suffix}` };
  });
  return appended ? { ...message, parts } : message;
}
function hasStructuralParts(message) {
  return message.parts.some((part) => part.type === "reasoning" || part.type === "tool-call");
}
function carryRowIdentity(next, previous) {
  const rowId2 = next.rowId === void 0 ? previous.rowId : void 0;
  const reactions = next.reactions === void 0 && previous.reactions?.length ? previous.reactions : void 0;
  if (rowId2 === void 0 && !reactions) {
    return next;
  }
  return {
    ...next,
    ...rowId2 !== void 0 ? { rowId: rowId2 } : {},
    ...reactions ? { reactions: [...reactions] } : {}
  };
}
function committedDuringTurn(turnStartedAt, committedAt) {
  return typeof turnStartedAt === "number" && typeof committedAt === "number" && committedAt >= turnStartedAt;
}
function preserveStructuralParts(message, previous) {
  const carried = previous.parts.filter((part) => part.type === "reasoning" || part.type === "tool-call");
  if (!carried.length) {
    return message;
  }
  const hasReasoning = message.parts.some((part) => part.type === "reasoning");
  const presentToolCallIds = new Set(
    message.parts.flatMap((part) => part.type === "tool-call" ? [part.toolCallId] : [])
  );
  const missing = carried.filter(
    (part) => part.type === "reasoning" ? !hasReasoning : !presentToolCallIds.has(part.toolCallId)
  );
  return missing.length ? { ...message, parts: [...missing, ...message.parts] } : message;
}
function reconcileDurableHistory(messages, previous) {
  const reconciled = reconcileResumeMessages(messages, previous);
  const withPendingTurn = preserveLocalPendingTurnMessages(reconciled, previous);
  return preserveLocalAssistantErrors(withPendingTurn, previous);
}
function reconcileResumeMessages(nextMessages, previousMessages) {
  if (!previousMessages.length) {
    return nextMessages;
  }
  const previousByRoleOrdinal = /* @__PURE__ */ new Map();
  const previousRoleCounts = /* @__PURE__ */ new Map();
  for (const message of previousMessages) {
    const ordinal = previousRoleCounts.get(message.role) ?? 0;
    previousRoleCounts.set(message.role, ordinal + 1);
    previousByRoleOrdinal.set(`${message.role}:${ordinal}`, message);
  }
  const nextRoleCounts = /* @__PURE__ */ new Map();
  return nextMessages.map((message) => {
    const ordinal = nextRoleCounts.get(message.role) ?? 0;
    nextRoleCounts.set(message.role, ordinal + 1);
    const previous = previousByRoleOrdinal.get(`${message.role}:${ordinal}`);
    if (!previous || conflictingTranscriptIdentity2(previous, message)) {
      return message;
    }
    const nextText = chatMessageText(message).trim();
    const previousText = chatMessageText(previous);
    const previousVisibleText = textWithoutEmbeddedImages(previousText);
    const previousTrimmed = previousVisibleText.trim();
    let preserved = message;
    if (localPendingSupersedes(previous, message)) {
      return withAuthoritativeTurnState(previous, message);
    }
    const sameText = nextText.length > 0 && (nextText === previousVisibleText || nextText === previousText.trim());
    const sameTurn = sameText || nextText.length > 0 && previousTrimmed.length > 0 && isStrictAnswerTextExtension(nextText, previousTrimmed) || message.role === "assistant" && previous.role === "assistant" && hasStructuralParts(previous) && !hasStructuralParts(message) && isLiveTailRow(previous) && isLiveTailRow(message);
    if (sameTurn) {
      preserved = preserveStructuralParts(preserved, previous);
      if (message.role === "assistant" && hasStructuralParts(previous) && !hasStructuralParts(message) && !isStrictAnswerTextExtension(nextText, previousVisibleText)) {
        const nonText = preserved.parts.filter((part) => part.type !== "text");
        const priorAnswer = previous.parts.filter((part) => part.type === "text");
        preserved = { ...preserved, parts: [...nonText, ...priorAnswer] };
      }
    }
    if (sameText && message.role === "user" && preserved.attachmentRefs === void 0 && previous.attachmentRefs?.length) {
      preserved = { ...preserved, attachmentRefs: [...previous.attachmentRefs] };
    }
    if (sameTurn) {
      preserved = carryRowIdentity(preserved, previous);
    }
    const previousImages = embeddedImageUrls(previousText);
    if (!previousImages.length || embeddedImageUrls(chatMessageText(preserved)).length) {
      return preserved;
    }
    if (nextText !== previousVisibleText) {
      return preserved;
    }
    return withAppendedText(preserved, previousImages.map((url) => `
${url}`).join(""));
  });
}
function committedFoldsOfLocalTurn(candidates, previous, index) {
  const start = previous.findLastIndex((row, at) => at < index && isPromptMessage(row));
  const end = previous.findIndex((row, at) => at > index && isPromptMessage(row));
  const turnToolIds = new Set(
    previous.slice(start + 1, end < 0 ? void 0 : end).flatMap(toolCallIdsOf).filter(Boolean)
  );
  const owner = previous[start];
  const ownerRowIds = owner ? transcriptRowIds2(owner) : [];
  const anchor = owner ? candidates.findIndex((row) => row.id === owner.id || transcriptRowIds2(row).some((id) => ownerRowIds.includes(id))) : -1;
  const from = anchor >= 0 ? anchor : end < 0 ? candidates.findLastIndex(isPromptMessage) : candidates.length;
  const until = candidates.findIndex((row, at) => at > from && isPromptMessage(row));
  const segment = new Set(candidates.slice(from + 1, until < 0 ? void 0 : until));
  return candidates.filter(
    (row) => row.role === "assistant" && !isLiveTailRow(row) && (segment.has(row) || toolCallIdsOf(row).some((id) => turnToolIds.has(id)))
  );
}
function durableFoldCoversLiveResponse(folds, live) {
  const liveToolIds = toolCallIdsOf(live);
  const sealed = live.pending !== true || live.interim === true;
  if (!folds.length || liveToolIds.some((id) => !id)) {
    return false;
  }
  const liveTexts = textPartsOf(live);
  const answer = liveToolIds.length ? lastFoldedResponseText(live) : textWithoutReferenceLines(chatMessageText(live)).trim();
  if (!answer && !liveTexts.length && !liveToolIds.length) {
    return false;
  }
  const foldedToolIds = new Set(folds.flatMap(toolCallIdsOf));
  if (!liveToolIds.every((id) => foldedToolIds.has(id))) {
    return false;
  }
  if (sealed && liveTexts.every((text) => folds.some((fold) => foldCarriesText(fold, text)))) {
    return true;
  }
  return Boolean(answer) && folds.some((fold) => {
    const folded = lastFoldedResponseText(fold);
    return folded === answer || isStrictAnswerTextExtension(folded, answer);
  });
}
function preserveLocalPendingTurnMessages(nextMessages, previousMessages) {
  if (!previousMessages.length) {
    return nextMessages;
  }
  const acknowledged = acknowledgedTranscriptBoundary(nextMessages, previousMessages);
  const remainingNext = nextMessages.slice(acknowledged.storedIndex + 1);
  const acknowledgedTurn = nextMessages.slice(Math.max(0, acknowledged.storedIndex));
  const storedRowIds = new Set(nextMessages.flatMap(transcriptRowIds2));
  const lastStoredRowId = [...storedRowIds].reduce((last, rowId2) => Math.max(last, rowId2), 0);
  const nextByRoleOrdinal = /* @__PURE__ */ new Map();
  const nextRoleCounts = /* @__PURE__ */ new Map();
  for (const message of remainingNext) {
    if (isGatewaySystemMarker(message)) {
      continue;
    }
    const ordinal = nextRoleCounts.get(message.role) ?? 0;
    nextRoleCounts.set(message.role, ordinal + 1);
    nextByRoleOrdinal.set(`${message.role}:${ordinal}`, message);
  }
  const nextIds = new Set(nextMessages.map((message) => message.id));
  const previousRoleCounts = /* @__PURE__ */ new Map();
  const liveOptimisticUsers = liveOptimisticUserRun(previousMessages, acknowledged.localIndex);
  const newestAuthoritativeUser = [...remainingNext].reverse().find((message) => message.role === "user");
  const acknowledgedUserCandidates = remainingNext.filter(
    (message) => message.role === "user" && !isGatewaySystemMarker(message) && (message.rowId !== void 0 || message === newestAuthoritativeUser)
  );
  const contentRefusedCounterparts = refusedPromptCounterparts(nextMessages);
  const hasCommittedNextUser = nextMessages.some(isCommittedPrompt);
  const preserved = [];
  const replacements = /* @__PURE__ */ new Map();
  let crossedUserBoundary = false;
  for (const [index, message] of previousMessages.entries()) {
    if (index <= acknowledged.localIndex || isGatewaySystemMarker(message)) {
      continue;
    }
    crossedUserBoundary ||= message.role === "user" || message.role === "system";
    const candidates = (crossedUserBoundary ? remainingNext : acknowledgedTurn).filter(
      (candidate) => !conflictingTranscriptIdentity2(message, candidate)
    );
    const ordinal = previousRoleCounts.get(message.role) ?? 0;
    previousRoleCounts.set(message.role, ordinal + 1);
    const isOptimisticUser = message.role === "user" && message.id.startsWith("user-");
    const isPendingAssistant = message.role === "assistant" && (message.pending === true || message.id.startsWith("assistant-stream-"));
    const isSettledUnpersistedAssistant = index === previousMessages.length - 1 && message.role === "assistant" && message.pending !== true && message.interim !== true && message.hidden !== true && message.rowId === void 0 && chatMessageText(message).trim() !== "" && !nextByRoleOrdinal.has(`assistant:${ordinal}`);
    if (!isOptimisticUser && !isPendingAssistant && !isSettledUnpersistedAssistant) {
      continue;
    }
    if (nextIds.has(message.id)) {
      if (isPendingAssistant) {
        const existing = nextMessages.find((candidate) => candidate.id === message.id);
        if (existing && localPendingSupersedes(message, existing)) {
          replacements.set(message.id, withAuthoritativeTurnState(message, existing));
        }
      }
      continue;
    }
    if (isOptimisticUser && optimisticUserPersistedOnPage({
      acknowledgedUserCandidates,
      hasCommittedNextUser,
      index,
      lastStoredRowId,
      liveOptimisticUsers,
      message,
      nextMessages,
      previousMessages,
      refusedCounterparts: contentRefusedCounterparts
    })) {
      continue;
    }
    if (isPendingAssistant && message.durableComplete === true && message.rowId !== void 0 && message.rowId <= lastStoredRowId) {
      continue;
    }
    const receiptRowIds = message.persistedTurn?.row_ids ?? [];
    if (isPendingAssistant && message.pending !== true && receiptRowIds.length > 0 && receiptRowIds.every((rowId2) => rowId2 <= lastStoredRowId && !storedRowIds.has(rowId2))) {
      continue;
    }
    const ordinalMatch = nextByRoleOrdinal.get(`${message.role}:${ordinal}`);
    const authoritative = ordinalMatch && !conflictingTranscriptIdentity2(message, ordinalMatch) ? ordinalMatch : void 0;
    if ((isPendingAssistant || isSettledUnpersistedAssistant) && message.pending !== true && candidates.some(
      (candidate) => candidate.role === "assistant" && textWithoutReferenceLines(chatMessageText(candidate)) === textWithoutReferenceLines(chatMessageText(message))
    )) {
      continue;
    }
    if (authoritative) {
      if (isPendingAssistant) {
        if (!localPendingSupersedes(message, authoritative) && !settledReplyOverEmptyShell(message, authoritative)) {
          continue;
        }
        replacements.set(authoritative.id, withAuthoritativeTurnState(message, authoritative));
        continue;
      }
      if (textWithoutReferenceLines(chatMessageText(authoritative)) === textWithoutReferenceLines(chatMessageText(message))) {
        continue;
      }
    }
    if (isPendingAssistant) {
      const nextText = textWithoutReferenceLines(chatMessageText(message));
      const committedMatch = candidates.find(
        (candidate) => candidate.role === "assistant" && !isLiveTailRow(candidate) && (textWithoutReferenceLines(chatMessageText(candidate)) === nextText || isStrictAnswerTextExtension(textWithoutReferenceLines(chatMessageText(candidate)), nextText))
      );
      if (committedMatch) {
        continue;
      }
      const committedPrefix = candidates.find(
        (candidate) => candidate.role === "assistant" && !isLiveTailRow(candidate) && isStrictAnswerTextExtension(nextText, textWithoutReferenceLines(chatMessageText(candidate)))
      );
      if (committedPrefix) {
        replacements.set(committedPrefix.id, {
          ...withAuthoritativeTurnState(message, committedPrefix),
          id: committedPrefix.id
        });
        continue;
      }
    }
    if (isPendingAssistant && durableFoldCoversLiveResponse(committedFoldsOfLocalTurn(candidates, previousMessages, index), message)) {
      continue;
    }
    preserved.push(message);
  }
  const withReplacements = replacements.size > 0 ? nextMessages.map((message) => replacements.get(message.id) ?? message) : nextMessages;
  return keepWaitingToolCallsRunning(spliceOlderPreservedRows(withReplacements, preserved), previousMessages);
}
function appendLiveSessionProjection(messages, projection) {
  const inflightUser = projection.inflight?.user?.trim() ?? "";
  const inflightAssistant = projection.inflight?.assistant ?? "";
  const inflightStreaming = Boolean(projection.inflight?.streaming);
  const rawCorrections = projection.inflight?.corrections ?? [];
  const rawOffsets = projection.inflight?.correction_offsets;
  const inflightCorrectionEntries = rawCorrections.map((correction, index) => ({ text: correction?.trim() ?? "", offset: rawOffsets?.[index] })).filter((entry) => entry.text);
  const inflightCorrections = inflightCorrectionEntries.map((entry) => entry.text);
  const correctionOffsetsUsable = inflightCorrectionEntries.length > 0 && inflightCorrectionEntries.every((entry) => typeof entry.offset === "number" && entry.offset >= 0);
  const inflightError = projection.inflight?.error?.trim() ?? "";
  const inflightErrorSurface = parseErrorSurface(projection.inflight?.error_surface);
  const queuedUser = projection.queued?.user?.trim() ?? "";
  if (!inflightUser && !inflightAssistant && !inflightStreaming && !inflightError && !queuedUser && !inflightCorrections.length) {
    return messages;
  }
  const sessionId = projection.session_id || "session";
  const projected = [];
  const latestUserIndex = messages.map((message) => message.role).lastIndexOf("user");
  const { latestPromptIndex, latestPromptRun } = latestPromptRunOf(messages, projection.turn_started_at);
  const persistedInLatestRun = (text) => latestPromptRun.some(
    (message) => textWithoutReferenceLines(chatMessageText(message)) === textWithoutReferenceLines(text)
  );
  const inflightUserAlreadyPersisted = isInflightUserAlreadyPersisted({
    inflightUser,
    latestUserIndex: latestPromptIndex,
    latestUserRun: latestPromptRun,
    messages,
    safelyPersisted: projection[safelyPersistedInflightUser],
    turnStartedAt: projection.turn_started_at
  });
  if (inflightUser && !inflightUserAlreadyPersisted) {
    const displayKind = projection.inflight?.display_kind;
    const typed = toChatMessages([
      {
        role: "user",
        content: inflightUser,
        ...displayKind ? { display_kind: displayKind } : {},
        ...displayKind && projection.inflight?.display_metadata !== void 0 ? { display_metadata: projection.inflight.display_metadata } : {}
      }
    ]);
    projected.push(...typed.map((message) => ({ ...message, id: `user-inflight-${sessionId}` })));
  }
  const liveStreamId = `assistant-stream-${sessionId}`;
  const liveAssistantOfCurrentTurn = (() => {
    const byStreamId = messages.find((message) => message.id === liveStreamId);
    if (byStreamId) {
      return byStreamId;
    }
    if (latestUserIndex < 0) {
      return null;
    }
    for (let index = messages.length - 1; index > latestUserIndex; index -= 1) {
      if (messages[index].role === "assistant") {
        return messages[index];
      }
    }
    return null;
  })();
  const turnAlreadyStructured = Boolean(
    liveAssistantOfCurrentTurn && hasStructuralParts(liveAssistantOfCurrentTurn) && isLiveTailRow(liveAssistantOfCurrentTurn)
  );
  const turnStartedAt = projection.turn_started_at;
  const committedAt = liveAssistantOfCurrentTurn?.timestamp;
  const turnAlreadyCommitted = Boolean(
    inflightUserAlreadyPersisted && !inflightError && liveAssistantOfCurrentTurn && !isLiveTailRow(liveAssistantOfCurrentTurn) && committedDuringTurn(turnStartedAt, committedAt) && committedReplyCovers(liveAssistantOfCurrentTurn, inflightAssistant)
  );
  const wantsAssistantRow = Boolean(
    inflightAssistant || inflightStreaming || inflightError || inflightUser && queuedUser
  );
  const projectAssistantDump = wantsAssistantRow && !turnAlreadyCommitted && !(turnAlreadyStructured && !inflightError);
  const committedPartial = liveAssistantOfCurrentTurn && !isLiveTailRow(liveAssistantOfCurrentTurn) ? liveAssistantOfCurrentTurn : null;
  const committedPartialAt = committedPartial ? messages.lastIndexOf(committedPartial) : -1;
  const committedPartialText = committedPartial ? chatMessageText(committedPartial) : "";
  const turnPartiallyCommitted = Boolean(
    projectAssistantDump && !inflightError && inflightStreaming && committedPartial && inflightUserAlreadyPersisted && !correctionOffsetsUsable && committedDuringTurn(turnStartedAt, committedAt) && (committedPartialText.trim() === inflightAssistant.trim() || isStrictAnswerTextExtension(inflightAssistant, committedPartialText))
  );
  const foldTarget = turnPartiallyCommitted ? committedPartial : null;
  const pushCorrection = (correction, index) => {
    if (persistedInLatestRun(correction)) {
      return;
    }
    projected.push({
      id: `user-inflight-correction-${index}-${sessionId}`,
      role: "user",
      parts: [textPart(correction)]
    });
  };
  if (projectAssistantDump && correctionOffsetsUsable && !inflightError && inflightAssistant) {
    let cursor = 0;
    for (const [index, entry] of inflightCorrectionEntries.entries()) {
      const boundary = Math.min(Math.max(entry.offset, cursor), inflightAssistant.length);
      const segment = inflightAssistant.slice(cursor, boundary);
      if (segment.trim()) {
        projected.push({
          id: `inflight-assistant-segment-${index}-${sessionId}`,
          role: "assistant",
          parts: [assistantTextPart(segment)],
          pending: false,
          interim: true
        });
      }
      cursor = boundary;
      pushCorrection(entry.text, index);
    }
    const tail = inflightAssistant.slice(cursor);
    projected.push({
      id: liveStreamId,
      role: "assistant",
      parts: tail.trim() ? [assistantTextPart(tail)] : [],
      pending: inflightStreaming
    });
  } else {
    if (projectAssistantDump) {
      const liveRow = {
        id: liveStreamId,
        role: "assistant",
        parts: inflightAssistant ? [assistantTextPart(inflightAssistant)] : [],
        pending: inflightStreaming,
        ...inflightError ? { error: inflightError } : {},
        ...inflightError && inflightErrorSurface ? { errorSurface: inflightErrorSurface } : {}
      };
      if (foldTarget) {
        projected.push(carryRowIdentity(preserveStructuralParts(liveRow, foldTarget), foldTarget));
      } else {
        projected.push(liveRow);
      }
    }
    for (const [index, correction] of inflightCorrections.entries()) {
      pushCorrection(correction, index);
    }
  }
  if (queuedUser) {
    projected.push({
      id: `user-queued-${sessionId}`,
      role: "user",
      parts: [textPart(queuedUser)]
    });
  }
  if (foldTarget) {
    return [...messages.slice(0, committedPartialAt), ...projected, ...messages.slice(committedPartialAt + 1)];
  }
  return projected.length ? [...messages, ...projected] : messages;
}
function overlayConcurrentMessageChanges(nextMessages, baselineMessages, currentMessages) {
  const baselineById = new Map(baselineMessages.map((message) => [message.id, message]));
  const nextIndexById = new Map(nextMessages.map((message, index) => [message.id, index]));
  let changed = false;
  const overlaid = [...nextMessages];
  const dropped = /* @__PURE__ */ new Set();
  let activationStreamIndex = overlaid.findIndex(
    (message) => message.role === "assistant" && message.id.startsWith("assistant-stream-") && !baselineById.has(message.id)
  );
  const committedOnPage = (current) => {
    const text = textWithoutReferenceLines(chatMessageText(current)).trim();
    const lastUser = overlaid.findLastIndex((message) => message.role === "user");
    const liveRows = transcriptRowIds2(current);
    return Boolean(text) && overlaid.some((message, index) => {
      if (!(index > lastUser) || message.role !== "assistant" || baselineById.has(message.id) || isLiveTailRow(message)) {
        return false;
      }
      if (liveRows.length && transcriptRowIds2(message).some((id) => liveRows.includes(id))) {
        return true;
      }
      return [chatMessageText(message), replyAfterLastTool(message)].some((full) => {
        const candidate = textWithoutReferenceLines(full).trim();
        return candidate === text || isStrictAnswerTextExtension(candidate, text) || isStrictAnswerTextExtension(text, candidate);
      });
    });
  };
  const representedByStoredRow = (current) => {
    const rows = transcriptRowIds2(current);
    return rows.length > 0 && rows.every(
      (id) => overlaid.some(
        (message) => message.id !== current.id && message.role === current.role && transcriptRowIds2(message).includes(id)
      )
    );
  };
  const committedNewRow = (message) => !baselineById.has(message.id) && !isLiveTailRow(message);
  const representedOnPage = (current) => (
    // The page can still carry the row's older streaming copy by id when it
    // was composed from the baseline; the committed row replaces both.
    current.role === "assistant" && current.pending !== true && !current.error && isLiveTailReplyId(current.id) && committedOnPage(current) || // A completion receipt bound this optimistic prompt to its stored row
    // while REST was in flight, so it differs from the pre-bind baseline only
    // by that row id. The page already carries the stored row under its own
    // id: the prompt is represented, not a new concurrent row.
    current.role === "user" && representedByStoredRow(current)
  );
  for (const current of withoutStoredPluginCards(nextMessages, currentMessages)) {
    const baseline = baselineById.get(current.id);
    const changedSinceBaseline = !baseline || !chatMessagesEquivalent(baseline, current);
    if (!changedSinceBaseline) {
      continue;
    }
    const nextIndex = nextIndexById.get(current.id);
    if (representedOnPage(current)) {
      if (nextIndex !== void 0) {
        dropped.add(current.id);
      }
      continue;
    }
    if (nextIndex !== void 0) {
      if (!chatMessagesEquivalent(overlaid[nextIndex], current)) {
        overlaid[nextIndex] = current;
        changed = true;
      }
      continue;
    }
    if (activationStreamIndex >= 0 && current.role === "assistant" && current.id.startsWith("assistant-stream-")) {
      const activationStream = overlaid[activationStreamIndex];
      const activationText = chatMessageText(activationStream);
      const currentText = chatMessageText(current);
      const replacement = activationText && !currentText.startsWith(activationText) ? { ...current, parts: concatPartsByToolCall(activationStream.parts, current.parts) } : current;
      nextIndexById.delete(activationStream.id);
      nextIndexById.set(current.id, activationStreamIndex);
      overlaid[activationStreamIndex] = replacement;
      activationStreamIndex = -1;
      changed = true;
      continue;
    }
    const committed = livePlaceOnCommittedPage(overlaid, committedNewRow, current, currentMessages);
    if (committed) {
      nextIndexById.set(current.id, committed.index);
      overlaid[committed.index] = committed.row;
      changed = true;
      continue;
    }
    nextIndexById.set(current.id, overlaid.length);
    overlaid.push(current);
    changed = true;
  }
  const currentIds = new Set(currentMessages.map((message) => message.id));
  const retired = (message) => dropped.has(message.id) || isLiveTailRow(message) && baselineById.has(message.id) && !currentIds.has(message.id);
  if (currentMessages.length && overlaid.some(retired)) {
    return overlaid.filter((message) => !retired(message));
  }
  return changed ? overlaid : nextMessages;
}
var hasStreamedContent, foldAnswerTextForCompare, streamedAnswerHoldsCommittedText, localPendingSupersedes, answerText, settledReplyOverEmptyShell, withAuthoritativeTurnState, toolCallIdsOf, textPartsOf, isCommittedPrompt, hasWholeLines, foldCarriesText, safelyPersistedInflightUser;
var init_utils2 = __esm({
  "app/session/hooks/use-session-actions/utils.ts"() {
    init_reference_kinds();
    init_chat_messages();
    init_chat_messages();
    init_embedded_images();
    init_spoken_reply();
    init_committed_reply();
    init_message_equivalence();
    init_optimistic_user_dedup();
    init_plugin_card_overlay();
    hasStreamedContent = (message) => chatMessageText(message).trim().length > 0 || hasStructuralParts(message);
    foldAnswerTextForCompare = (text) => textWithoutReferenceLines(text).replace(/\s+/g, "");
    streamedAnswerHoldsCommittedText = (local, authoritative) => {
      const foldedAuthoritative = foldAnswerTextForCompare(chatMessageText(authoritative));
      if (!foldedAuthoritative.length) {
        return false;
      }
      const authoritativeToolIds = toolCallIdsOf(authoritative);
      if (authoritativeToolIds.length > 0 && authoritativeToolIds.every((id) => toolCallIdsOf(local).includes(id))) {
        const localSegments = local.parts.flatMap(
          (part) => part.type === "text" ? [foldAnswerTextForCompare(part.text)] : []
        );
        return localSegments.some((segment) => segment.startsWith(foldedAuthoritative));
      }
      const foldedLocal = foldAnswerTextForCompare(chatMessageText(local));
      return foldedLocal.length > foldedAuthoritative.length && foldedLocal.startsWith(foldedAuthoritative);
    };
    localPendingSupersedes = (local, authoritative) => {
      if (local.role !== "assistant" || !isLiveTailRow(local)) {
        return false;
      }
      if (authoritative.error) {
        return false;
      }
      const authoritativeText = chatMessageText(authoritative).trim();
      if (isLiveTailRow(authoritative)) {
        if (!authoritativeText.length) {
          return hasStreamedContent(local);
        }
        const localText = chatMessageText(local).trim();
        return localText.length > authoritativeText.length && isStrictAnswerTextExtension(localText, authoritativeText);
      }
      if (local.pending !== true) {
        return false;
      }
      return hasStreamedContent(local) && streamedAnswerHoldsCommittedText(local, authoritative);
    };
    answerText = (message) => textWithoutReferenceLines(chatMessageText(message)).trim();
    settledReplyOverEmptyShell = (local, authoritative) => local.role === "assistant" && local.pending !== true && local.interim !== true && !local.error && authoritative.role === "assistant" && !isLiveTailRow(authoritative) && !authoritative.error && answerText(authoritative).length === 0 && answerText(local).length > 0;
    withAuthoritativeTurnState = (local, authoritative) => carryRowIdentity({ ...local, pending: authoritative.pending === true }, authoritative);
    toolCallIdsOf = (message) => message.parts.flatMap((part) => part.type === "tool-call" ? [part.toolCallId] : []);
    textPartsOf = (message) => message.parts.flatMap((part) => {
      const text = part.type === "text" ? textWithoutReferenceLines(part.text).trim() : "";
      return text ? [text] : [];
    });
    isCommittedPrompt = (message) => isPromptMessage(message) && !message.id.startsWith("user-inflight-") && !message.id.startsWith("user-queued-");
    hasWholeLines = (haystack, needle) => `
${haystack}
`.includes(`
${needle}
`);
    foldCarriesText = (fold, text) => fold.parts.some(
      (part) => part.type === "text" ? textWithoutReferenceLines(part.text).trim() === text : part.type === "reasoning" && hasWholeLines(part.text, text)
    );
    safelyPersistedInflightUser = /* @__PURE__ */ Symbol("safelyPersistedInflightUser");
  }
});

// app/session/hooks/use-session-actions/resume-reconcile.ts
init_chat_messages();

// app/session/hooks/use-session-actions/persisted-live-turn.ts
init_reference_kinds();
init_chat_messages();



// app/session/hooks/use-session-actions/live-turn-remainder.ts
init_chat_messages();
function comparable(text) {
  let normalized = "";
  const ends = [];
  for (const match of text.matchAll(/\s+|\S/g)) {
    const value = /^\s/.test(match[0]) ? " " : match[0];
    if (!normalized && value === " ") {
      continue;
    }
    normalized += value;
    ends.push(match.index + match[0].length);
  }
  return { text: normalized.trimEnd(), ends };
}
function textSpans(messages) {
  const spans = [];
  for (const message of messages) {
    let text = "";
    for (const part of message.parts) {
      if (part.type === "text") {
        text += part.text;
      } else if (text) {
        spans.push(text);
        text = "";
      }
    }
    if (text) {
      spans.push(text);
    }
  }
  return { text: spans.filter((text) => text.trim()).join("\n\n") };
}
function hasContent(message) {
  return Boolean(chatMessageText(message).trim() || message.parts.some((part) => part.type !== "text") || message.error);
}
function mergeLiveAssistantRun(projected, cached) {
  const local = cached.filter(hasContent);
  if (!local.length) {
    return projected;
  }
  if (!projected.length) {
    return local;
  }
  const terminal = projected.at(-1);
  if (terminal.error) {
    const replayIndex = local.findIndex((message) => message.id === terminal.id);
    if (replayIndex >= 0 && local.length > 1) {
      return [
        ...local.slice(0, replayIndex),
        ...mergeLiveAssistantRun(projected, [local[replayIndex]]),
        ...local.slice(replayIndex + 1)
      ];
    }
    if (local.some((message) => message.error && message.error !== terminal.error && message.id !== terminal.id)) {
      return [...local, ...projected];
    }
  }
  const live = comparable(textSpans(local).text).text;
  const remoteSpans = textSpans(projected);
  const remote = comparable(remoteSpans.text);
  const settled = (message) => ({
    ...message,
    pending: terminal.pending === true,
    interim: terminal.interim,
    ...terminal.error ? { error: terminal.error, errorSurface: terminal.errorSurface ?? message.errorSurface } : {}
  });
  if (!remote.text || live.startsWith(remote.text)) {
    return local.map((message, index) => index === local.length - 1 ? settled(message) : message);
  }
  if (remote.text.startsWith(live)) {
    let suffix = live ? remoteSpans.text.slice(remote.ends[live.length - 1]) : remoteSpans.text;
    const last = local.at(-1);
    const lastPart = last.parts.at(-1);
    if (lastPart?.type === "text" && /\s$/.test(lastPart.text)) {
      suffix = suffix.trimStart();
    }
    return [
      ...local.slice(0, -1),
      {
        ...settled(last),
        parts: appendAssistantTextPart(last.parts, suffix)
      }
    ];
  }
  return [...local, ...projected];
}

// app/session/hooks/use-session-actions/persisted-live-turn.ts
init_utils2();
var rowId = (row) => row.row_id ?? row.id;
var userText = (text) => textWithoutReferenceLines(text).trim();
var hasTools = (row) => Array.isArray(row.tool_calls) && row.tool_calls.length > 0;
var renderedText = (raw) => {
  const part = assistantTextPart(raw);
  return part.type === "text" ? part.text : "";
};
function candidateTurn(rows, messages, start, corrections) {
  const promptId = rowId(rows[start]);
  const displayStart = messages.findIndex((message) => message.role === "user" && message.rowId === promptId);
  if (promptId === void 0 || displayStart < 0) {
    return null;
  }
  const turnMessages = messages.slice(displayStart + 1);
  const intervals = [[]];
  for (const row of rows.slice(start + 1)) {
    if (row.role === "user") {
      if (userText(String(row.content ?? "")) !== userText(corrections[intervals.length - 1] ?? "")) {
        return null;
      }
      const id = rowId(row);
      if (id === void 0 || !turnMessages.some((message) => message.role === "user" && message.rowId === id)) {
        return null;
      }
      intervals.push([]);
    } else if (row.role === "assistant") {
      if (!hasTools(row) || typeof row.content !== "string" || row.display_kind === "hidden") {
        return null;
      }
      const raw = row.content;
      if (!raw.trim()) {
        continue;
      }
      const id = rowId(row);
      const rendered = renderedText(raw).trim();
      if (id === void 0 || !turnMessages.some(
        (message) => message.parts.some((part) => part.type === "text" && part.sourceRowId === id && part.text.trim() === rendered)
      )) {
        return null;
      }
      intervals.at(-1).push(raw);
    } else if (row.role !== "tool") {
      return null;
    }
  }
  return {
    prompt: messages[displayStart],
    start: displayStart,
    rawIntervals: intervals.map((texts) => texts.join("\n\n")),
    messages: turnMessages
  };
}
function locateTurn(rows, messages, inflight) {
  let candidate = null;
  for (let index = rows.length - 1; index >= 0; index--) {
    const row = rows[index];
    if (row.role === "assistant" && !hasTools(row) && typeof row.content === "string" && row.content.trim()) {
      break;
    }
    if (row.role === "user" && row.display_kind !== "steer" && userText(String(row.content ?? "")) === userText(inflight.user ?? "")) {
      candidate = candidateTurn(rows, messages, index, inflight.corrections ?? []) ?? candidate;
    }
  }
  return candidate;
}
function splitAtUsers(messages) {
  const intervals = [[]];
  const users = [];
  for (const message of messages) {
    if (message.role === "user") {
      users.push(message);
      intervals.push([]);
    } else {
      intervals.at(-1).push(message);
    }
  }
  return { intervals, users };
}
function unrepresentedText(snapshot, stored) {
  const leading = snapshot.length - snapshot.trimStart().length;
  const text = snapshot.slice(leading);
  const prefix = stored.trim();
  if (!prefix) {
    return snapshot;
  }
  if (text.startsWith(prefix)) {
    return text.slice(prefix.length);
  }
  if (prefix.startsWith(text)) {
    return "";
  }
  return snapshot;
}
function snapshotIntervals(inflight) {
  const text = inflight.assistant ?? "";
  const corrections = inflight.corrections ?? [];
  const offsets = inflight.correction_offsets;
  if (!corrections.length) {
    return [text];
  }
  const characters = Array.from(text);
  const usable = offsets?.length === corrections.length && offsets.every(
    (offset, index) => Number.isInteger(offset) && offset >= 0 && offset <= characters.length && (!index || offset >= offsets[index - 1])
  );
  if (!usable) {
    return [text, ...corrections.map(() => "")];
  }
  return [...offsets, characters.length].map(
    (end, index) => characters.slice(index ? offsets[index - 1] : 0, end).join("")
  );
}
function reconcilePersistedLiveTurn(messages, previous, rows, projection) {
  const inflight = projection.inflight;
  if (!inflight?.user) {
    return null;
  }
  const turn = locateTurn(rows, messages, inflight);
  if (!turn) {
    return null;
  }
  let localStart = previous.findIndex((message) => message.role === "user" && message.rowId === turn.prompt.rowId);
  if (localStart < 0) {
    const tools = new Set(
      turn.messages.flatMap(
        (message) => message.parts.flatMap((part) => part.type === "tool-call" ? [part.toolCallId] : [])
      )
    );
    localStart = previous.findLastIndex(
      (message, index) => message.role === "user" && userText(chatMessageText(message)) === userText(chatMessageText(turn.prompt)) && previous.slice(index + 1).some((row) => row.parts.some((part) => part.type === "tool-call" && tools.has(part.toolCallId)))
    );
  }
  const stored = splitAtUsers(turn.messages);
  const cached = splitAtUsers(localStart >= 0 ? previous.slice(localStart + 1) : []);
  const snapshots = snapshotIntervals(inflight);
  const corrections = inflight.corrections ?? [];
  const result = reconcileDurableHistory(
    messages.slice(0, turn.start + 1),
    localStart >= 0 ? previous.slice(0, localStart + 1) : previous
  );
  const turnStart = result.length;
  let pairedLocal = localStart >= 0;
  let unpairedLocal = [];
  for (let index = 0; index < snapshots.length; index++) {
    const durable = stored.intervals[index] ?? [];
    const raw = turn.rawIntervals[index] ?? "";
    const text = unrepresentedText(snapshots[index], raw);
    const final = index === snapshots.length - 1;
    const error = final ? inflight.error?.trim() : void 0;
    const projected = text.trim() || final ? [
      {
        id: final ? `assistant-stream-${projection.session_id}` : `inflight-assistant-segment-${index}-${projection.session_id}`,
        role: "assistant",
        parts: text.trim() ? [assistantTextPart(text)] : [],
        pending: final && Boolean(inflight.streaming),
        ...!final ? { interim: true } : {},
        ...error ? { error, errorSurface: parseErrorSurface2(inflight.error_surface) ?? void 0 } : {}
      }
    ] : [];
    const local = pairedLocal ? withoutCoveredAssistantPrefix(durable, cached.intervals[index] ?? []) : [];
    result.push(...durable, ...mergeLiveAssistantRun(projected, local));
    if (!final) {
      const correction = stored.users[index] ?? {
        id: `user-inflight-correction-${index}-${projection.session_id}`,
        role: "user",
        parts: [textPart(corrections[index])]
      };
      result.push(correction);
      if (pairedLocal && (!cached.users[index] || userText(chatMessageText(cached.users[index])) !== userText(corrections[index]))) {
        unpairedLocal = cached.users.slice(index).flatMap((user, offset) => [user, ...cached.intervals[index + offset + 1]]);
        pairedLocal = false;
      }
    }
  }
  if (pairedLocal) {
    result.push(
      ...cached.users.slice(corrections.length).flatMap((user, index) => [user, ...cached.intervals[corrections.length + index + 1]])
    );
  }
  result.push(...unpairedLocal);
  if (projection.queued?.user) {
    const id = `user-queued-${projection.session_id}`;
    const queuedIndex = result.findIndex(
      (message, index) => index >= turnStart && message.role === "user" && message.id === id
    );
    const parts = [textPart(projection.queued.user)];
    if (queuedIndex >= 0) {
      result[queuedIndex] = { ...result[queuedIndex], parts };
    } else {
      result.push({ id, role: "user", parts });
    }
  }
  return keepWaitingToolCallsRunning(result, previous);
}

// app/session/hooks/use-session-actions/resume-reconcile.ts
init_utils2();
function reconcileAuthoritativeChatMessages(authoritativeMessages, previousMessages, liveProjection, sourceRows) {
  if (liveProjection && sourceRows) {
    const reconciled = reconcilePersistedLiveTurn(authoritativeMessages, previousMessages, sourceRows, liveProjection);
    if (reconciled) {
      return reconciled;
    }
  }
  return reconcileDurableHistory(
    liveProjection ? appendLiveSessionProjection(authoritativeMessages, liveProjection) : authoritativeMessages,
    previousMessages
  );
}
function reconcileAuthoritativeMessages(authoritativeMessages, previousMessages, liveProjection) {
  return reconcileAuthoritativeChatMessages(
    toChatMessages(authoritativeMessages),
    previousMessages,
    liveProjection,
    authoritativeMessages
  );
}

// lib/inflight-turn-journal.ts
init_chat_messages();
init_spoken_reply();


var LEGACY_STORAGE_KEY = "hermes.desktop.inflightTurnJournal.v1";
var STORAGE_PREFIX = "hermes.desktop.inflightTurnJournal.v2:";
var LEGACY_MIGRATION_KEY = "hermes.desktop.inflightTurnJournal.v2.migrated";
var DISCARDED_SNAPSHOT_RAW = "0";
var STORE_VERSION = 1;
var MAX_SESSION_STORE_CHARS = 4 * 1024 * 1024;
var MAX_AGE_MS = 7 * 24 * 60 * 60 * 1e3;
var MAX_ENTRY_CHARS = 160 * 1024;
var MAX_ENTRIES = Math.min(24, Math.floor(MAX_SESSION_STORE_CHARS / MAX_ENTRY_CHARS));
var MAX_LEGACY_STORE_CHARS = 2 * 1024 * 1024;
var MAX_SESSION_KEY_CHARS = 512;
var MAX_JOURNALED_MESSAGES = 24;
var MAX_TEXT_PART_CHARS = 64 * 1024;
var MAX_METADATA_CHARS = 2 * 1024;
var MAX_USER_ATTACHMENT_REFS = 256;
var MAX_USER_ATTACHMENT_REF_CHARS = 64 * 1024;
var PERSIST_THROTTLE_MS = 400;
var sessionStoreSwept = false;
function ownerPendingTurns(pendingSubmissions) {
  if (!Array.isArray(pendingSubmissions)) {
    return void 0;
  }
  const ids = (field) => new Set(pendingSubmissions.flatMap((raw) => typeof raw?.[field] === "string" ? [raw[field]] : []));
  const running = pendingSubmissions.find((raw) => raw?.status === "started" && raw?.steering !== true);
  return {
    admissionIds: ids("admission_id"),
    submissionIds: ids("input_id"),
    runningAdmissionId: typeof running?.admission_id === "string" ? running.admission_id : null,
    runningSubmissionId: typeof running?.input_id === "string" ? running.input_id : null,
    listed: pendingSubmissions.length > 0
  };
}
function runningAdmission(pendingSubmissions) {
  const row = Array.isArray(pendingSubmissions) ? pendingSubmissions.find((raw) => raw?.status === "started" && raw?.steering !== true) : void 0;
  return typeof row?.admission_id === "string" ? row.admission_id : null;
}
var SUBMITTED_PROMPT_ID = /^user-([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})$/i;
function ownerFinishedJournaledTurn(snapshot, owner) {
  if (typeof snapshot.admissionId === "string") {
    return !owner.admissionIds.has(snapshot.admissionId);
  }
  const submissions = snapshot.messages.flatMap(
    (message) => message.role === "user" ? SUBMITTED_PROMPT_ID.exec(message.id)?.slice(1, 2) ?? [] : []
  );
  return submissions.length > 0 ? !submissions.some((id) => owner.submissionIds.has(id)) : !owner.listed;
}
function snapshotMatchesRunningTurn(snapshot, owner) {
  if (!owner) {
    return false;
  }
  if (typeof snapshot.admissionId === "string") {
    return owner.runningAdmissionId !== void 0 ? owner.runningAdmissionId === snapshot.admissionId : owner.admissionIds.has(snapshot.admissionId);
  }
  const submissions = snapshot.messages.flatMap(
    (message) => message.role === "user" ? SUBMITTED_PROMPT_ID.exec(message.id)?.slice(1, 2) ?? [] : []
  );
  if (submissions.length === 0) {
    return false;
  }
  return owner.runningSubmissionId !== void 0 ? Boolean(owner.runningSubmissionId && submissions.includes(owner.runningSubmissionId)) : submissions.some((id) => owner.submissionIds.has(id));
}
function storage() {
  try {
    return storagePort;
  } catch {
    return null;
  }
}
function sessionStorageKey(storedSessionId) {
  try {
    const encoded = encodeURIComponent(storedSessionId);
    return encoded.length > 0 && encoded.length <= MAX_SESSION_KEY_CHARS ? `${STORAGE_PREFIX}${encoded}` : null;
  } catch {
    return null;
  }
}
function readRaw(store, key) {
  try {
    return store.getItem(key);
  } catch {
    return null;
  }
}
function removeRaw(store, key) {
  try {
    store.removeItem(key);
  } catch {
  }
}
function writeRaw(store, key, value) {
  try {
    store.setItem(key, value);
    return true;
  } catch {
    return false;
  }
}
function isOptionalFiniteNumber(value) {
  return value === void 0 || typeof value === "number" && Number.isFinite(value);
}
function isValidSnapshotPart(part) {
  if (!part || typeof part !== "object") {
    return false;
  }
  const candidate = part;
  if (typeof candidate.type !== "string" || !isOptionalFiniteNumber(candidate.sourceRowId) || !isOptionalFiniteNumber(candidate.timestamp) || !isOptionalFiniteNumber(candidate.completedAt)) {
    return false;
  }
  if (candidate.type === "text" || candidate.type === "reasoning") {
    return typeof candidate.text === "string" && (candidate.parentId === void 0 || typeof candidate.parentId === "string");
  }
  if (candidate.type === "tool-call") {
    return typeof candidate.toolName === "string" && (candidate.toolCallId === void 0 || typeof candidate.toolCallId === "string") && (candidate.isError === void 0 || typeof candidate.isError === "boolean");
  }
  return true;
}
function isSnapshot(value) {
  if (!value || typeof value !== "object") {
    return false;
  }
  const snapshot = value;
  return Array.isArray(snapshot.messages) && snapshot.messages.every(
    (message) => Boolean(message) && typeof message === "object" && typeof message.id === "string" && ["assistant", "system", "tool", "user"].includes(message.role) && Array.isArray(message.parts) && message.parts.every(isValidSnapshotPart) && isOptionalFiniteNumber(message.timestamp) && (message.pending === void 0 || typeof message.pending === "boolean") && (message.error === void 0 || typeof message.error === "string") && (message.branchGroupId === void 0 || typeof message.branchGroupId === "string") && (message.hidden === void 0 || typeof message.hidden === "boolean") && (message.interim === void 0 || typeof message.interim === "boolean") && (message.recovered === void 0 || typeof message.recovered === "boolean") && (message.durableComplete === void 0 || typeof message.durableComplete === "boolean") && (message.attachmentRefs === void 0 || Array.isArray(message.attachmentRefs) && message.attachmentRefs.every((ref) => typeof ref === "string")) && isOptionalFiniteNumber(message.rowId)
  ) && (snapshot.streamId === null || typeof snapshot.streamId === "string") && (snapshot.turnStartedAt === null || typeof snapshot.turnStartedAt === "number") && typeof snapshot.updatedAt === "number" && Number.isFinite(snapshot.updatedAt);
}
function parseSnapshot(raw) {
  if (raw.length > MAX_ENTRY_CHARS) {
    return null;
  }
  try {
    const parsed = JSON.parse(raw);
    return isSnapshot(parsed) ? parsed : null;
  } catch {
    return null;
  }
}
function serializeSnapshot(snapshot) {
  let messages = snapshot.messages;
  while (messages.length > 0) {
    try {
      const raw = JSON.stringify({ ...snapshot, messages });
      if (raw.length <= MAX_ENTRY_CHARS) {
        return raw;
      }
    } catch {
      return null;
    }
    if (messages.length <= 2) {
      return null;
    }
    messages = [messages[0], ...messages.slice(2)];
  }
  return null;
}
function sweepSessionStore(store, reserveSlot = false) {
  if (sessionStoreSwept) {
    return;
  }
  sessionStoreSwept = true;
  try {
    const sessionKeys = [];
    for (let index = 0; index < store.length; index += 1) {
      const key = store.key(index);
      if (key?.startsWith(STORAGE_PREFIX)) {
        sessionKeys.push(key);
      }
    }
    const liveEntries = [];
    const migrated = readRaw(store, LEGACY_MIGRATION_KEY) !== null;
    for (const key of sessionKeys) {
      const raw = readRaw(store, key);
      if (raw === DISCARDED_SNAPSHOT_RAW) {
        if (migrated) {
          removeRaw(store, key);
        }
        continue;
      }
      const snapshot = raw ? parseSnapshot(raw) : null;
      if (!snapshot || isExpired(snapshot)) {
        removeRaw(store, key);
        continue;
      }
      liveEntries.push({ key, snapshot });
    }
    liveEntries.sort((left, right) => right.snapshot.updatedAt - left.snapshot.updatedAt).slice(reserveSlot ? MAX_ENTRIES - 1 : MAX_ENTRIES).forEach((entry) => removeRaw(store, entry.key));
  } catch {
  }
}
function boundedString(value, maxChars) {
  return value.length <= maxChars ? value : value.slice(0, maxChars);
}
function boundedPart(part) {
  const timestamp = "timestamp" in part && typeof part.timestamp === "number" && Number.isFinite(part.timestamp) ? { timestamp: part.timestamp } : {};
  if (part.type === "text") {
    return {
      type: "text",
      text: boundedString(textFromUnknown(part.text), MAX_TEXT_PART_CHARS),
      ...timestamp,
      ...part.sourceRowId === void 0 ? {} : { sourceRowId: part.sourceRowId },
      ...part.parentId === void 0 ? {} : { parentId: boundedString(part.parentId, MAX_METADATA_CHARS) }
    };
  }
  if (part.type === "reasoning") {
    return {
      type: "reasoning",
      text: boundedString(textFromUnknown(part.text), MAX_TEXT_PART_CHARS),
      ...timestamp,
      ...part.parentId === void 0 ? {} : { parentId: boundedString(part.parentId, MAX_METADATA_CHARS) }
    };
  }
  if (part.type === "tool-call") {
    const completedAt = typeof part.completedAt === "number" && Number.isFinite(part.completedAt) ? { completedAt: part.completedAt } : {};
    return {
      type: "tool-call",
      toolName: boundedString(part.toolName, MAX_METADATA_CHARS),
      args: {},
      ...timestamp,
      ...completedAt,
      ...part.toolCallId === void 0 ? {} : { toolCallId: boundedString(part.toolCallId, MAX_METADATA_CHARS) },
      ...part.result === void 0 ? {} : { result: {} },
      ...part.isError === void 0 ? {} : { isError: part.isError }
    };
  }
  return null;
}
var unusableJoinText = (part) => (part.type === "text" || part.type === "reasoning") && (typeof part.text !== "string" || part.text.length > MAX_TEXT_PART_CHARS);
function boundedMessages(messages) {
  const bounded = messages.length <= MAX_JOURNALED_MESSAGES ? messages : [messages[0], ...messages.slice(-(MAX_JOURNALED_MESSAGES - 1))];
  if (bounded.some((message) => {
    if (message.role !== "user") {
      return false;
    }
    if (message.parts.some(unusableJoinText)) {
      return true;
    }
    const refs = message.attachmentRefs;
    if (!refs) {
      return false;
    }
    if (refs.length > MAX_USER_ATTACHMENT_REFS) {
      return true;
    }
    let chars = 0;
    for (const ref of refs) {
      chars += ref.length;
      if (chars > MAX_USER_ATTACHMENT_REF_CHARS) {
        return true;
      }
    }
    return false;
  })) {
    return null;
  }
  return bounded.map((message) => ({
    id: boundedString(message.id, MAX_METADATA_CHARS),
    role: message.role,
    parts: message.parts.map(boundedPart).filter((part) => part !== null),
    ...message.timestamp === void 0 ? {} : { timestamp: message.timestamp },
    ...message.pending === void 0 ? {} : { pending: message.pending },
    ...message.error === void 0 ? {} : { error: boundedString(message.error, MAX_METADATA_CHARS) },
    ...message.branchGroupId === void 0 ? {} : { branchGroupId: boundedString(message.branchGroupId, MAX_METADATA_CHARS) },
    ...message.hidden === void 0 ? {} : { hidden: message.hidden },
    ...message.interim === void 0 ? {} : { interim: message.interim },
    ...message.recovered === void 0 ? {} : { recovered: message.recovered },
    ...message.durableComplete === void 0 ? {} : { durableComplete: message.durableComplete },
    ...message.attachmentRefs === void 0 ? {} : {
      attachmentRefs: message.role === "user" ? [...message.attachmentRefs] : message.attachmentRefs.slice(0, MAX_USER_ATTACHMENT_REFS).map((ref) => boundedString(ref, MAX_METADATA_CHARS))
    },
    ...message.rowId === void 0 ? {} : { rowId: message.rowId }
  }));
}
function migrateLegacyStore(store) {
  if (readRaw(store, LEGACY_MIGRATION_KEY) !== null) {
    return;
  }
  const raw = readRaw(store, LEGACY_STORAGE_KEY);
  if (raw === null) {
    return;
  }
  if (!writeRaw(store, LEGACY_MIGRATION_KEY, "1")) {
    return;
  }
  removeRaw(store, LEGACY_STORAGE_KEY);
  if (!raw) {
    return;
  }
  if (raw.length > MAX_LEGACY_STORE_CHARS) {
    return;
  }
  try {
    const parsed = JSON.parse(raw);
    if (parsed.version !== STORE_VERSION || !parsed.entries || typeof parsed.entries !== "object" || Array.isArray(parsed.entries)) {
      return;
    }
    const existingV2Keys = /* @__PURE__ */ new Set();
    for (let index = 0; index < store.length; index += 1) {
      const key = store.key(index);
      if (key?.startsWith(STORAGE_PREFIX)) {
        existingV2Keys.add(key);
      }
    }
    const entries = Object.entries(parsed.entries).filter((entry) => isSnapshot(entry[1]) && !isExpired(entry[1])).sort((a, b) => b[1].updatedAt - a[1].updatedAt).slice(0, Math.max(0, MAX_ENTRIES - existingV2Keys.size));
    for (const [storedSessionId, snapshot] of entries) {
      const key = sessionStorageKey(storedSessionId);
      const messages = boundedMessages(snapshot.messages);
      const value = messages ? serializeSnapshot({ ...snapshot, messages }) : null;
      if (key && value && readRaw(store, key) === null) {
        if (writeRaw(store, key, value)) {
          existingV2Keys.add(key);
        }
      }
    }
  } catch {
  }
}
function discardSnapshot(store, key) {
  migrateLegacyStore(store);
  removeRaw(store, key);
}
function readSnapshot(storedSessionId) {
  const store = storage();
  const key = sessionStorageKey(storedSessionId);
  if (!store || !key) {
    return null;
  }
  sweepSessionStore(store);
  let raw = readRaw(store, key);
  if (!raw) {
    migrateLegacyStore(store);
    raw = readRaw(store, key);
  }
  if (!raw) {
    return null;
  }
  const snapshot = parseSnapshot(raw);
  if (!snapshot || isExpired(snapshot)) {
    discardSnapshot(store, key);
    return null;
  }
  return snapshot;
}
function removeSnapshot(storedSessionId) {
  const store = storage();
  const key = sessionStorageKey(storedSessionId);
  if (store && key) {
    sweepSessionStore(store);
    discardSnapshot(store, key);
  }
}
function isExpired(entry, now = Date.now()) {
  return now - entry.updatedAt > MAX_AGE_MS;
}
function cloneMessages(messages) {
  try {
    return JSON.parse(JSON.stringify(messages));
  } catch {
    return [];
  }
}
function attachmentSignature(message) {
  return (message.attachmentRefs ?? []).join("\n");
}
function userMessagesMatch(left, right) {
  return left.role === "user" && right.role === "user" && (left.rowId === void 0 || right.rowId === void 0 || left.rowId === right.rowId) && normalizeWs(chatMessageText(left)) === normalizeWs(chatMessageText(right)) && attachmentSignature(left) === attachmentSignature(right);
}
function partHasRecoverableContent(part) {
  if (part.type === "text" || part.type === "reasoning") {
    return typeof part.text === "string" && part.text.trim().length > 0;
  }
  return part.type === "tool-call";
}
function assistantHasRecoverableContent(message) {
  return message.role === "assistant" && (Boolean(message.error) || message.parts.some(partHasRecoverableContent));
}
function isLiveProjectionRow(message) {
  return Boolean(message.pending) || isLiveTailReplyId(message.id);
}
function isCommittedRow(message) {
  return !isLiveProjectionRow(message) && !message.recovered;
}
function recoverableTail(messages, streamId) {
  const visible = messages.filter((message) => !message.hidden);
  let assistantIndex = -1;
  if (streamId) {
    assistantIndex = visible.findIndex((message) => message.id === streamId && assistantHasRecoverableContent(message));
  }
  if (assistantIndex < 0) {
    for (let index = visible.length - 1; index >= 0; index -= 1) {
      const message = visible[index];
      if (message.role === "user") {
        break;
      }
      if (assistantHasRecoverableContent(message)) {
        assistantIndex = index;
        break;
      }
    }
  }
  if (assistantIndex < 0) {
    return [];
  }
  let start = assistantIndex;
  for (let index = assistantIndex - 1; index >= 0; index -= 1) {
    if (visible[index].role === "user") {
      start = index;
      while (start > 0 && visible[start - 1].role === "user") {
        start -= 1;
      }
      break;
    }
  }
  return visible.slice(start);
}
function normalizeRecoveredTail(tail, keepPending) {
  return cloneMessages(tail).map(
    (message) => message.role === "assistant" ? {
      ...message,
      pending: keepPending ? message.pending ?? true : false,
      ...keepPending ? {} : { recovered: true }
    } : { ...message, pending: false }
  );
}
function assistantTextLength(message) {
  return chatMessageText(message).length;
}
function hasStructuralParts2(message) {
  return message.parts.some((part) => part.type === "reasoning" || part.type === "tool-call");
}
function overlayProjectionRow(projection, journalRow) {
  const error = journalRow.error ?? projection.error;
  const merged = {
    ...journalRow,
    id: projection.id,
    pending: projection.pending,
    ...error ? { error } : {}
  };
  if (assistantTextLength(projection) <= assistantTextLength(journalRow)) {
    return merged;
  }
  const projectionText = chatMessageText(projection);
  const journalText = chatMessageText(journalRow).trim();
  if (hasStructuralParts2(journalRow)) {
    const next = projectionText.trim();
    if (!journalText || !next.startsWith(journalText)) {
      return merged;
    }
  }
  const parts = [];
  let textReplaced = false;
  for (const part of journalRow.parts) {
    if (part.type !== "text") {
      parts.push(part);
    } else if (!textReplaced) {
      parts.push({ ...part, text: projectionText });
      textReplaced = true;
    }
  }
  if (!textReplaced) {
    parts.push({ type: "text", text: projectionText });
  }
  return { ...merged, parts };
}
function withoutBaseIds(rows, baseMessages) {
  const baseIds = new Set(baseMessages.map((message) => message.id));
  return rows.filter((row) => !baseIds.has(row.id));
}
function journalTailAlreadyCommitted(tailAssistants, baseMessages) {
  const recoverable = tailAssistants.filter(assistantHasRecoverableContent);
  if (recoverable.length === 0) {
    return false;
  }
  const lastTurnStart = baseMessages.findLastIndex((message) => message.role === "user");
  const identityCovers = (base, index, journaled) => base.id === journaled.id || (journaled.rowId === void 0 ? index > lastTurnStart : base.rowId === journaled.rowId);
  return recoverable.every(
    (message) => baseMessages.some(
      (base, index) => base.role === "assistant" && !base.hidden && isCommittedRow(base) && identityCovers(base, index, message) && base.error === message.error && normalizeWs(chatMessageText(base)) === normalizeWs(chatMessageText(message)) && message.parts.every((part) => {
        if (part.type === "tool-call") {
          return base.parts.some(
            (candidate) => candidate.type === "tool-call" && Boolean(part.toolCallId) && candidate.toolCallId === part.toolCallId
          );
        }
        return part.type !== "reasoning" || base.parts.some(
          (candidate) => candidate.type === "reasoning" && normalizeWs(candidate.text) === normalizeWs(part.text)
        );
      })
    )
  );
}
function isCommittedPromptRow(message) {
  return message.role === "user" && !message.recovered && !message.id.startsWith("user-inflight-") && !message.id.startsWith("user-queued-") && !chatMessageText(message).trimStart().startsWith("[System:");
}
function hasCommittedPromptRow(messages) {
  return messages.some(isCommittedPromptRow);
}
function hasCompletedCommittedReply(messages) {
  return messages.some(
    (message) => assistantHasRecoverableContent(message) && isCommittedRow(message) && (message.durableComplete === true || message.durableComplete === void 0 && !message.interim && !message.parts.some((part) => part.type === "tool-call"))
  );
}
function mergeTailIntoSlice(input) {
  const { baseMessages, remainder, start, end, keepPending, emptyResult } = input;
  const lastJournalRow = remainder.findLast(assistantHasRecoverableContent) ?? null;
  const projectionIndex = baseMessages.findLastIndex(
    (message, index) => index >= start && index < end && message.role === "assistant" && !message.interim && isLiveProjectionRow(message)
  );
  if (projectionIndex < 0) {
    if (remainder.length === 0) {
      return emptyResult;
    }
    return {
      applied: true,
      caughtUp: false,
      messages: [
        ...baseMessages.slice(0, end),
        ...withoutBaseIds(remainder, baseMessages),
        ...baseMessages.slice(end)
      ],
      // Only a running turn keeps a stream target; recovered metadata retains
      // the journal independently until durable completion is observed.
      streamId: keepPending ? lastJournalRow?.id ?? null : null,
      turnStartedAt: null
    };
  }
  const projection = baseMessages[projectionIndex];
  const merged = lastJournalRow ? overlayProjectionRow(projection, lastJournalRow) : projection;
  const sealedRows = remainder.filter((message) => message !== lastJournalRow && assistantHasRecoverableContent(message));
  return {
    applied: true,
    caughtUp: false,
    messages: [
      ...baseMessages.slice(0, projectionIndex),
      ...withoutBaseIds(sealedRows, baseMessages),
      merged,
      ...baseMessages.slice(projectionIndex + 1)
    ],
    // Idle recovered output must not reopen a streaming bubble.
    streamId: keepPending ? merged.id : null,
    turnStartedAt: null
  };
}
function isStalePageTruncatedPrefix(baseMessages, tail, options) {
  const committed = baseMessages.filter(isCommittedRow);
  if (committed.length === 0) {
    return false;
  }
  if (options.promptPredatesPage) {
    return true;
  }
  const tailUser = tail.findLast((message) => message.role === "user");
  const storedRowIds = committed.flatMap((message) => message.rowId !== void 0 ? [message.rowId] : []);
  if (tailUser?.rowId !== void 0 && storedRowIds.length > 0 && tailUser.rowId < Math.min(...storedRowIds)) {
    return true;
  }
  if (options.sameActiveTurn && typeof options.turnStartedAt === "number") {
    const turnStartedAt = options.turnStartedAt;
    return committed.some((message) => typeof message.timestamp === "number" && message.timestamp >= turnStartedAt);
  }
  return false;
}
function maxCommittedTimestamp(baseMessages) {
  let newest;
  for (const message of baseMessages) {
    if (!isCommittedRow(message)) {
      continue;
    }
    const candidates = [
      message.timestamp,
      message.completedAt,
      ...message.parts.flatMap((part) => [part.timestamp, part.completedAt])
    ];
    for (const value of candidates) {
      if (typeof value === "number" && Number.isFinite(value) && (newest === void 0 || value > newest)) {
        newest = value;
      }
    }
  }
  return newest;
}
function partOwnTimestamp(part) {
  const partTimes = [];
  if ("timestamp" in part && typeof part.timestamp === "number" && Number.isFinite(part.timestamp)) {
    partTimes.push(part.timestamp);
  }
  if ("completedAt" in part && typeof part.completedAt === "number" && Number.isFinite(part.completedAt)) {
    partTimes.push(part.completedAt);
  }
  return partTimes.length > 0 ? Math.max(...partTimes) : void 0;
}
function earliestPartTimestamp(parts, fallback) {
  const partTimes = parts.flatMap((part) => {
    const value = "timestamp" in part && typeof part.timestamp === "number" && Number.isFinite(part.timestamp) ? part.timestamp : "completedAt" in part && typeof part.completedAt === "number" && Number.isFinite(part.completedAt) ? part.completedAt : void 0;
    return value === void 0 ? [] : [value];
  });
  return partTimes.length > 0 ? Math.min(...partTimes) : fallback;
}
function isNewerUncoveredTool(part, newestCommittedTimestamp, committedToolCallIds, messageTime) {
  const ownTime = partOwnTimestamp(part) ?? messageTime;
  const alreadyCommitted = Boolean(part.toolCallId && committedToolCallIds.has(part.toolCallId));
  return !alreadyCommitted && newestCommittedTimestamp !== void 0 && ownTime !== void 0 && ownTime >= newestCommittedTimestamp;
}
function isPartStale(part, newestCommittedTimestamp, committedToolCallIds, messageTime) {
  if (part.type === "tool-call") {
    return !isNewerUncoveredTool(part, newestCommittedTimestamp, committedToolCallIds, messageTime);
  }
  const ownTime = partOwnTimestamp(part);
  return newestCommittedTimestamp !== void 0 && ownTime !== void 0 && ownTime < newestCommittedTimestamp;
}
function uncoveredPartsOnStalePrompt(message, newestCommittedTimestamp, committedToolCallIds, allowUntimedContent) {
  const messageTime = typeof message.timestamp === "number" && Number.isFinite(message.timestamp) ? message.timestamp : void 0;
  const firstToolIndex = message.parts.findIndex((part) => part.type === "tool-call");
  const lastStalePartIndex = message.parts.findLastIndex(
    (part) => isPartStale(part, newestCommittedTimestamp, committedToolCallIds, messageTime)
  );
  return message.parts.filter((part, index) => {
    if (part.type === "tool-call") {
      return isNewerUncoveredTool(part, newestCommittedTimestamp, committedToolCallIds, messageTime);
    }
    const ownTime = partOwnTimestamp(part);
    if (ownTime !== void 0) {
      return newestCommittedTimestamp === void 0 || ownTime >= newestCommittedTimestamp;
    }
    if (index <= lastStalePartIndex) {
      return false;
    }
    if (firstToolIndex >= 0 && index > firstToolIndex) {
      return allowUntimedContent;
    }
    return newestCommittedTimestamp === void 0 || (messageTime !== void 0 ? messageTime >= newestCommittedTimestamp : allowUntimedContent);
  });
}
function messageMarksStaleBoundary(message, newestCommittedTimestamp, committedToolCallIds) {
  if (newestCommittedTimestamp === void 0) {
    return false;
  }
  const messageTime = typeof message.timestamp === "number" && Number.isFinite(message.timestamp) ? message.timestamp : void 0;
  if (messageTime !== void 0 && messageTime < newestCommittedTimestamp) {
    return true;
  }
  return message.parts.some((part) => isPartStale(part, newestCommittedTimestamp, committedToolCallIds, messageTime));
}
function uncoveredSuffixOnStalePrompt(baseMessages, tailAssistants) {
  const newestCommittedTimestamp = maxCommittedTimestamp(baseMessages);
  const committedToolCallIds = new Set(
    baseMessages.flatMap(
      (message) => message.role === "assistant" && isCommittedRow(message) ? message.parts.flatMap((part) => part.type === "tool-call" && part.toolCallId ? [part.toolCallId] : []) : []
    )
  );
  const trailing = [];
  let seenStaleBoundary = false;
  for (let index = tailAssistants.length - 1; index >= 0; index -= 1) {
    const message = tailAssistants[index];
    if (!assistantHasRecoverableContent(message)) {
      continue;
    }
    const allowUntimedContent = !seenStaleBoundary;
    const messageTime = typeof message.timestamp === "number" && Number.isFinite(message.timestamp) ? message.timestamp : void 0;
    const errorPassesAge = newestCommittedTimestamp === void 0 || (messageTime !== void 0 ? messageTime >= newestCommittedTimestamp : allowUntimedContent);
    if (message.parts.length === 0) {
      if (errorPassesAge && !journalTailAlreadyCommitted([message], baseMessages)) {
        trailing.unshift(message);
      }
    } else {
      const keptParts = uncoveredPartsOnStalePrompt(
        message,
        newestCommittedTimestamp,
        committedToolCallIds,
        allowUntimedContent
      );
      if (keptParts.length > 0) {
        const candidate = keptParts.length === message.parts.length ? message : { ...message, parts: keptParts, timestamp: earliestPartTimestamp(keptParts) };
        if (assistantHasRecoverableContent(candidate) && !journalTailAlreadyCommitted([candidate], baseMessages)) {
          trailing.unshift(candidate);
        }
      } else if (Boolean(message.error?.trim()) && errorPassesAge) {
        const candidate = { ...message, parts: [] };
        if (!journalTailAlreadyCommitted([candidate], baseMessages)) {
          trailing.unshift(candidate);
        }
      }
    }
    if (messageMarksStaleBoundary(message, newestCommittedTimestamp, committedToolCallIds)) {
      seenStaleBoundary = true;
    }
  }
  return trailing;
}
function mergePageTruncatedTurn(baseMessages, tail, tailAssistants, options, noop) {
  const committedAssistants = baseMessages.filter((message) => message.role === "assistant" && isCommittedRow(message));
  if (!hasCommittedPromptRow(baseMessages)) {
    const remainder = withoutPageTruncatedCoveredPrefix2(committedAssistants, tailAssistants);
    if (remainder !== null) {
      if (hasCompletedCommittedReply(committedAssistants)) {
        return { ...noop, caughtUp: true };
      }
      return mergeTailIntoSlice({
        baseMessages,
        remainder,
        start: 0,
        end: baseMessages.length,
        keepPending: options.keepPending,
        emptyResult: options.keepPending ? noop : { ...noop, caughtUp: true }
      });
    }
  }
  if (!isStalePageTruncatedPrefix(baseMessages, tail, options)) {
    return null;
  }
  const lastPromptIndex = baseMessages.findLastIndex(isCommittedPromptRow);
  const turnAssistants = lastPromptIndex < 0 ? committedAssistants : baseMessages.slice(lastPromptIndex + 1).filter((message) => message.role === "assistant" && isCommittedRow(message));
  if (hasCompletedCommittedReply(turnAssistants)) {
    return { ...noop, caughtUp: true };
  }
  const uncoveredSuffix = uncoveredSuffixOnStalePrompt(baseMessages, tailAssistants);
  if (uncoveredSuffix.length === 0) {
    return options.keepPending ? noop : { ...noop, caughtUp: true };
  }
  return mergeTailIntoSlice({
    baseMessages,
    remainder: uncoveredSuffix,
    start: lastPromptIndex + 1,
    end: baseMessages.length,
    keepPending: options.keepPending,
    emptyResult: options.keepPending ? noop : { ...noop, caughtUp: true }
  });
}
function mergeUnmatchedTail(baseMessages, tail, tailAssistants, lastJournalRow, options, noop) {
  const truncated = mergePageTruncatedTurn(baseMessages, tail, tailAssistants, options, noop);
  if (truncated) {
    return truncated;
  }
  if (journalTailAlreadyCommitted(tailAssistants, baseMessages)) {
    return { ...noop, caughtUp: true };
  }
  const streamId = lastJournalRow?.id ?? null;
  return {
    applied: true,
    caughtUp: false,
    messages: [...baseMessages, ...withoutBaseIds(tail, baseMessages)],
    // Recovered output stays journaled without pretending the backend is busy.
    streamId: options.keepPending ? streamId : null,
    turnStartedAt: null
  };
}
function mergeInFlightMessages(baseMessages, tailMessages, options = {}) {
  const noop = {
    applied: false,
    caughtUp: false,
    messages: baseMessages,
    streamId: null,
    turnStartedAt: null
  };
  const tail = normalizeRecoveredTail(tailMessages, Boolean(options.keepPending));
  if (!tail.some(assistantHasRecoverableContent)) {
    return noop;
  }
  let tailUserIndex = tail.findLastIndex((message) => message.role === "user");
  let matchingUserIndex = -1;
  for (let index = tailUserIndex; index >= 0; index -= 1) {
    const tailUser = tail[index];
    if (tailUser.role !== "user") {
      continue;
    }
    matchingUserIndex = baseMessages.findLastIndex((message) => userMessagesMatch(message, tailUser));
    if (matchingUserIndex >= 0) {
      tailUserIndex = index;
      break;
    }
  }
  const tailAssistants = tail.slice(tailUserIndex + 1);
  const lastJournalRow = tailAssistants.findLast(assistantHasRecoverableContent) ?? null;
  if (matchingUserIndex < 0) {
    return mergeUnmatchedTail(
      baseMessages,
      tail,
      tailAssistants,
      lastJournalRow,
      {
        keepPending: Boolean(options.keepPending),
        promptPredatesPage: options.promptPredatesPage,
        sameActiveTurn: options.sameActiveTurn,
        turnStartedAt: options.turnStartedAt
      },
      noop
    );
  }
  const nextUserIndex = baseMessages.findIndex((message, index) => index > matchingUserIndex && message.role === "user");
  const end = nextUserIndex < 0 ? baseMessages.length : nextUserIndex;
  const afterUser = baseMessages.slice(matchingUserIndex + 1, end);
  if (hasCompletedCommittedReply(afterUser)) {
    return { ...noop, caughtUp: true };
  }
  const remainder = withoutCoveredAssistantPrefix2(afterUser.filter(isCommittedRow), tailAssistants);
  return mergeTailIntoSlice({
    baseMessages,
    remainder,
    start: matchingUserIndex + 1,
    end,
    keepPending: Boolean(options.keepPending),
    emptyResult: noop
  });
}
var persistTimers = /* @__PURE__ */ new Map();
var persistLatest = /* @__PURE__ */ new Map();
function writeSnapshot(storedSessionId, state) {
  const store = storage();
  const key = sessionStorageKey(storedSessionId);
  if (!store || !key) {
    return;
  }
  try {
    journalTail(store, key, state);
  } catch {
    tombstoneUnlessRecoverable(store, key);
  }
}
function journalTail(store, key, state) {
  const tail = recoverableTail(state.messages, state.streamId);
  if (tail.length === 0) {
    return;
  }
  sweepSessionStore(store, true);
  const messages = boundedMessages(tail);
  if (!messages) {
    tombstoneUnlessRecoverable(store, key);
    return;
  }
  const raw = serializeSnapshot({
    ...state.turnAdmissionId ? { admissionId: state.turnAdmissionId } : {},
    messages,
    streamId: state.streamId,
    turnStartedAt: state.turnStartedAt,
    updatedAt: Date.now()
  });
  if (!raw) {
    tombstoneUnlessRecoverable(store, key);
    return;
  }
  if (!writeRaw(store, key, raw)) {
    tombstoneUnlessRecoverable(store, key);
  }
}
function tombstoneUnlessRecoverable(store, key) {
  const previous = readRaw(store, key);
  if (previous) {
    const snapshot = parseSnapshot(previous);
    if (snapshot && !isExpired(snapshot)) {
      return;
    }
  }
  if (!writeRaw(store, key, DISCARDED_SNAPSHOT_RAW)) {
    removeRaw(store, key);
  }
}
function persistInFlightTurnState(state) {
  const storedSessionId = state.storedSessionId;
  if (!storedSessionId) {
    return;
  }
  if (!state.busy && !state.awaitingResponse && !state.streamId && !(state.messages.some((message) => message.recovered) && recoverableTail(state.messages, null).some((message) => message.recovered))) {
    clearInFlightTurnJournal(storedSessionId);
    return;
  }
  persistLatest.set(storedSessionId, state);
  const pending = persistTimers.get(storedSessionId);
  if (pending) {
    if (performance.now() >= pending.dueAt) {
      pending.cancel();
      persistTimers.delete(storedSessionId);
      persistLatest.delete(storedSessionId);
      writeSnapshot(storedSessionId, state);
    }
    return;
  }
  persistTimers.set(storedSessionId, {
    dueAt: performance.now() + PERSIST_THROTTLE_MS,
    cancel: scheduleStreamWork(() => {
      persistTimers.delete(storedSessionId);
      const latest = persistLatest.get(storedSessionId);
      persistLatest.delete(storedSessionId);
      if (latest) {
        writeSnapshot(storedSessionId, latest);
      }
    }, PERSIST_THROTTLE_MS)
  });
}
function readInFlightTurnJournal(storedSessionId) {
  if (!storedSessionId) {
    return null;
  }
  return readSnapshot(storedSessionId);
}
function recoverInFlightTurnJournal(storedSessionId, baseMessages, options = {}) {
  const snapshot = readInFlightTurnJournal(storedSessionId);
  if (!snapshot) {
    return {
      applied: false,
      caughtUp: false,
      messages: baseMessages,
      streamId: null,
      turnStartedAt: null,
      admissionId: null
    };
  }
  const finished = Boolean(options.owner && ownerFinishedJournaledTurn(snapshot, options.owner));
  if (finished && !options.owner?.replyUnread) {
    clearInFlightTurnJournal(storedSessionId);
    return {
      applied: false,
      caughtUp: true,
      messages: baseMessages,
      streamId: null,
      turnStartedAt: null,
      admissionId: null
    };
  }
  const keepPending = Boolean(options.keepPending) && !finished;
  const sameActiveTurn = keepPending && snapshotMatchesRunningTurn(snapshot, options.owner);
  const recovered = mergeInFlightMessages(baseMessages, snapshot.messages, {
    keepPending,
    promptPredatesPage: options.promptPredatesPage,
    sameActiveTurn,
    turnStartedAt: options.turnStartedAt
  });
  if (recovered.caughtUp) {
    clearInFlightTurnJournal(storedSessionId);
  }
  return {
    ...recovered,
    // Never resurrect a stale stream target on an idle resume: with
    // keepPending=false the session is not running, so the recovered rows are
    // settled history and the journal must clear on the next state update —
    // otherwise the same stale tail is folded again on every open.
    streamId: recovered.applied ? recovered.streamId ?? (keepPending ? snapshot.streamId : null) : null,
    turnStartedAt: recovered.applied && !finished ? snapshot.turnStartedAt : null,
    // A turn the owner finished is not the one the session runs now.
    admissionId: recovered.applied && !finished && typeof snapshot.admissionId === "string" ? snapshot.admissionId : null
  };
}
function clearInFlightTurnJournal(storedSessionId) {
  if (!storedSessionId) {
    return;
  }
  const timer = persistTimers.get(storedSessionId);
  if (timer) {
    timer.cancel();
    persistTimers.delete(storedSessionId);
  }
  persistLatest.delete(storedSessionId);
  removeSnapshot(storedSessionId);
}
function flushJournals() {
  for (const [id, state] of persistLatest) writeSnapshot(id, state);
  for (const timer of persistTimers.values()) timer.cancel();
  persistLatest.clear();
  persistTimers.clear();
}

// app/session/hooks/use-session-actions/resume-barrier-reread.ts
function recoveredTurnFields(recovery, resumed, running, latest, atStart) {
  const resumedTurnStartedAt = typeof resumed.turn_started_at === "number" && resumed.turn_started_at > 0 ? resumed.turn_started_at * 1e3 : null;
  const answered = recovery.admissionId ?? null;
  return {
    // The execution a recovered journal still names, or none: the next stamped frame of a live turn names it.
    turnAdmissionId: admissionAfterResume(latest, atStart.get(resumed.session_id) ?? {}, answered, resumed.pending),
    ...recovery.applied ? {
      sawAssistantPayload: true,
      // Point live deltas at the recovered row when the backend is
      // still mid-turn; a settled recovery keeps the stream idle.
      streamId: running ? recovery.streamId : null,
      turnStartedAt: running ? recovery.turnStartedAt ?? resumedTurnStartedAt : null
    } : { turnStartedAt: running && resumedTurnStartedAt !== null ? resumedTurnStartedAt : null }
  };
}
function admissionAfterResume(latest, atStart, answered, pending) {
  const named = latest.turnAdmissionId ?? null;
  if (named !== (atStart.turnAdmissionId ?? null)) {
    return named;
  }
  return answered ?? (named && ownerPendingTurns(pending)?.admissionIds.has(named) ? named : null);
}
var durableRowId = ({ id, row_id }) => {
  const value = row_id ?? id;
  return typeof value === "number" && Number.isFinite(value) ? value : void 0;
};
var newestDurableRowId = (messages) => (messages ?? []).reduce((newest, message) => Math.max(newest, durableRowId(message) ?? -Infinity), -Infinity);
function resumeSnapshotSupersedesPage(resumedMessages, pageMessages) {
  const pageNewest = newestDurableRowId(pageMessages);
  return Number.isFinite(pageNewest) && newestDurableRowId(resumedMessages) > pageNewest;
}
function prefetchServesResume(pageSessionId, resumed, page) {
  const resumedSessionId = resumed.session_key || resumed.resumed;
  const sameSession = !pageSessionId || !resumedSessionId || pageSessionId === resumedSessionId;
  return sameSession && !resumeSnapshotSupersedesPage(resumed.messages, page?.messages);
}

// <stdin>
init_transcript_backfill();
init_utils2();
init_chat_messages();

// app/session/hooks/use-prompt-actions/submit.ts
init_chat_messages();
init_utils();
function seedSubmitTurn(state, enteredAt, optimisticId, bubble) {
  return {
    ...state,
    // A fresh user message may never land after a still-pending
    // assistant bubble — settle any leftover (drop it when empty)
    // before appending, or a stale spinner gets stranded
    // mid-transcript above this message forever.
    //
    // Off-screen sends (displayKind 'hidden', widget intents) settle
    // leftovers but append NO bubble: an absent row can't become a
    // dead branch sibling in the runtime repository. The durable row
    // is typed hidden by the gateway, so resume stays bubble-free.
    messages: state.messages.some((m) => m.id === optimisticId) ? state.messages : bubble ? [...finalizeInterruptedMessages(state.messages, state.streamId), bubble()] : finalizeInterruptedMessages(state.messages, state.streamId),
    busy: true,
    awaitingResponse: true,
    pendingBranchGroup: null,
    sawAssistantPayload: false,
    streamId: null,
    // Fresh submit = new turn — clear any leftover interrupt flag, else
    // mutateStream/completeAssistantMessage drop every delta of this turn
    // (what made drained-after-interrupt sends go silent).
    interrupted: false,
    // Arm the turn clock at Enter, not at the backend's message.start —
    // the round trip (submit RPC → gateway accept → WS event) can take
    // seconds under load. message.start keeps this seed (?? Date.now()),
    // and the settle paths clear it as before. `??` on our side too:
    // a queued send that loses the settle race against a still-live
    // turn must not restart that turn's clock.
    turnStartedAt: state.turnStartedAt ?? enteredAt
  };
}
function settleSubmit(state, input, receipt, displayText) {
  const sessionId = input.session_id, text = input.text, options = { displayText };
  const legacyAccepted = false, targetStoredSessionId = state.storedSessionId, liveSessionId = sessionId;
  const submissionId = input.submission_id ?? input.input_id, optimisticId = "user-" + submissionId;
  const updateSessionState = (_, update) => state = update(state);
  const releaseBusy = () => {
  };
  const dropOptimistic = () => {
    if (!input.queued) state = {
      ...state,
      messages: state.messages.filter((m) => m.id !== optimisticId),
      ...!state.turnLive && !state.streamId && { busy: false, awaitingResponse: false, turnStartedAt: null }
    };
  };
  const abortForSessionSwitch = dropOptimistic;
  let tracked;
  const trackPendingSubmission2 = (_, row) => {
    tracked = row;
  };
  const applySubmitReceipt = (result, receiptSessionId) => {
    if (isVoiceStoppedReceipt(result)) {
      dropOptimistic(receiptSessionId);
      releaseBusy();
      return true;
    }
    if (!legacyAccepted && ((result?.submission_id ?? result?.admission_id) !== submissionId || result?.session_id !== void 0 && result.session_id !== receiptSessionId || !["queued", "started", "terminal", "unknown"].includes(result?.status ?? ""))) {
      dropOptimistic(sessionId);
      releaseBusy();
      return false;
    }
    if ((result?.submission_id ?? result?.admission_id) === submissionId) {
      trackPendingSubmission2(targetStoredSessionId ?? liveSessionId, {
        id: submissionId,
        text,
        displayText: options?.displayText,
        status: result.status
      });
      if (result.status === "terminal" || result.status === "unknown") {
        const next = updateSessionState(
          receiptSessionId,
          (state2) => ({
            ...state2,
            messages: result.status === "unknown" ? state2.messages : state2.messages.filter((message) => message.id !== optimisticId),
            ...!state2.turnLive && !state2.streamId && !state2.sawAssistantPayload && {
              busy: false,
              awaitingResponse: false,
              pendingBranchGroup: null,
              turnStartedAt: null
            }
          }),
          targetStoredSessionId
        );
        if (!next.busy && !next.awaitingResponse) {
          releaseBusy();
        }
      }
    }
    if (isForwardedReceipt(legacyAccepted, result)) {
      abortForSessionSwitch(sessionId);
    }
    const rowId2 = result?.user_row_id;
    if (typeof rowId2 === "number" && Number.isSafeInteger(rowId2) && rowId2 > 0) {
      updateSessionState(receiptSessionId, (state2) => {
        const index = state2.messages.findIndex(
          (message) => message.id === optimisticId && message.role === "user"
        );
        if (index < 0 || state2.messages[index].rowId === rowId2) {
          return state2;
        }
        return {
          ...state2,
          messages: state2.messages.map((message, i) => i === index ? { ...message, rowId: rowId2 } : message)
        };
      });
    }
    return true;
  };
  applySubmitReceipt(receipt, sessionId);
  return { state, tracked };
}

// <stdin>
init_pending_submissions();
return {
  applyPending,
  flushJournals,
  mergeOlderTranscriptPage,
  overlayConcurrentMessageChanges,
  ownerPendingTurns,
  pendingSnapshotFence,
  persistInFlightTurnState,
  prefetchServesResume,
  projectQueue,
  readInFlightTurnJournal,
  readPendingSubmission,
  reconcileAuthoritativeMessages,
  recoverInFlightTurnJournal,
  recoveredTurnFields,
  runningAdmission,
  seedSubmitTurn,
  settleSubmit,
  textPart,
  toChatMessages,
  trackPendingSubmission,
  unhideOpeningUserRows
}
}
