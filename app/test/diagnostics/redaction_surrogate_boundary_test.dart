import 'dart:convert';

import 'package:hermes_go/diagnostics/redact.dart';
import 'package:flutter_test/flutter_test.dart';

void _expectValidOutput(String input, String expected) {
  final output = redactDiagnostics(input);
  expect(output, expected);
  expect(utf8.decode(utf8.encode(output)), output);
  for (final line in output.split('\n')) {
    expect(line.length, lessThanOrEqualTo(maxLineLength + 1));
  }
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  test('keeps a complete pair that fits exactly at the line budget', () {
    final input = '${'A' * (maxLineLength - 2)}😀';
    _expectValidOutput(input, input);
  });

  test('omits an entire scalar when its pair crosses the line budget', () {
    final prefix = 'A' * (maxLineLength - 1);
    for (final scalar in [0x10000, 0x1f600, 0x10ffff]) {
      final character = String.fromCharCode(scalar);
      expect(character.length, 2);
      _expectValidOutput('$prefix${character}tail', '$prefix…');
    }
  });

  test('keeps the full prefix when a pair begins after the budget', () {
    final prefix = 'A' * maxLineLength;
    _expectValidOutput('$prefix😀', '$prefix…');
  });

  test('keeps the existing ASCII and BMP budget and extra ellipsis', () {
    for (final character in ['A', '界']) {
      _expectValidOutput(character * (maxLineLength + 1), '${character * maxLineLength}…');
    }
  });

  test('applies scalar-safe truncation independently to each line', () {
    final prefix = 'A' * (maxLineLength - 1);
    _expectValidOutput('$prefix😀\nready\n${'界' * (maxLineLength + 1)}', '$prefix…\nready\n${'界' * maxLineLength}…');
  });

  test('the boundary is measured after existing ANSI stripping', () {
    final prefix = 'A' * (maxLineLength - 1);
    _expectValidOutput('\x1b[31m$prefix😀\x1b[0m', '$prefix…');
  });

  test('nested diagnostic string values keep complete scalars', () {
    final prefix = 'A' * (maxLineLength - 1);
    final output = redactJson({
      'error': '$prefix😀',
      'nested': [
        {'note': '$prefix😀'},
        7,
        true,
      ],
    });
    expect(output, {
      'error': '$prefix…',
      'nested': [
        {'note': '$prefix…'},
        7,
        true,
      ],
    });
    expect(jsonDecode(utf8.decode(utf8.encode(jsonEncode(output)))), output);
  });
}
