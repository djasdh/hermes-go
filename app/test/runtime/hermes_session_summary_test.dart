import 'package:flutter_test/flutter_test.dart';
import 'package:hermes_go/runtime/hermes_control_models.dart';

void main() {
  group('HermesSessionSummary.fromMap', () {
    test('parses canonical session.list rows', () {
      final summary = HermesSessionSummary.fromMap({
        'id': 'row-1',
        'session_id': 'sess-1',
        'resolved_id': 'sess-root',
        'root_title': 'Root Session',
        'title': '  Fix build  ',
        'preview': '  latest   reply\n here ',
        'source': 'gui',
        'model': 'anthropic/claude-sonnet',
        'cwd': '/repo',
        'git_branch': 'main',
        'started_at': 1700000000,
        'last_active_at': 1700000100,
        'message_count': 12,
        'running': true,
        'pinned': true,
      });

      expect(summary.id, 'row-1');
      expect(summary.sessionId, 'sess-1');
      expect(summary.resolvedId, 'sess-root');
      expect(summary.rootTitle, 'Root Session');
      expect(summary.title, 'Fix build');
      expect(summary.preview, 'latest   reply\n here');
      expect(summary.source, 'gui');
      expect(summary.model, 'anthropic/claude-sonnet');
      expect(summary.cwd, '/repo');
      expect(summary.gitBranch, 'main');
      expect(summary.startedAt, 1700000000);
      expect(summary.lastActiveAt, 1700000100);
      expect(summary.messageCount, 12);
      expect(summary.running, isTrue);
      expect(summary.pinned, isTrue);
      expect(summary.targetId, 'row-1');
    });

    test('accepts numeric string counts, timestamps and truthy flags', () {
      final summary = HermesSessionSummary.fromMap({
        'id': ' row-2 ',
        'title': 'Stringly typed',
        'started_at': '1700000000.5',
        'last_active_at': '1700000200.25',
        'message_count': ' 7 ',
        'running': 'true',
        'pinned': 'TRUE',
      });

      expect(summary.id, 'row-2');
      expect(summary.sessionId, 'row-2');
      expect(summary.startedAt, 1700000000.5);
      expect(summary.lastActiveAt, 1700000200.25);
      expect(summary.messageCount, 7);
      expect(summary.running, isTrue);
      expect(summary.pinned, isTrue);
    });

    test('falls back to legacy session_id and lineage root fields', () {
      final summary = HermesSessionSummary.fromMap({
        'session_id': 'legacy-sess',
        '_lineage_root_id': 'root-lineage',
        'message_count': '7',
        'last_active': 1700000200,
        'running': true,
        'pinned': false,
      });

      expect(summary.id, 'legacy-sess');
      expect(summary.sessionId, 'legacy-sess');
      expect(summary.targetId, 'legacy-sess');
      expect(summary.resolvedId, 'root-lineage');
      expect(summary.messageCount, 7);
      expect(summary.lastActiveAt, 1700000200);
      expect(summary.running, isTrue);
      expect(summary.pinned, isFalse);
    });

    test('prefers canonical fields over legacy fallbacks', () {
      final summary = HermesSessionSummary.fromMap({
        'id': 'row-1',
        'session_id': 'sess-1',
        'resolved_id': 'resolved-1',
        '_lineage_root_id': 'legacy-root',
        'last_active_at': 1700000300,
        'last_active': 1700000100,
      });

      expect(summary.id, 'row-1');
      expect(summary.sessionId, 'sess-1');
      expect(summary.resolvedId, 'resolved-1');
      expect(summary.lastActiveAt, 1700000300);
    });

    test('empty and malformed fields are safe', () {
      final empty = HermesSessionSummary.fromMap(const {});

      expect(empty.id, '');
      expect(empty.sessionId, '');
      expect(empty.targetId, '');
      expect(empty.resolvedId, isNull);
      expect(empty.rootTitle, isNull);
      expect(empty.title, '');
      expect(empty.preview, '');
      expect(empty.source, '');
      expect(empty.model, isNull);
      expect(empty.cwd, isNull);
      expect(empty.gitBranch, isNull);
      expect(empty.startedAt, isNull);
      expect(empty.lastActiveAt, isNull);
      expect(empty.messageCount, 0);
      expect(empty.running, isFalse);
      expect(empty.pinned, isFalse);

      final clamped = HermesSessionSummary.fromMap({
        'id': 'x',
        'title': null,
        'preview': 42,
        'source': '   ',
        'model': '   ',
        'message_count': -5,
        'running': false,
        'pinned': 'false',
      });

      expect(clamped.sessionId, 'x');
      expect(clamped.title, '');
      expect(clamped.preview, '');
      expect(clamped.source, '');
      expect(clamped.model, isNull);
      expect(clamped.messageCount, 0);
      expect(clamped.running, isFalse);
      expect(clamped.pinned, isFalse);
    });
  });

  group('display helpers', () {
    test('displayTitle prefers title, then preview, then fallback', () {
      const withTitle = HermesSessionSummary(
        id: 'a',
        sessionId: 'a',
        title: '  Build fix ',
        preview: 'preview text',
      );
      expect(withTitle.displayTitle, 'Build fix');

      const untitled = HermesSessionSummary(
        id: 'b',
        sessionId: 'b',
        title: 'Untitled',
        preview: '  hello\n\n   world  ',
      );
      expect(untitled.displayTitle, 'hello world');

      const upperUntitled = HermesSessionSummary(
        id: 'e',
        sessionId: 'e',
        title: 'UNTITLED',
        preview: 'fallback preview',
      );
      expect(upperUntitled.displayTitle, 'fallback preview');

      const untitledNoPreview = HermesSessionSummary(id: 'c', sessionId: 'c', title: 'untitled');
      expect(untitledNoPreview.displayTitle, '未命名会话');

      const empty = HermesSessionSummary(id: 'd', sessionId: 'd');
      expect(empty.displayTitle, '未命名会话');
    });

    test('displayPreview only shows normalized preview when title is meaningful and differs', () {
      const withTitle = HermesSessionSummary(
        id: 'a',
        sessionId: 'a',
        title: 'Build fix',
        preview: '  latest   reply\nhere ',
      );
      expect(withTitle.displayPreview, 'latest reply here');

      const duplicate = HermesSessionSummary(
        id: 'b',
        sessionId: 'b',
        title: 'Build fix',
        preview: '  Build fix  ',
      );
      expect(duplicate.displayPreview, isNull);

      const untitled = HermesSessionSummary(
        id: 'c',
        sessionId: 'c',
        title: 'Untitled',
        preview: 'preview text',
      );
      expect(untitled.displayPreview, isNull);

      const noTitle = HermesSessionSummary(id: 'd', sessionId: 'd', preview: 'preview text');
      expect(noTitle.displayPreview, isNull);

      const blankPreview = HermesSessionSummary(id: 'e', sessionId: 'e', title: 'Title', preview: '  \n\t ');
      expect(blankPreview.displayPreview, isNull);
    });

    test('sourceLabel maps known sources and passes through unknown sources', () {
      const expected = {
        'gui': 'App',
        'desktop': '桌面',
        'cli': 'CLI',
        'local': '本机',
        'telegram': 'Telegram',
        'discord': 'Discord',
        'slack': 'Slack',
        'whatsapp': 'WhatsApp',
        'cron': '定时任务',
        'api': 'API',
      };

      expected.forEach((source, label) {
        final summary = HermesSessionSummary(id: 'id', sessionId: 'id', source: source);
        expect(summary.sourceLabel, label, reason: source);
      });

      expect(
        const HermesSessionSummary(id: 'id', sessionId: 'id', source: ' webhook ').sourceLabel,
        'webhook',
      );
      expect(const HermesSessionSummary(id: 'id', sessionId: 'id').sourceLabel, '');
    });

    test('lastActiveDateTime converts seconds and milliseconds', () {
      final seconds = HermesSessionSummary.fromMap({'id': 'a', 'last_active_at': 1700000000});
      expect(seconds.lastActiveDateTime, DateTime.fromMillisecondsSinceEpoch(1700000000000));

      final millis = HermesSessionSummary.fromMap({'id': 'b', 'last_active_at': 1700000000123});
      expect(millis.lastActiveDateTime, DateTime.fromMillisecondsSinceEpoch(1700000000123));
    });

    test('lastActiveDateTime falls back to startedAt and returns null when absent', () {
      final fallback = HermesSessionSummary.fromMap({'id': 'a', 'started_at': 1700000000});
      expect(fallback.lastActiveDateTime, DateTime.fromMillisecondsSinceEpoch(1700000000000));

      final preferred = HermesSessionSummary.fromMap({
        'id': 'b',
        'started_at': 1700000000,
        'last_active': 1700000500,
      });
      expect(preferred.lastActiveDateTime, DateTime.fromMillisecondsSinceEpoch(1700000500000));

      final absent = HermesSessionSummary.fromMap({'id': 'c'});
      expect(absent.lastActiveDateTime, isNull);

      final zero = HermesSessionSummary.fromMap({
        'id': 'd',
        'last_active_at': 0,
        'started_at': 1700000000,
      });
      expect(zero.lastActiveDateTime, isNull);

      const negative = HermesSessionSummary(id: 'e', sessionId: 'e', startedAt: -1);
      expect(negative.lastActiveDateTime, isNull);
    });
  });

  group('matchesQuery', () {
    final summary = HermesSessionSummary.fromMap({
      'id': 'row-42',
      'session_id': 'sess-abc',
      'resolved_id': 'root-xyz',
      'root_title': 'Root Origin',
      'title': 'Fix Build Pipeline',
      'preview': 'Discussed caching layers',
      'source': 'telegram',
      'model': 'claude-sonnet',
      'cwd': '/Users/dev/project',
      'git_branch': 'feature/cache',
    });

    test('empty or whitespace-only query matches everything', () {
      expect(summary.matchesQuery(''), isTrue);
      expect(summary.matchesQuery('   '), isTrue);
      expect(const HermesSessionSummary(id: 'id-1', sessionId: 'id-1').matchesQuery(''), isTrue);
    });

    test('matches every searchable field case-insensitively', () {
      expect(summary.matchesQuery('BUILD'), isTrue);
      expect(summary.matchesQuery('build pipeline'), isTrue);
      expect(summary.matchesQuery('  CACHING  '), isTrue);
      expect(summary.matchesQuery('ROW-42'), isTrue);
      expect(summary.matchesQuery('SESS-ABC'), isTrue);
      expect(summary.matchesQuery('root-xyz'), isTrue);
      expect(summary.matchesQuery('origin'), isTrue);
      expect(summary.matchesQuery('TELEGRAM'), isTrue);
      expect(summary.matchesQuery('claude-SONNET'), isTrue);
      expect(summary.matchesQuery('/users/dev'), isTrue);
      expect(summary.matchesQuery('feature/cache'), isTrue);
    });

    test('matches mapped source labels and rejects non-matches', () {
      final guiSummary = HermesSessionSummary.fromMap({
        'id': 'row-7',
        'title': 'Daily notes',
        'source': 'gui',
      });

      expect(guiSummary.matchesQuery('app'), isTrue);
      expect(summary.matchesQuery('app'), isFalse);

      const localSummary = HermesSessionSummary(id: 'row-8', sessionId: 'row-8', source: 'local');
      expect(localSummary.matchesQuery('本机'), isTrue);
      expect(localSummary.matchesQuery('local'), isTrue);
      expect(guiSummary.matchesQuery('本机'), isFalse);
      expect(summary.matchesQuery('nonexistent'), isFalse);
      expect(const HermesSessionSummary(id: 'id-1', sessionId: 'id-1').matchesQuery('null'), isFalse);
    });
  });

  group('matchesPickerQuery', () {
    test('matches title substrings case-insensitively and id fields', () {
      final summary = HermesSessionSummary.fromMap({
        'id': 'row-alpha',
        'session_id': 'sess-beta',
        'resolved_id': 'resolved-gamma',
        'root_title': 'Root Delta',
        'title': 'Fix Build Pipeline',
        'preview': 'Discussed caching layers',
        'source': 'telegram',
        'model': 'claude-sonnet',
        'cwd': '/Users/dev/project',
        'git_branch': 'feature/cache',
      });

      expect(summary.matchesPickerQuery(''), isTrue);
      expect(summary.matchesPickerQuery('   '), isTrue);
      expect(summary.matchesPickerQuery('build'), isTrue);
      expect(summary.matchesPickerQuery('BUILD PIPELINE'), isTrue);
      expect(summary.matchesPickerQuery('ROW-ALPHA'), isTrue);
      expect(summary.matchesPickerQuery('sess-beta'), isTrue);
      expect(summary.matchesPickerQuery('RESOLVED-GAMMA'), isTrue);
      expect(summary.matchesPickerQuery('root delta'), isTrue);
    });

    test('matches punctuation-compacted titles', () {
      const abc = HermesSessionSummary(id: 'row-1', sessionId: 'row-1', title: 'abc');
      expect(abc.matchesPickerQuery('ab-c'), isTrue);
      expect(abc.matchesPickerQuery('A_B'), isTrue);
      expect(abc.matchesPickerQuery('a b'), isTrue);
      expect(abc.matchesPickerQuery('a.b'), isTrue);

      const punctuated = HermesSessionSummary(
        id: 'row-2',
        sessionId: 'row-2',
        title: 'Fix_Build.Pipeline-Now',
      );
      expect(punctuated.matchesPickerQuery('fixbuild'), isTrue);
      expect(punctuated.matchesPickerQuery('build-pipeline'), isTrue);
    });

    test('does not match preview, source, model, cwd or git_branch', () {
      final summary = HermesSessionSummary.fromMap({
        'id': 'row-9',
        'session_id': 'sess-9',
        'resolved_id': 'root-9',
        'title': 'Neutral Title',
        'preview': 'hidden previewword',
        'source': 'telegram',
        'model': 'claude-sonnet',
        'cwd': '/Users/dev/secretproj',
        'git_branch': 'feature/secretbranch',
      });

      expect(summary.matchesPickerQuery('previewword'), isFalse);
      expect(summary.matchesPickerQuery('telegram'), isFalse);
      expect(summary.matchesPickerQuery('claude'), isFalse);
      expect(summary.matchesPickerQuery('/Users/dev'), isFalse);
      expect(summary.matchesPickerQuery('secretproj'), isFalse);
      expect(summary.matchesPickerQuery('secretbranch'), isFalse);
    });
  });

  group('copyWith', () {
    const original = HermesSessionSummary(
      id: 'row-1',
      sessionId: 'sess-1',
      resolvedId: 'root-1',
      rootTitle: 'Root',
      title: 'Old title',
      preview: 'Old preview',
      source: 'gui',
      model: 'model-a',
      cwd: '/repo',
      gitBranch: 'main',
      startedAt: 1700000000,
      lastActiveAt: 1700000100,
      messageCount: 3,
      running: false,
      pinned: false,
    );

    test('updates only requested fields and preserves the rest', () {
      final updated = original.copyWith(
        title: 'New title',
        preview: 'New preview',
        messageCount: 9,
        running: true,
        pinned: true,
      );

      expect(updated.id, 'row-1');
      expect(updated.sessionId, 'sess-1');
      expect(updated.targetId, 'row-1');
      expect(updated.resolvedId, 'root-1');
      expect(updated.rootTitle, 'Root');
      expect(updated.title, 'New title');
      expect(updated.preview, 'New preview');
      expect(updated.source, 'gui');
      expect(updated.model, 'model-a');
      expect(updated.cwd, '/repo');
      expect(updated.gitBranch, 'main');
      expect(updated.startedAt, 1700000000);
      expect(updated.lastActiveAt, 1700000100);
      expect(updated.messageCount, 9);
      expect(updated.running, isTrue);
      expect(updated.pinned, isTrue);
    });

    test('null or omitted arguments leave fields unchanged', () {
      final unchanged = original.copyWith(
        title: null,
        preview: null,
        messageCount: null,
        running: null,
        pinned: null,
      );

      expect(unchanged.id, original.id);
      expect(unchanged.sessionId, original.sessionId);
      expect(unchanged.resolvedId, original.resolvedId);
      expect(unchanged.rootTitle, original.rootTitle);
      expect(unchanged.title, original.title);
      expect(unchanged.preview, original.preview);
      expect(unchanged.source, original.source);
      expect(unchanged.model, original.model);
      expect(unchanged.cwd, original.cwd);
      expect(unchanged.gitBranch, original.gitBranch);
      expect(unchanged.startedAt, original.startedAt);
      expect(unchanged.lastActiveAt, original.lastActiveAt);
      expect(unchanged.messageCount, original.messageCount);
      expect(unchanged.running, original.running);
      expect(unchanged.pinned, original.pinned);
    });
  });
}
