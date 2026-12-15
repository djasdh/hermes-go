// 只有应用入口能从基础层引入 UI。用 dart run tool/import_graph.dart --edges 检查依赖。
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';

import '../../tool/import_graph.dart';

void main() {
  test('nothing outside ui/ starts importing ui/', () {
    expect(nonUiToUiEdges(scanLib(Directory('lib'))), isEmpty);
  });

  test('the scanner finds relative, package, conditional and export edges', () {
    final root = Directory.systemTemp.createTempSync('import_direction');
    addTearDown(() => root.deleteSync(recursive: true));
    void write(String path, String source) =>
        (File('${root.path}/lib/$path')..createSync(recursive: true))..writeAsStringSync(source);
    write('ui/a.dart', '');
    write('ui/b.dart', '');
    write('ui/c.dart', '');
    write('ui/d.dart', "import '../state/s.dart';");
    write('state/s.dart', '''
import 'dart:async';
import 'package:flutter/widgets.dart';
import '../ui/a.dart' show A;
import 'package:hermes_go/ui/b.dart'
    if (dart.library.io) '../ui/c.dart';
export 'other.dart';
''');
    write('state/other.dart', "export '../ui/d.dart';");
    write('app.dart', "import 'ui/a.dart';");

    final graph = scanLib(Directory('${root.path}/lib'));
    expect(nonUiToUiEdges(graph), [
      'state/other.dart -> ui/d.dart',
      'state/s.dart -> ui/a.dart',
      'state/s.dart -> ui/b.dart',
      'state/s.dart -> ui/c.dart',
    ]);
    expect(cycles(graph), [
      ['state/other.dart', 'state/s.dart', 'ui/d.dart'],
    ]);
  });
}
