import 'package:flutter_secure_storage/flutter_secure_storage.dart';

/// Secret-storage operations backed by [FlutterSecureStorage].
///
/// An explicit injection or `forPlatform` keeps the original implementation
/// and options; storage that stays on this device is the default.
class AppSecureStorage {
  const AppSecureStorage([this._injected]);

  const AppSecureStorage.forPlatform(String operatingSystem, [FlutterSecureStorage? injected]) : _injected = injected;

  final FlutterSecureStorage? _injected;

  FlutterSecureStorage get _storage => _injected ?? const FlutterSecureStorage();

  Future<String?> read({required String key}) => _storage.read(key: key);

  Future<void> write({required String key, required String? value}) =>
      value == null ? delete(key: key) : _storage.write(key: key, value: value);

  Future<void> delete({required String key}) => _storage.delete(key: key);

  Future<Map<String, String>> readAll() => _storage.readAll();
}
