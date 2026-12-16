// Typed, UI-friendly projections of the Hermes Gateway control-plane RPCs
// used by the model picker, command palette and approval UI.
//
// These types intentionally stay independent of Flutter widgets; both the
// controller and widget tests can parse the raw Gateway payloads here.

class HermesModelProvider {
  const HermesModelProvider({
    required this.slug,
    required this.name,
    this.models = const [],
    this.isCurrent = false,
    this.authenticated = false,
    this.authType = '',
    this.keyEnv,
    this.warning,
    this.source,
    this.totalModels,
  });

  final String slug;
  final String name;
  final List<String> models;
  final bool isCurrent;
  final bool authenticated;
  final String authType;
  final String? keyEnv;
  final String? warning;
  final String? source;
  final int? totalModels;

  bool get supportsApiKey => authType == 'api_key' && slug.trim().isNotEmpty && slug != 'custom';

  bool get hasCredentials => authenticated || isCurrent;

  factory HermesModelProvider.fromMap(Map<Object?, Object?> map) {
    final slug = _text(map['slug']) ?? '';
    final models = <String>[];
    final rawModels = map['models'];
    if (rawModels is List) {
      for (final item in rawModels) {
        if (item is String && item.trim().isNotEmpty) models.add(item.trim());
      }
    }
    return HermesModelProvider(
      slug: slug,
      name: _text(map['name']) ?? slug,
      models: List.unmodifiable(models),
      isCurrent: map['is_current'] == true,
      authenticated: map['authenticated'] == true,
      authType: _text(map['auth_type']) ?? '',
      keyEnv: _text(map['key_env']),
      warning: _text(map['warning']),
      source: _text(map['source']),
      totalModels: map['total_models'] is num ? (map['total_models'] as num).toInt() : null,
    );
  }
}

class HermesCommandInfo {
  const HermesCommandInfo({
    required this.name,
    required this.description,
    required this.category,
    this.argumentMode,
    this.desktop,
    this.slashExec = false,
  });

  /// Canonical slash name including the leading `/`.
  final String name;

  /// Human description as returned by `commands.catalog`.
  final String description;
  final String category;
  final String? argumentMode;
  final String? desktop;
  final bool slashExec;

  /// Command name without the leading `/`.
  String get bareName => name.startsWith('/') ? name.substring(1) : name;

  bool get acceptsArgument => argumentMode != null && argumentMode!.isNotEmpty;
}

class HermesCommandCategory {
  const HermesCommandCategory({required this.name, required this.commands});

  final String name;
  final List<HermesCommandInfo> commands;
}

class HermesCommandsCatalog {
  const HermesCommandsCatalog({this.categories = const [], this.commands = const [], this.warning});

  final List<HermesCommandCategory> categories;
  final List<HermesCommandInfo> commands;
  final String? warning;

  static const empty = HermesCommandsCatalog();

  /// Parses `commands.catalog` while filtering out commands that are
  /// terminal/messaging-only or handled by dedicated mobile UI.
  factory HermesCommandsCatalog.fromMap(Map<Object?, Object?> map, {Set<String> hiddenNames = const {}}) {
    final meta = <String, Map<Object?, Object?>>{};
    final rawMeta = map['commands'];
    if (rawMeta is Map) {
      for (final entry in rawMeta.entries) {
        final key = _normalizeName(entry.key);
        if (key == null) continue;
        if (entry.value is Map) {
          meta[key] = (entry.value as Map).cast<Object?, Object?>();
        }
      }
    }

    final canonical = <String, String>{};
    final rawCanon = map['canon'];
    if (rawCanon is Map) {
      for (final entry in rawCanon.entries) {
        final from = _normalizeName(entry.key);
        final to = _normalizeName(entry.value);
        if (from != null && to != null) canonical[from] = to;
      }
    }

    final seen = <String>{};
    final categories = <HermesCommandCategory>[];
    final all = <HermesCommandInfo>[];

    void addPair(String category, Object? rawKey, Object? rawDescription) {
      final name = _normalizeName(rawKey);
      if (name == null) return;
      if (hiddenNames.contains(name)) return;
      final target = canonical[name] ?? name;
      if (hiddenNames.contains(target)) return;
      if (!seen.add(target)) return;
      final info = meta[target] ?? meta[name] ?? const <Object?, Object?>{};
      final desktop = _text(info['desktop']);
      // Commands that only exist in the terminal / messaging surface are not
      // useful (and will refuse) inside the mobile Gateway client.
      if (desktop == 'terminal' || desktop == 'messaging') return;
      final command = HermesCommandInfo(
        name: target,
        description: _description(rawDescription),
        category: category,
        argumentMode: _text(info['argument_mode']),
        desktop: desktop,
        slashExec: info['slash_exec'] == true,
      );
      all.add(command);
      final last = categories.isEmpty ? null : categories.last;
      if (last != null && last.name == category) {
        last.commands.add(command);
      } else {
        categories.add(HermesCommandCategory(name: category, commands: [command]));
      }
    }

    final rawCategories = map['categories'];
    if (rawCategories is List && rawCategories.isNotEmpty) {
      for (final rawCategory in rawCategories) {
        if (rawCategory is! Map) continue;
        final categoryName = _text(rawCategory['name']) ?? '其他';
        final pairs = rawCategory['pairs'];
        if (pairs is List) {
          for (final pair in pairs) {
            if (pair is List && pair.length >= 2) addPair(categoryName, pair[0], pair[1]);
          }
        }
      }
    } else {
      final pairs = map['pairs'];
      if (pairs is List) {
        for (final pair in pairs) {
          if (pair is List && pair.length >= 2) addPair('其他', pair[0], pair[1]);
        }
      }
    }

    return HermesCommandsCatalog(
      categories: List.unmodifiable(
        categories
            .where((category) => category.commands.isNotEmpty)
            .map(
              (category) => HermesCommandCategory(name: category.name, commands: List.unmodifiable(category.commands)),
            ),
      ),
      commands: List.unmodifiable(all),
      warning: _text(map['warning']),
    );
  }

  static String? _normalizeName(Object? raw) {
    final value = _text(raw);
    if (value == null) return null;
    final trimmed = value.trim();
    if (trimmed.isEmpty) return null;
    return trimmed.startsWith('/') ? trimmed : '/$trimmed';
  }

  static String _description(Object? raw) {
    final text = _text(raw);
    if (text == null) return '';
    return text.replaceAll(RegExp(r'\s+'), ' ').trim();
  }
}

class HermesModelConfirmation {
  const HermesModelConfirmation({
    required this.model,
    required this.providerSlug,
    required this.makeDefault,
    required this.confirmToken,
    required this.message,
    this.confirmed = false,
  });

  final String model;
  final String providerSlug;
  final bool makeDefault;
  final String confirmToken;
  final String message;

  /// True for the retry sent after the user accepted the warning.
  final bool confirmed;
}

class HermesApprovalRequest {
  const HermesApprovalRequest({
    required this.requestId,
    this.command,
    this.description,
    this.choices = const [],
    this.allowSession = false,
    this.allowPermanent = false,
    this.smartDenied = false,
    this.toolName,
    this.approvalKind,
    this.path,
    this.access,
    this.host,
    this.risk,
  });

  final String requestId;
  final String? command;
  final String? description;
  final List<String> choices;
  final bool allowSession;
  final bool allowPermanent;
  final bool smartDenied;
  final String? toolName;
  final String? approvalKind;
  final String? path;
  final String? access;
  final String? host;
  final String? risk;

  factory HermesApprovalRequest.fromMap(Map<Object?, Object?> map) {
    final command = _text(map['command']);
    final description = _text(map['description']);
    final smartDenied = map['smart_denied'] == true;
    final allowSession = map['allow_session'] == true;
    final allowPermanent = map['allow_permanent'] == true;

    final rawChoices = <String>[];
    final list = map['choices'];
    if (list is List) {
      for (final item in list) {
        if (item is String && item.trim().isNotEmpty) rawChoices.add(item.trim());
      }
    }
    final choices = rawChoices.isNotEmpty
        ? rawChoices
        : ['once', if (allowSession && !smartDenied) 'session', if (allowPermanent && !smartDenied) 'always', 'deny'];
    return HermesApprovalRequest(
      requestId: _text(map['request_id']) ?? _text(map['prompt_id']) ?? '',
      command: command == null ? null : _redactCommand(command),
      description: description == null ? null : _redactCommand(description),
      choices: choices,
      allowSession: allowSession,
      allowPermanent: allowPermanent,
      smartDenied: smartDenied,
      toolName: _text(map['tool_name']),
      approvalKind: _text(map['kind']),
      path: _text(map['path']),
      access: _text(map['access']),
      host: _text(map['host']),
      risk: _text(map['risk']),
    );
  }

  /// Mirror Hermes' approval redaction for credential-looking assignments.
  static String _redactCommand(String text) {
    var out = text.replaceAllMapped(
      RegExp(
        r'''((?:api[_-]?key|token|secret|password|passwd|authorization)\s*[=:]\s*)(?:(?:Bearer|Basic)\s+)?([^\s"'`]+)''',
        caseSensitive: false,
      ),
      (match) => '${match.group(1)}***',
    );
    out = out.replaceAllMapped(
      RegExp(r'''(\bBearer\s+)([A-Za-z0-9._~+/=-]{8,})''', caseSensitive: false),
      (match) => '${match.group(1)}***',
    );
    return out;
  }
}

String? _text(Object? value) => value is String && value.trim().isNotEmpty ? value.trim() : null;
