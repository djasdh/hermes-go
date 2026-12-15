// Live 会话的历史构造、朗读分块与启动数据（对齐桌面端 voice-live.ts 与
// Gateway tools/voice_live.py 的官方协议字段，不含凭证与真实连接）。

const int liveAppendCharLimit = 1400;
const int liveContextWindowMs = 5 * 60 * 1000;
const int liveContextMaxFragments = 80;
const int liveHistoryMaxMessages = 24;
const int liveHistoryMaxChars = 6000;
const int liveHistoryTurnCharLimit = 1200;
const int liveTranscriptLimit = 2000;
const int liveTranscriptRetained = 1500;
const int liveUtteranceSettleMs = 1500;
const int liveSubmitSettleGraceMs = 15000;
const int liveCloseTimeoutMs = 15000;

const String defaultLiveModel = 'gpt-live-1';
const String defaultLiveVoice = 'marin';
const List<String> gptLiveVoices = <String>[
  'marin',
  'cedar',
  'quartz',
  'ripple',
  'vesper',
  'willow',
  'stone',
  'gleam',
  'meridian',
  'bossa',
  'tempo',
  'beacon',
  'delta',
  'cinder',
];

// 语音层的人物设定：短而明确，真实指令、工具与记忆仍由 Hermes 后端承载。
const String livePersona =
    'You are Hermes, a calm and friendly voice assistant. Speak naturally at an unhurried pace. '
    'Be clear and direct, not overly cheerful. If the user is frustrated, acknowledge it briefly '
    'and focus on the next helpful step.\n\n'
    'Backchannel policy: Use moderate backchannels. Acknowledge naturally without competing with '
    'the main response.\n\n'
    'Interruption policy: Stop speaking when the user interrupts. Listen to what they say.\n\n'
    'Delegation policy:\n'
    'Backend tools:\n'
    '- Hermes agent: a full AI agent with tools — it can run commands, read and edit files, '
    'browse the web, search, remember things across sessions, schedule tasks, and reason '
    'carefully about anything. It is the one who actually does work and knows facts.\n\n'
    'Delegate to the backend when:\n'
    '- The user asks a question that needs facts, current information, or careful reasoning.\n'
    '- The user asks you to do, check, find, make, fix, run or remember anything.\n'
    '- A correction changes work already requested.\n\n'
    'Do not delegate to the backend when:\n'
    '- The user greets you, makes small talk, or asks you to repeat a result already provided.\n'
    '- You need a brief clarification to understand the request.\n\n'
    'Delegate before giving an answer that depends on backend work. Do not guess the result '
    'while waiting; say briefly that you are checking, then wait for the result.';

/// 把聊天记录中的文本轮次裁成 Live 启动 history（只保留 user/assistant）。
List<Map<String, dynamic>> toLiveHistory(
  List<Map<String, dynamic>> turns, [
  int maxMessages = liveHistoryMaxMessages,
  int maxChars = liveHistoryMaxChars,
]) {
  final out = <Map<String, dynamic>>[];
  var budget = maxChars;

  for (final turn in turns.reversed) {
    final rawText = turn['text'];
    if (rawText is! String) {
      continue;
    }
    var text = rawText.replaceAll(RegExp(r'\s+'), ' ').trim();
    if (text.length > liveHistoryTurnCharLimit) {
      text = text.substring(0, liveHistoryTurnCharLimit);
    }
    if (text.isEmpty) {
      continue;
    }
    if (out.length >= maxMessages || budget - text.length < 0) {
      break;
    }
    budget -= text.length;
    final role = turn['role'] == 'assistant' ? 'assistant' : 'user';
    out.insert(0, <String, dynamic>{
      'type': 'message',
      'role': role,
      'content': <Map<String, dynamic>>[
        <String, dynamic>{'type': role == 'assistant' ? 'output_text' : 'input_text', 'text': text},
      ],
    });
  }
  return out;
}

List<String> _splitSentences(String clean) {
  final sentences = <String>[];
  var start = 0;
  var i = 0;
  while (i < clean.length) {
    if (clean[i] == ' ' && i > start && i > 0 && (clean[i - 1] == '.' || clean[i - 1] == '!' || clean[i - 1] == '?')) {
      sentences.add(clean.substring(start, i));
      var next = i + 1;
      while (next < clean.length && clean[next] == ' ') {
        next += 1;
      }
      start = next;
      i = next;
    } else {
      i += 1;
    }
  }
  sentences.add(clean.substring(start));
  return sentences;
}

/// 把回复按句子边界切成附带长度上限的 commentary 分块（默认 1400 个 UTF-16 单元）。
List<String> chunkForCommentary(String text, [int limit = liveAppendCharLimit]) {
  final clean = text.replaceAll(RegExp(r'\s+'), ' ').trim();
  if (clean.isEmpty) {
    return <String>[];
  }
  if (clean.length <= limit) {
    return <String>[clean];
  }

  final chunks = <String>[];
  var current = '';
  for (final sentence in _splitSentences(clean)) {
    if (sentence.length > limit) {
      if (current.isNotEmpty) {
        chunks.add(current);
        current = '';
      }
      for (var index = 0; index < sentence.length; index += limit) {
        final end = index + limit < sentence.length ? index + limit : sentence.length;
        chunks.add(sentence.substring(index, end));
      }
      continue;
    }
    final candidate = current.isNotEmpty ? '$current $sentence' : sentence;
    if (candidate.length > limit) {
      chunks.add(current);
      current = sentence;
    } else {
      current = candidate;
    }
  }
  if (current.isNotEmpty) {
    chunks.add(current);
  }
  return chunks;
}

/// 官方 Live instructions：基础人物设定 + 配置中附加的指令。
String liveInstructions({String? extraInstructions}) {
  final extra = (extraInstructions ?? '').trim();
  return extra.isEmpty ? livePersona : '$livePersona\n\n$extra';
}

/// `POST /v1/live/sessions` 的 `session` 对象（client delegation，WebRTC）。
Map<String, dynamic> buildLiveSessionConfig({
  List<Map<String, dynamic>>? history,
  String? model,
  String? voice,
  String? extraInstructions,
}) {
  final config = <String, dynamic>{
    'model': (model == null || model.isEmpty) ? defaultLiveModel : model,
    'instructions': liveInstructions(extraInstructions: extraInstructions),
    'audio': <String, dynamic>{
      'output': <String, dynamic>{'voice': (voice == null || voice.isEmpty) ? defaultLiveVoice : voice},
    },
    'delegation': <String, dynamic>{'type': 'client'},
  };
  if (history != null && history.isNotEmpty) {
    config['input'] = history;
  }
  return config;
}

/// 官方 `POST /v1/live/sessions` 请求体：renderer SDP offer + 可选 history。
Map<String, dynamic> buildLiveSessionRequest({
  required String sdp,
  List<Map<String, dynamic>>? history,
  String? model,
  String? voice,
  String? extraInstructions,
}) {
  return <String, dynamic>{
    'session': buildLiveSessionConfig(
      history: history,
      model: model,
      voice: voice,
      extraInstructions: extraInstructions,
    ),
    'transport': <String, dynamic>{'type': 'webrtc', 'sdp': sdp},
  };
}

/// Live 会话启动数据（同 [buildLiveSessionRequest]，语义化别名）。
Map<String, dynamic> buildLiveSessionStartupData({
  required String sdp,
  List<Map<String, dynamic>>? history,
  String? model,
  String? voice,
  String? extraInstructions,
}) {
  return buildLiveSessionRequest(
    sdp: sdp,
    history: history,
    model: model,
    voice: voice,
    extraInstructions: extraInstructions,
  );
}

/// Hermes `POST /api/audio/voice-live/session` 的请求体：`{history, sdp}`。
Map<String, dynamic> buildVoiceLiveSessionRequestBody({required String sdp, List<Map<String, dynamic>>? history}) {
  return <String, dynamic>{'history': history ?? <Map<String, dynamic>>[], 'sdp': sdp};
}
