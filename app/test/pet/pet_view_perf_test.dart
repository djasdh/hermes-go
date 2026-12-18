import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/pet/pet_controller.dart';
import 'package:hermes_go/pet/pet_theme.dart';
import 'package:hermes_go/pet/pet_view.dart';

class _CountingPetController extends PetController {
  int ticks = 0;

  @override
  void tick(double dt) {
    ticks++;
    super.tick(dt);
  }
}

void main() {
  testWidgets('idle pet uses low cadence and interaction resumes full frame rate', (tester) async {
    final pet = _CountingPetController();
    addTearDown(pet.dispose);

    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: Center(
            child: Builder(
              builder: (context) => SizedBox(
                width: 300,
                height: 300,
                child: PetView(controller: pet, palette: PetPalette.resolve(context, 'rhine')),
              ),
            ),
          ),
        ),
      ),
    );
    await tester.pump();
    for (var i = 0; i < 60; i++) {
      await tester.pump(const Duration(milliseconds: 16));
    }
    // ~1s idle at 20fps rather than 60/120fps.
    expect(pet.ticks, inInclusiveRange(13, 24));

    final before = pet.ticks;
    final gesture = await tester.startGesture(tester.getCenter(find.byType(PetView)));
    for (var i = 0; i < 10; i++) {
      await tester.pump(const Duration(milliseconds: 16));
    }
    expect(pet.ticks - before, greaterThanOrEqualTo(6));
    await gesture.up();
    await tester.pump();
  });
}
