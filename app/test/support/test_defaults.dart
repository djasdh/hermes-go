// The app-wide switches every test file starts from. Set by
// `test/flutter_test_config.dart` when a file has a process to itself, and
// again before each file of a bundle (`support/bundle.dart`).

import 'package:hermes_go/l10n/l10n.dart';
import 'package:hermes_go/performance/performance_state.dart';
import 'package:hermes_go/state/locale_state.dart';

import 'english_preview.dart';
import 'quiet_performance.dart';

void applyTestDefaults() {
  // No device facts in tests: the app reads "unavailable" at once.
  PerformanceChannel.create = QuietPerformanceChannel.new;
  // Tests run in Chinese (finders were made in it); English tests opt in with
  // AppLocale.use(AppLocale.en) + an English MaterialApp.
  AppLanguageController.initial = AppLanguage.zh;
  AppLocale.use(AppLocale.zhCN);
  setUpEnglishPreview();
}
