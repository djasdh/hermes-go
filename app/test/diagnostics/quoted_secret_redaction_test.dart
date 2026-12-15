import 'dart:convert';

import 'package:hermes_go/diagnostics/redact.dart';
import 'package:flutter_test/flutter_test.dart';

void main() {
  const values = ['synthetic phrase, with; punctuation&tail', 'synthetic"quoted"tail', r'synthetic\path with tail'];

  for (var i = 0; i < values.length; i++) {
    test('a complete JSON password is masked and JSON remains valid ($i)', () {
      final input = jsonEncode({'password': values[i], 'attempt': 2});
      final output = redactDiagnostics(input);
      expect(jsonDecode(output), {'password': redactionMark, 'attempt': 2});
      expect(redactDiagnostics(output), output);
    });
  }

  test('a single-quoted passphrase is masked through its closing quote', () {
    const input = "passphrase='synthetic phrase, with; punctuation&tail'; attempt=2";
    expect(redactDiagnostics(input), "passphrase='$redactionMark'; attempt=2");
  });

  test('unquoted credentials, already masked headers, and plain facts keep their contract', () {
    expect(redactDiagnostics('password=ordinary-value attempt=2'), 'password=$redactionMark attempt=2');
    expect(redactDiagnostics('Authorization: Bearer synthetic-token'), 'Authorization: Bearer $redactionMark');
    expect(redactDiagnostics('Authorization: "Bearer $redactionMark"'), 'Authorization: "Bearer $redactionMark"');
    expect(redactDiagnostics('authorization: \'Basic $redactionMark\''), 'authorization: \'Basic $redactionMark\'');
    expect(redactDiagnostics('max_tokens=8192 ready=true'), 'max_tokens=8192 ready=true');
  });
}
