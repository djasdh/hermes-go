// ignore: unused_import
import 'package:intl/intl.dart' as intl;
import 'app_localizations.dart';

// ignore_for_file: type=lint

/// The translations for English (`en`).
class L10nEn extends L10n {
  L10nEn([String locale = 'en']) : super(locale);

  @override
  String get androidShellAdbHint =>
      'Connects to this phone\'s wireless debugging with the app\'s private ADB identity only.';

  @override
  String get androidShellConfirmationNote =>
      'Every command needs confirmation and may change system settings and files.';

  @override
  String get androidShellEnableHint =>
      'Independent of non-disruptive mode and screen confirmation.\n\nOnly adds an Android command channel; Ubuntu tools like bash and run_code keep working side by side.';

  @override
  String get androidShellErrorIdentityChanged => 'The channel identity changed. Stop, then authorize or connect again.';

  @override
  String get androidShellErrorNativeUnavailable => 'The Android Shell native module is unavailable in this build.';

  @override
  String get androidShellErrorStopFailed => 'Stopping was not confirmed. Refresh the status and retry stopping.';

  @override
  String get androidShellErrorTransportLost =>
      'Channel disconnected. Check the outcome first—never auto-retry a sent command. Reconnect if needed.';

  @override
  String androidShellLimits(int seconds, int bytes) {
    return 'Up to $seconds seconds and $bytes output bytes per command';
  }

  @override
  String get androidShellMasterOff => 'Turn on Phone control on the previous page first.';

  @override
  String get androidShellReady => 'Connected';

  @override
  String get androidShellRefresh => 'Refresh status';

  @override
  String get androidShellRiskAction => 'Allow Android Shell';

  @override
  String get androidShellRiskBody =>
      'Runs with the channel\'s actual UID and can modify apps, settings, and shared files—screen app rules can\'t fully block it.\n\nEvery command still needs native approval. Only allow commands you trust.';

  @override
  String get androidShellRiskTitle => 'Allow Android system commands?';

  @override
  String get androidShellShizukuHint =>
      'Uses a running Shizuku (requires separate authorization). Doesn\'t need Android 14, accessibility, or non-disruptive mode.';

  @override
  String get androidShellSubtitle =>
      'Run Android system commands on this phone via Shizuku or self-ADB (separate from Ubuntu bash).';

  @override
  String get commonCancel => 'Cancel';

  @override
  String get commonRetry => 'Retry';

  @override
  String get commonClose => 'Close';

  @override
  String commonItemCount(int count) {
    String _temp0 = intl.Intl.pluralLogic(count, locale: localeName, other: '$count items', one: '1 item');
    return '$_temp0';
  }

  @override
  String commonMonthDay(String month, int day) {
    String _temp0 = intl.Intl.selectLogic(month, {
      '1': 'Jan',
      '2': 'Feb',
      '3': 'Mar',
      '4': 'Apr',
      '5': 'May',
      '6': 'Jun',
      '7': 'Jul',
      '8': 'Aug',
      '9': 'Sep',
      '10': 'Oct',
      '11': 'Nov',
      '12': 'Dec',
      'other': '$month',
    });
    return '$_temp0 $day';
  }

  @override
  String get localeTitle => 'Language';

  @override
  String get localeSystem => 'System';

  @override
  String get localeZh => '简体中文';

  @override
  String get localeEn => 'English';

  @override
  String get performanceTitle => 'Performance';

  @override
  String get performanceAuto => 'Auto';

  @override
  String get performanceFull => 'Full';

  @override
  String get performanceLight => 'Light';

  @override
  String get performanceEffects => 'Interface effects';

  @override
  String get performanceBlur => 'Glass blur';

  @override
  String get performanceAnimations => 'Interface animation';

  @override
  String get performanceSystemMotion => 'Also follows the system\'s remove animations setting';

  @override
  String get performanceFluid => 'Fluid motion';

  @override
  String get performanceFluidHint =>
      'Springy releases, a soft glow under your finger, cards that open into pages. Costs almost no battery';

  @override
  String get performanceMotionDetails => 'Motion details';

  @override
  String get performanceMotionDetailsHint => 'Tune progressive blur, shimmer, and text reveal';

  @override
  String get performanceProgressiveBlur => 'Progressive edge blur';

  @override
  String get performanceProgressiveBlurHint => 'Soften content fading under top and bottom bars';

  @override
  String get performanceTextShimmer => 'Thinking text shimmer';

  @override
  String get performanceTextShimmerHint => 'Subtle sheen across thinking and active status labels';

  @override
  String get performanceTextScramble => 'Text scramble reveal';

  @override
  String get performanceTextScrambleHint => 'Decode-style character transition on status and title changes';

  @override
  String get performanceDynamicToolbar => 'Dynamic toolbar motion';

  @override
  String get performanceDynamicToolbarHint => 'Spring transitions when toolbars expand and settle';

  @override
  String get performanceRefresh => 'Refresh rate';

  @override
  String get performanceRefreshMax => 'Max';

  @override
  String get performanceRefreshSystem => 'System';

  @override
  String get performanceRefreshHint =>
      'Auto: fastest while drawing, handed back when still; System: the system decides.';

  @override
  String get phoneAccentAmber => 'Amber';

  @override
  String get phoneAccentCustom => 'Custom';

  @override
  String get phoneAccentDaiqing => 'Teal';

  @override
  String get phoneAccentDusk => 'Dusk';

  @override
  String get phoneAccentGraphite => 'Slate';

  @override
  String get phoneAccentMist => 'Mist';

  @override
  String get phoneAccentTurquoise => 'Aqua';

  @override
  String get phoneAutoDismissTitle => 'Close pop-ups automatically';

  @override
  String get phoneCheckUnknown => 'Not sure';

  @override
  String get phoneControlAccessibilityService => 'Accessibility service';

  @override
  String get phoneControlAdvanced => 'More settings';

  @override
  String get phoneControlNotifications => 'Notifications';

  @override
  String get phoneControlReadScreen => 'Read current screen';

  @override
  String get phoneDndDirectAdb => 'Direct ADB';

  @override
  String get phoneLocalOcrDetails =>
      'On by default. When off, OCR won’t load or initialize the SDK or start new runs (in-flight work may still finish). Remote QR pairing initializes the shared SDK independently without turning OCR on.\n\nScreenshots and recognized text may go to your configured model. Turning this off doesn’t uninstall the SDK or guarantee clearing or halting previously collected SDK stats.';

  @override
  String get phoneLocalOcrDisclosure =>
      'Runs on-device—screenshots and text never go to Google. Google’s SDK collects usage stats like device model, app version, and latency.';

  @override
  String get phoneLocalOcrSummary =>
      'On-device recognition; results may go to your model. The SDK collects usage statistics.';

  @override
  String get phoneLocalOcrTitle => 'Text recognition';

  @override
  String get phoneOperatorModelTitle => 'Fast phone control';

  @override
  String get phonePreviewInUse => 'Another task is being previewed';

  @override
  String get phonePreviewOff => 'The task ended or preview is off';

  @override
  String get phonePreviewOpen => 'View background screen';

  @override
  String get phonePreviewTitle => 'Live background preview';

  @override
  String get phonePreviewUnavailable => 'Preview is unavailable or the screen is protected';

  @override
  String get phonePreviewWaiting => 'Waiting for a new background frame';

  @override
  String phoneSelfCheckReason(String reason) {
    String _temp0 = intl.Intl.selectLogic(reason, {
      'busy': 'Phone or channel is busy.',
      'unsupported': 'Device or privileged peer doesn’t support this check.',
      'cancelled': 'Request was cancelled or expired.',
      'disabled': 'Phone control is off.',
      'locked': 'Device is locked.',
      'identity': 'Original run or channel identity changed.',
      'invalid': 'Request or result couldn’t be verified.',
      'display': 'Temporary display wasn’t confirmed.',
      'input': 'Input delivery wasn’t confirmed; sent input isn’t retried.',
      'cleanup': 'Resource cleanup unconfirmed. Reconnect the channel and check again.',
      'denied': 'The system denied this action.',
      'timeout': 'Timed out; sent work may still complete.',
      'unavailable': 'Local state or selected channel is unavailable.',
      'target_unavailable': 'Couldn’t verify the fixed target. Finish cleanup before restarting.',
      'target_changed': 'Original target changed. Continue cleanup only.',
      'target_cleanup': 'Target cleanup unconfirmed. Reconnect the channel and check again.',
      'target_main': 'Target appeared on MAIN; remaining steps stopped. Complete cleanup.',
      'target_readback': 'Fixed target count or text readback mismatched. Don’t retry—complete cleanup.',
      'tree_cleanup': 'Tree cleanup unconfirmed. Reconnect the channel and check again.',
      'target_launch': 'Target launch denied or unconfirmed. Check the device and complete cleanup.',
      'frame_unavailable': 'No usable local pattern frame captured. Complete cleanup before restarting.',
      'frame_mismatch': 'Captured frame didn’t match this target and stage. Complete cleanup.',
      'continuity': 'Limited controlled refresh unconfirmed (not a frame-rate result).',
      'main_changed': 'MAIN samples changed (may include user actions). Complete cleanup; cause isn’t established.',
      'main_unchanged': 'No change at these finite samples; disturbance between samples remains unknown.',
      'main_incomplete': 'MAIN samples are incomplete; cannot prove zero disturbance.',
      'not_installed': 'OCR isn’t included in this check and wasn’t tested.',
      'other': 'Received an unrecognized result.',
    });
    return '$_temp0';
  }

  @override
  String phoneSelfCheckRunState(String state) {
    String _temp0 = intl.Intl.selectLogic(state, {
      'idle': 'Not started',
      'running': 'Running partial check',
      'cleaning': 'Cleaning up (cancel won’t undo sent input)',
      'done': 'Check ended; see Technical details',
      'cancelled': 'Cancelled; observed actions stay recorded',
      'other': 'Status unavailable',
    });
    return '$_temp0';
  }

  @override
  String phoneSelfCheckStepState(String state) {
    String _temp0 = intl.Intl.selectLogic(state, {
      'not_run': 'Not run / no observation',
      'running': 'Running',
      'pass': 'Observed pass',
      'fail': 'Failed',
      'skipped': 'Skipped',
      'unknown': 'Unconfirmed',
      'cancelled': 'Cancelled',
      'other': 'Unconfirmed',
    });
    return '$_temp0';
  }

  @override
  String get phoneSkillReplayToComposer => 'Insert into this conversation';

  @override
  String get phoneSkillReplayUnavailable =>
      'This route can’t run in controlled mode on this phone, but still works as a regular skill template.';

  @override
  String get remoteSwitchToPhone => 'Use this phone';

  @override
  String get statePhoneNotReady => 'Phone control isn’t ready';

  @override
  String get viewModelEnterKey => 'Enter API key';

  @override
  String get viewModelManageProviders => 'Manage providers';
}
