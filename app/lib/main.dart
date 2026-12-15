import 'dart:ui';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import 'app.dart';
import 'diagnostics/app_error_log.dart';
import 'licenses.dart';
import 'state/locale_state.dart';
import 'ui/theme/theme.dart';

Future<void> main() async {
  SteadyFrameBinding();
  appErrorCapture.install();
  registerAppLicenses();
  await AppLanguageController.load();
  SystemChrome.setEnabledSystemUIMode(SystemUiMode.edgeToEdge);
  SystemChrome.setSystemUIOverlayStyle(hermesSystemOverlay(PlatformDispatcher.instance.platformBrightness));
  runApp(const ProviderScope(child: HermesApp()));
}
