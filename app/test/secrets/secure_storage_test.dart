import 'package:flutter_secure_storage/flutter_secure_storage.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/secrets/secure_storage.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  setUp(() {
    FlutterSecureStorage.setMockInitialValues({});
  });

  test('read, write, delete and readAll round-trip', () async {
    const store = AppSecureStorage();
    expect(await store.read(key: 'remote.中文'), isNull);
    await store.write(key: 'remote.中文', value: 'SSH 私钥🔐\nline two');
    expect(await store.read(key: 'remote.中文'), 'SSH 私钥🔐\nline two');
    expect(await store.readAll(), {'remote.中文': 'SSH 私钥🔐\nline two'});
    await store.write(key: 'remote.中文', value: null);
    expect(await store.readAll(), isEmpty);
  });

  test('a null write is a delete', () async {
    const store = AppSecureStorage();
    await store.write(key: 'k', value: 'v');
    await store.write(key: 'k', value: null);
    expect(await store.read(key: 'k'), isNull);
  });

  test('explicit Flutter injections and platforms share the same storage', () async {
    const android = AppSecureStorage.forPlatform('android');
    await android.write(key: 'original', value: 'keystore value');
    expect(await const FlutterSecureStorage().read(key: 'original'), 'keystore value');
    const injected = AppSecureStorage.forPlatform('android', FlutterSecureStorage());
    expect(await injected.readAll(), {'original': 'keystore value'});
    await injected.delete(key: 'original');
    expect(await android.readAll(), isEmpty);
  });
}
