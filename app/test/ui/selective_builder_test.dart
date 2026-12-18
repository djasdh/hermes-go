import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/ui/common/selective_builder.dart';

class _Source extends ChangeNotifier {
  int value = 0;

  void set(int next) {
    value = next;
    notifyListeners();
  }
}

void main() {
  testWidgets('SelectiveListenableBuilder skips unrelated notifications', (tester) async {
    final source = _Source();
    addTearDown(source.dispose);
    var builds = 0;

    await tester.pumpWidget(
      Directionality(
        textDirection: TextDirection.ltr,
        child: SelectiveListenableBuilder(
          listenable: source,
          selector: () => source.value.isEven,
          builder: (context) {
            builds++;
            return Text('parity:${source.value.isEven}', textDirection: TextDirection.ltr);
          },
        ),
      ),
    );
    expect(builds, 1);

    source.set(2); // still even
    await tester.pump();
    expect(builds, 1);

    source.set(3); // parity changed
    await tester.pump();
    expect(builds, 2);
    expect(find.text('parity:false'), findsOneWidget);
  });
}
