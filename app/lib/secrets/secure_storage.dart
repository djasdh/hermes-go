import 'package:flutter_secure_storage/flutter_secure_storage.dart';

/// Android 安全存储，写入 null 等价于删除。
class AppSecureStorage {
  const AppSecureStorage([this._storage = const FlutterSecureStorage()]);

  final FlutterSecureStorage _storage;

  Future<String?> read({required String key}) => _storage.read(key: key);

  Future<void> write({required String key, required String? value}) =>
      value == null ? delete(key: key) : _storage.write(key: key, value: value);

  Future<void> delete({required String key}) => _storage.delete(key: key);

  Future<Map<String, String>> readAll() => _storage.readAll();
}
