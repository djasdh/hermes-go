import 'dart:async';
import 'dart:math' as math;

import 'package:flutter_webrtc/flutter_webrtc.dart';
import 'package:flutter/services.dart';

import 'hermes_runtime_client.dart';

/// 负责本机 WebRTC 音频及用户主动共享的屏幕视频，经 Node Bridge 交换信令与
/// `oai-events` DataChannel 文本。不解析业务事件，也不把任何音频数据送往 Node。
class LiveMediaHost {
  LiveMediaHost();

  final HermesRuntimeClient _client = HermesRuntimeClient();
  final Map<String, _LiveCall> _calls = <String, _LiveCall>{};
  final Set<String> _opening = <String>{};
  bool _disposed = false;

  Future<void> handle(Map<Object?, Object?> data) async {
    if (_disposed) return;
    final rawCallId = data['callId'];
    final callId = rawCallId is String ? rawCallId.trim() : '';
    final op = data['op'];
    if (callId.isEmpty || op is! String) return;

    try {
      switch (op) {
        case 'open':
          await _open(callId, data['screenVideo'] == true);
        case 'screen':
          final call = _calls[callId];
          if (call != null) await _screen(call, data['enabled'] == true);
        case 'answer':
          await _answer(callId, data['sdp']);
        case 'send':
          await _send(callId, data['text']);
        case 'mute':
          await _mute(callId, data['muted']);
        case 'silence':
          await _silence(callId, data['muted']);
        case 'close':
          await _close(callId, notify: true);
      }
    } catch (error) {
      await _signal(callId, 'error', text: '$error');
    }
  }

  void dispose() {
    if (_disposed) return;
    _disposed = true;
    _opening.clear();
    final calls = _calls.values.toList(growable: false);
    _calls.clear();
    for (final call in calls) {
      unawaited(_release(call, notify: true));
    }
  }

  Future<void> _open(String callId, bool screenVideo) async {
    if (_calls.containsKey(callId) || !_opening.add(callId)) return;

    MediaStream? stream;
    RTCPeerConnection? pc;
    _LiveCall? call;
    try {
      stream = await navigator.mediaDevices.getUserMedia(<String, dynamic>{
        'audio': <String, dynamic>{'echoCancellation': true, 'noiseSuppression': true, 'autoGainControl': true},
        'video': false,
      });
      // 在系统麦克风授权弹窗、建连期间挂断，也要归还迟到的音轨。
      if (!_opening.contains(callId)) {
        await _disposeStream(stream);
        return;
      }
      final audioTracks = stream.getAudioTracks();
      if (audioTracks.isEmpty) {
        throw StateError('未能获取音频输入');
      }
      final localTrack = audioTracks.first;

      pc = await createPeerConnection(<String, dynamic>{'iceServers': <Object>[]});
      if (!_opening.contains(callId)) {
        await _disposeStream(stream);
        await _disposePeerConnection(pc);
        return;
      }
      await pc.addTrack(localTrack, stream);
      if (!_opening.remove(callId)) {
        await _disposeStream(stream);
        await _disposePeerConnection(pc);
        return;
      }

      final activePc = pc;
      final activeCall = _LiveCall(callId: callId, pc: activePc, localStream: stream, localTrack: localTrack);
      call = activeCall;
      _calls[callId] = activeCall;
      if (screenVideo) {
        activeCall.video = await activePc.addTransceiver(
          kind: RTCRtpMediaType.RTCRtpMediaTypeVideo,
          init: RTCRtpTransceiverInit(direction: TransceiverDirection.SendOnly),
        );
        if (activeCall.closed) return;
      }

      final iceComplete = Completer<void>();
      activeCall.iceComplete = iceComplete;
      activePc.onIceGatheringState = (state) {
        if (state == RTCIceGatheringState.RTCIceGatheringStateComplete && !iceComplete.isCompleted) {
          iceComplete.complete();
        }
      };
      activePc.onDataChannel = (channel) => _bindDataChannel(activeCall, channel);
      activePc.onTrack = (event) => _attachRemoteTrack(activeCall, event.track);
      activePc.onAddStream = (remote) {
        for (final track in remote.getAudioTracks()) {
          _attachRemoteTrack(activeCall, track);
        }
      };
      activePc.onConnectionState = (state) {
        if (activeCall.closed) return;
        if (state == RTCPeerConnectionState.RTCPeerConnectionStateFailed ||
            state == RTCPeerConnectionState.RTCPeerConnectionStateClosed) {
          _failCall(activeCall);
        }
      };
      activePc.onIceConnectionState = (state) {
        if (activeCall.closed) return;
        if (state == RTCIceConnectionState.RTCIceConnectionStateFailed ||
            state == RTCIceConnectionState.RTCIceConnectionStateClosed) {
          _failCall(activeCall);
        }
      };

      final dataChannel = await activePc.createDataChannel('oai-events', RTCDataChannelInit());
      if (activeCall.closed) {
        await dataChannel.close();
        return;
      }
      _bindDataChannel(activeCall, dataChannel);

      final offer = await activePc.createOffer(<String, dynamic>{
        'offerToReceiveAudio': true,
        'offerToReceiveVideo': false,
      });
      if (activeCall.closed) return;
      await activePc.setLocalDescription(offer);
      if (activeCall.closed) return;

      final gathering = await activePc.getIceGatheringState();
      if (gathering != RTCIceGatheringState.RTCIceGatheringStateComplete && !iceComplete.isCompleted) {
        try {
          await iceComplete.future.timeout(const Duration(milliseconds: 400));
        } on TimeoutException {
          // 无候选也能把已收集到的本地描述交给对端，避免无 STUN 网络下卡住。
        }
      }
      if (activeCall.closed) return;

      final localDescription = await activePc.getLocalDescription();
      final sdp = localDescription?.sdp ?? offer.sdp;
      if (sdp == null || sdp.isEmpty) {
        throw StateError('未能生成 WebRTC offer');
      }
      if (activeCall.closed) return;
      await _signal(callId, 'offer', sdp: sdp);
    } catch (_) {
      if (call != null) {
        await _release(call, notify: false);
      } else {
        if (stream != null) await _disposeStream(stream);
        if (pc != null) await _disposePeerConnection(pc);
      }
      rethrow;
    } finally {
      _opening.remove(callId);
    }
  }

  Future<void> _answer(String callId, Object? rawSdp) async {
    final call = _calls[callId];
    if (call == null || call.closed) return;
    final sdp = rawSdp is String ? rawSdp : '';
    if (sdp.isEmpty) {
      throw StateError('answer 缺少 sdp');
    }
    await call.pc.setRemoteDescription(RTCSessionDescription(sdp, 'answer'));
    if (call.closed) return;
    if (call.remoteSilenced) {
      await _applyRemoteSilence(call);
    }
    _startStats(call);
    await _signal(callId, 'answered');
    final video = call.video;
    if (video != null && !call.closed) {
      TransceiverDirection? direction;
      try {
        direction = await video.getCurrentDirection();
      } catch (_) {}
      await _signal(callId, 'videoReady', enabled: direction == TransceiverDirection.SendOnly);
    }
  }

  Future<bool> _projection(_LiveCall call, bool enabled) async {
    return await const MethodChannel('hermes/live')
            .invokeMethod<bool>('screenSharing', {'callId': call.callId, 'enabled': enabled}) ==
        true;
  }

  Future<void> _screen(_LiveCall call, bool enabled) async {
    if (call.closed || call.sharingPending) return;
    call.sharingPending = true;
    String? error;
    try {
      if (!enabled) {
        await _stopScreen(call);
      } else if (call.display == null) {
        final video = call.video;
        if (video == null || !await Helper.requestCapturePermission()) {
          error = '未授权屏幕共享';
        } else if (!call.closed) {
          if (!await _projection(call, true)) throw StateError('无法启动屏幕共享');
          if (call.closed) return;
          final stream = await navigator.mediaDevices.getDisplayMedia({'audio': false, 'video': true});
          if (call.closed) {
            await _disposeStream(stream);
            return;
          }
          call.display = stream;
          final track = stream.getVideoTracks().first;
          track.onEnded = () {
            if (identical(call.display, stream)) unawaited(_screen(call, false));
          };
          await video.sender.replaceTrack(track);
        }
      }
    } catch (_) {
      await _stopScreen(call);
      error = '无法共享屏幕，语音仍可使用';
    } finally {
      call.sharingPending = false;
      if (!call.closed) await _signal(call.callId, 'screen', enabled: call.display != null, text: error);
    }
  }

  Future<void> _stopScreen(_LiveCall call) async {
    final stream = call.display;
    call.display = null;
    if (stream != null) {
      try {
        await call.video?.sender.replaceTrack(null);
      } catch (_) {}
      await _disposeStream(stream);
    }
    if (!call.closed) {
      try {
        await _projection(call, false);
      } catch (_) {}
    }
  }

  void _bindDataChannel(_LiveCall call, RTCDataChannel channel) {
    if (call.closed) {
      unawaited(channel.close());
      return;
    }
    if (call.dataChannels.any((item) => identical(item, channel))) return;
    call.dataChannels.add(channel);
    channel.onDataChannelState = (state) {
      if (call.closed) return;
      if (state == RTCDataChannelState.RTCDataChannelOpen) {
        _markOpened(call);
      } else if (state == RTCDataChannelState.RTCDataChannelClosed) {
        final anyOpen = call.dataChannels.any((item) => item.state == RTCDataChannelState.RTCDataChannelOpen);
        if (call.eventChannel == channel || !anyOpen) _failCall(call);
      }
    };
    channel.onMessage = (message) {
      if (call.closed || message.isBinary) return;
      _markOpened(call);
      // 百炼会通过服务端创建的 txt 通道推送事件；后续指令也沿收到事件的通道发送。
      call.eventChannel = channel;
      final opening = call.openSignal;
      unawaited(
        (opening ?? Future<void>.value()).then((_) {
          if (!call.closed) return _signal(call.callId, 'message', text: message.text);
        }),
      );
    };
    if (channel.state == RTCDataChannelState.RTCDataChannelOpen) {
      _markOpened(call);
    }
  }

  void _markOpened(_LiveCall call) {
    if (call.opened || call.closed) return;
    call.opened = true;
    call.openSignal = _signal(call.callId, 'open');
  }

  Future<void> _send(String callId, Object? rawText) async {
    final call = _calls[callId];
    if (call == null || call.closed) return;
    if (rawText is! String) {
      throw StateError('send 缺少 text');
    }
    RTCDataChannel? channel = call.eventChannel;
    if (channel == null || channel.state != RTCDataChannelState.RTCDataChannelOpen) {
      for (final item in call.dataChannels) {
        if (item.state == RTCDataChannelState.RTCDataChannelOpen) {
          channel = item;
          break;
        }
      }
    }
    if (channel == null || channel.state != RTCDataChannelState.RTCDataChannelOpen) {
      throw StateError('DataChannel 尚未打开');
    }
    await channel.send(RTCDataChannelMessage(rawText));
  }

  Future<void> _mute(String callId, Object? rawMuted) async {
    final call = _calls[callId];
    if (call == null || call.closed) return;
    call.muted = rawMuted is bool ? rawMuted : true;
    // 与 Desktop 一样只静音此通话，避免修改系统 AudioManager 的全局麦克风开关。
    call.localTrack.enabled = !call.muted;
  }

  Future<void> _silence(String callId, Object? rawMuted) async {
    final call = _calls[callId];
    if (call == null || call.closed) return;
    call.remoteSilenced = rawMuted is bool ? rawMuted : true;
    await _applyRemoteSilence(call);
  }

  Future<void> _applyRemoteSilence(_LiveCall call) async {
    for (final track in List<MediaStreamTrack>.of(call.remoteTracks)) {
      try {
        await Helper.setVolume(call.remoteSilenced ? 0.0 : 1.0, track);
      } catch (_) {
        // 某些平台没有 setVolume，退化为开关轨道。
      }
      track.enabled = !call.remoteSilenced;
    }
  }

  void _attachRemoteTrack(_LiveCall call, MediaStreamTrack track) {
    if (call.closed || track.kind != 'audio') return;
    final id = track.id;
    final exists = id != null
        ? call.remoteTracks.any((item) => item.id == id)
        : call.remoteTracks.any((item) => identical(item, track));
    if (!exists) {
      call.remoteTracks.add(track);
      unawaited(_applyRemoteSilence(call));
    }
  }

  void _startStats(_LiveCall call) {
    if (call.statsTimer != null || call.closed) return;
    call.statsTimer = Timer.periodic(const Duration(milliseconds: 250), (_) {
      unawaited(_pollStats(call));
    });
  }

  Future<void> _pollStats(_LiveCall call) async {
    if (call.closed || call.pollingStats) return;
    call.pollingStats = true;
    try {
      final reports = await call.pc.getStats();
      if (call.closed) return;

      double? remoteLevel;
      double? localLevel;
      for (final report in reports) {
        if (!_isAudioReport(report)) continue;
        if (report.type == 'inbound-rtp') {
          final level = _audioLevelOf(report, call.remoteEnergy);
          if (level != null && (remoteLevel == null || level > remoteLevel)) {
            remoteLevel = level;
          }
        } else if (report.type == 'media-source' || report.type == 'outbound-rtp') {
          final level = _audioLevelOf(report, call.localEnergy);
          if (level != null && (localLevel == null || level > localLevel)) {
            localLevel = level;
          }
        }
      }

      if (remoteLevel != null) {
        final speaking = remoteLevel >= 0.015;
        if (speaking != call.speaking) {
          call.speaking = speaking;
          unawaited(_signal(call.callId, 'speaking', level: speaking ? 1 : 0));
        }
      }

      if (localLevel != null) {
        final level = (localLevel.clamp(0.0, 1.0) * 100).round() / 100.0;
        final last = call.lastLevel;
        if (last == null || (level - last).abs() >= 0.01) {
          call.lastLevel = level;
          unawaited(_signal(call.callId, 'level', level: level));
        }
      }
    } catch (_) {
      // 连接关闭期间 getStats 可能失败；下次定时器再试或随通话结束停止。
    } finally {
      call.pollingStats = false;
    }
  }

  bool _isAudioReport(StatsReport report) {
    final values = report.values;
    final kind = values['kind'] ?? values['mediaType'];
    if (kind == null) return true;
    return kind == 'audio';
  }

  double? _audioLevelOf(StatsReport report, Map<String, _EnergySample> cache) {
    final values = report.values;
    final rawLevel = values['audioLevel'];
    if (rawLevel is num && rawLevel.isFinite) {
      return rawLevel.toDouble().clamp(0.0, 1.0);
    }
    final rawEnergy = values['totalAudioEnergy'];
    if (rawEnergy is! num || !rawEnergy.isFinite) return null;
    final rawDuration = values['totalSamplesDuration'];
    final time = rawDuration is num && rawDuration.isFinite ? rawDuration.toDouble() : report.timestamp / 1000000.0;
    final energy = rawEnergy.toDouble();
    final previous = cache[report.id];
    cache[report.id] = _EnergySample(energy, time);
    if (previous == null) return null;
    final deltaEnergy = energy - previous.energy;
    final deltaTime = time - previous.time;
    if (deltaTime <= 0 || deltaEnergy <= 0) return 0.0;
    return math.sqrt(deltaEnergy / deltaTime).clamp(0.0, 1.0);
  }

  void _failCall(_LiveCall call) {
    if (call.closed) return;
    unawaited(_close(call.callId, notify: true));
  }

  Future<void> _close(String callId, {required bool notify}) async {
    _opening.remove(callId);
    final call = _calls.remove(callId);
    if (call == null) return;
    await _release(call, notify: notify);
  }

  Future<void> _release(_LiveCall call, {required bool notify}) async {
    if (call.closed) return;
    call.closed = true;
    if (identical(_calls[call.callId], call)) {
      _calls.remove(call.callId);
    }
    call.statsTimer?.cancel();
    if (call.display != null) await _stopScreen(call);
    call.statsTimer = null;
    final iceComplete = call.iceComplete;
    if (iceComplete != null && !iceComplete.isCompleted) {
      iceComplete.complete();
    }

    Future<void>? closedSignal;
    if (notify && !call.signaledClosed) {
      call.signaledClosed = true;
      closedSignal = _signal(call.callId, 'closed');
    }

    final pc = call.pc;
    pc.onIceGatheringState = null;
    pc.onTrack = null;
    pc.onAddStream = null;
    pc.onConnectionState = null;
    pc.onIceConnectionState = null;
    pc.onDataChannel = null;
    for (final dataChannel in call.dataChannels) {
      dataChannel.onDataChannelState = null;
      dataChannel.onMessage = null;
      try {
        await dataChannel.close();
      } catch (_) {}
    }
    call.dataChannels.clear();
    call.eventChannel = null;
    await _disposeStream(call.localStream);
    await _disposePeerConnection(pc);
    await closedSignal;
  }

  Future<void> _disposeStream(MediaStream stream) async {
    for (final track in stream.getTracks()) {
      try {
        await track.stop();
      } catch (_) {}
    }
    try {
      await stream.dispose();
    } catch (_) {}
  }

  Future<void> _disposePeerConnection(RTCPeerConnection pc) async {
    try {
      await pc.close();
    } catch (_) {}
    try {
      await pc.dispose();
    } catch (_) {}
  }

  Future<void> _signal(String callId, String type, {String? sdp, String? text, num? level, bool? enabled}) async {
    try {
      final accepted = await _client.bridgeCall('desktop.live.signal', <String, Object?>{
        'callId': callId,
        'type': type,
        'sdp': ?sdp,
        'text': ?text,
        'level': ?level,
        'enabled': ?enabled,
      });
      if (accepted == false) await _close(callId, notify: false);
    } catch (_) {
      await _close(callId, notify: false);
    }
  }
}

class _LiveCall {
  _LiveCall({required this.callId, required this.pc, required this.localStream, required this.localTrack});

  final String callId;
  final RTCPeerConnection pc;
  final MediaStream localStream;
  final MediaStreamTrack localTrack;
  RTCRtpTransceiver? video;
  MediaStream? display;
  bool sharingPending = false;

  final List<RTCDataChannel> dataChannels = <RTCDataChannel>[];
  RTCDataChannel? eventChannel;
  Future<void>? openSignal;
  final List<MediaStreamTrack> remoteTracks = <MediaStreamTrack>[];
  final Map<String, _EnergySample> remoteEnergy = <String, _EnergySample>{};
  final Map<String, _EnergySample> localEnergy = <String, _EnergySample>{};

  Completer<void>? iceComplete;
  Timer? statsTimer;
  bool closed = false;
  bool signaledClosed = false;
  bool opened = false;
  bool muted = false;
  bool remoteSilenced = false;
  bool speaking = false;
  double? lastLevel;
  bool pollingStats = false;
}

class _EnergySample {
  const _EnergySample(this.energy, this.time);

  final double energy;
  final double time;
}
