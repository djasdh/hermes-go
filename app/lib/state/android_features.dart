import 'dart:io' show Platform;

import 'package:flutter_riverpod/flutter_riverpod.dart';

/// The OS by Dart's name for it, read through here so a test can be on another
/// one. `Platform.isOhos` only exists on oh-flutter's Dart, hence the string.
final operatingSystemProvider = Provider<String>((ref) => Platform.operatingSystem);

/// Whether this OS has the Android-only features (phone control and the like).
bool androidSystemFeaturesOn(String os) => os == 'android';

final androidSystemFeaturesProvider = Provider<bool>(
  (ref) => androidSystemFeaturesOn(ref.watch(operatingSystemProvider)),
);
