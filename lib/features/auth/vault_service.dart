import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

enum VaultStoreStatus { uninitialized, ready, corrupted }

enum VaultUnlockResult { success, invalid, uninitialized, corrupted }

class VaultException implements Exception {
  const VaultException(this.code);
  final String code;

  @override
  String toString() => 'VaultException($code)';
}

class VaultSnapshot {
  const VaultSnapshot({
    required this.storeStatus,
    required this.displayName,
    required this.autoLockSeconds,
    required this.locked,
    required this.sessionId,
    required this.role,
  });

  final VaultStoreStatus storeStatus;
  final String displayName;
  final int autoLockSeconds;
  final bool locked;
  final String? sessionId;
  final String? role;

  factory VaultSnapshot.fromMap(Map<Object?, Object?> map) {
    final rawStatus = map['status'] as String?;
    final storeStatus = switch (rawStatus) {
      'uninitialized' => VaultStoreStatus.uninitialized,
      'ready' => VaultStoreStatus.ready,
      _ => VaultStoreStatus.corrupted,
    };
    return VaultSnapshot(
      storeStatus: storeStatus,
      displayName: (map['displayName'] as String?) ?? '',
      autoLockSeconds: (map['autoLockSeconds'] as num?)?.toInt() ?? 0,
      locked: (map['locked'] as bool?) ?? true,
      sessionId: map['sessionId'] as String?,
      role: map['role'] as String?,
    );
  }
}

class VaultUnlockResponse {
  const VaultUnlockResponse(this.outcome, this.snapshot);
  final VaultUnlockResult outcome;
  final VaultSnapshot snapshot;
}

class VaultItem {
  const VaultItem({
    required this.id,
    required this.name,
    required this.ext,
    required this.mime,
    required this.size,
    required this.durationMs,
    required this.width,
    required this.height,
    required this.subtitleCount,
    required this.hasThumbnail,
    required this.createdAt,
    this.status = 'COMMITTED',
    this.canDeleteOriginal = false,
    this.sourceDeleteState = 'KEPT',
    this.sourceIndexState = 'NOT_APPLICABLE',
  });

  final String id;
  final String name;
  final String ext;
  final String mime;
  final int size;
  final int durationMs;
  final int width;
  final int height;
  final int subtitleCount;
  final bool hasThumbnail;
  final int createdAt;
  final String status;
  final bool canDeleteOriginal;
  final String sourceDeleteState;
  final String sourceIndexState;

  String get sourceStatusLabel => switch (sourceDeleteState) {
    'DELETED' => sourceIndexState == 'SYNCED' ? '原片已删除（索引已同步）' : '原片已删除',
    'UNKNOWN' => '删除结果待核对',
    'NOT_SUPPORTED' => '仅复制（来源不支持删原片）',
    _ => '原片已保留',
  };

  String get details => [
    if (ext.isNotEmpty && ext.length <= 6) ext.toUpperCase(),
    if (size > 0)
      size >= 1 << 30
          ? '${(size / (1 << 30)).toStringAsFixed(2)} GB'
          : '${(size / (1 << 20)).toStringAsFixed(1)} MB',
    if (subtitleCount > 0) '$subtitleCount 条字幕',
    sourceStatusLabel,
  ].join('   ·   ');

  VaultItem copyWith({
    String? status,
    bool? canDeleteOriginal,
    String? sourceDeleteState,
    String? sourceIndexState,
  }) => VaultItem(
    id: id,
    name: name,
    ext: ext,
    mime: mime,
    size: size,
    durationMs: durationMs,
    width: width,
    height: height,
    subtitleCount: subtitleCount,
    hasThumbnail: hasThumbnail,
    createdAt: createdAt,
    status: status ?? this.status,
    canDeleteOriginal: canDeleteOriginal ?? this.canDeleteOriginal,
    sourceDeleteState: sourceDeleteState ?? this.sourceDeleteState,
    sourceIndexState: sourceIndexState ?? this.sourceIndexState,
  );

  factory VaultItem.fromMap(Map<Object?, Object?> map) => VaultItem(
    id: (map['id'] as String?) ?? '',
    name: (map['name'] as String?) ?? '私密视频',
    ext: (map['ext'] as String?) ?? '',
    mime: (map['mime'] as String?) ?? 'application/octet-stream',
    size: (map['size'] as num?)?.toInt() ?? 0,
    durationMs: (map['durationMs'] as num?)?.toInt() ?? 0,
    width: (map['width'] as num?)?.toInt() ?? 0,
    height: (map['height'] as num?)?.toInt() ?? 0,
    subtitleCount: (map['subtitleCount'] as num?)?.toInt() ?? 0,
    hasThumbnail: (map['hasThumbnail'] as bool?) ?? false,
    createdAt: (map['createdAt'] as num?)?.toInt() ?? 0,
    status: (map['status'] as String?) ?? 'COMMITTED',
    canDeleteOriginal: (map['canDeleteOriginal'] as bool?) ?? false,
    sourceDeleteState: (map['sourceDeleteState'] as String?) ?? 'KEPT',
    sourceIndexState: (map['sourceIndexState'] as String?) ?? 'NOT_APPLICABLE',
  );
}

class VaultHealthReport {
  const VaultHealthReport({
    required this.healthyCount,
    required this.rebuiltCount,
    required this.missingCount,
    required this.corruptedCount,
    required this.tempCleanedCount,
    required this.pendingDeleteCount,
  });

  final int healthyCount;
  final int rebuiltCount;
  final int missingCount;
  final int corruptedCount;
  final int tempCleanedCount;
  final int pendingDeleteCount;

  factory VaultHealthReport.fromMap(Map<Object?, Object?> map) =>
      VaultHealthReport(
        healthyCount: (map['healthyCount'] as num?)?.toInt() ?? 0,
        rebuiltCount: (map['rebuiltCount'] as num?)?.toInt() ?? 0,
        missingCount: (map['missingCount'] as num?)?.toInt() ?? 0,
        corruptedCount: (map['corruptedCount'] as num?)?.toInt() ?? 0,
        tempCleanedCount: (map['tempCleanedCount'] as num?)?.toInt() ?? 0,
        pendingDeleteCount: (map['pendingDeleteCount'] as num?)?.toInt() ?? 0,
      );
}

class VaultDeleteOutcome {
  const VaultDeleteOutcome({
    required this.itemId,
    required this.requestId,
    required this.deleteStatus,
    required this.indexStatus,
    required this.reason,
  });

  final String itemId;
  final String? requestId;
  final String deleteStatus;
  final String indexStatus;
  final String reason;

  factory VaultDeleteOutcome.fromMap(Map<Object?, Object?> map) =>
      VaultDeleteOutcome(
        itemId: (map['itemId'] as String?) ?? '',
        requestId: map['requestId'] as String?,
        deleteStatus: (map['deleteStatus'] as String?) ?? 'UNKNOWN',
        indexStatus: (map['indexStatus'] as String?) ?? 'NOT_APPLICABLE',
        reason: (map['reason'] as String?) ?? '',
      );
}

class VaultSubtitleRef {
  const VaultSubtitleRef({
    required this.uri,
    required this.name,
    required this.format,
    this.language,
  });

  final String uri;
  final String name;
  final String format;
  final String? language;

  Map<String, Object?> toMedia3Map() => {
    'uri': uri,
    'name': name,
    'format': format,
    'language': language,
  };

  factory VaultSubtitleRef.fromMap(Map<Object?, Object?> map, String key) =>
      VaultSubtitleRef(
        uri: (map[key] as String?) ?? '',
        name: (map['name'] as String?) ?? '字幕',
        format: (map['format'] as String?) ?? 'srt',
        language: map['language'] as String?,
      );
}

class VaultPlaybackGrant {
  const VaultPlaybackGrant({
    required this.itemId,
    required this.streamId,
    required this.media3Uri,
    required this.media3Subtitles,
    required this.mpvUrl,
    required this.mpvToken,
    required this.mpvSubtitles,
    required this.name,
    required this.ext,
    required this.mime,
    required this.size,
    required this.durationMs,
  });

  final String itemId;
  final String streamId;
  final String media3Uri;
  final List<VaultSubtitleRef> media3Subtitles;
  final String mpvUrl;
  final String mpvToken;
  final List<VaultSubtitleRef> mpvSubtitles;
  final String name;
  final String ext;
  final String mime;
  final int size;
  final int durationMs;

  factory VaultPlaybackGrant.fromMap(Map<Object?, Object?> map) {
    final rawM3Subs = (map['media3Subtitles'] as List<Object?>?) ?? const [];
    final rawMpvSubs = (map['mpvSubtitles'] as List<Object?>?) ?? const [];
    return VaultPlaybackGrant(
      itemId: (map['itemId'] as String?) ?? '',
      streamId: (map['streamId'] as String?) ?? '',
      media3Uri: (map['media3Uri'] as String?) ?? '',
      media3Subtitles: [
        for (final row in rawM3Subs)
          if (row is Map<Object?, Object?>)
            VaultSubtitleRef.fromMap(row, 'uri'),
      ],
      mpvUrl: (map['mpvUrl'] as String?) ?? '',
      mpvToken: (map['mpvToken'] as String?) ?? '',
      mpvSubtitles: [
        for (final row in rawMpvSubs)
          if (row is Map<Object?, Object?>)
            VaultSubtitleRef.fromMap(row, 'url'),
      ],
      name: (map['name'] as String?) ?? '私密视频',
      ext: (map['ext'] as String?) ?? '',
      mime: (map['mime'] as String?) ?? 'application/octet-stream',
      size: (map['size'] as num?)?.toInt() ?? 0,
      durationMs: (map['durationMs'] as num?)?.toInt() ?? 0,
    );
  }
}

class VaultExportResult {
  const VaultExportResult({
    required this.exportedSize,
    required this.readbackVerified,
  });

  final int exportedSize;
  final bool readbackVerified;

  factory VaultExportResult.fromMap(Map<Object?, Object?> map) =>
      VaultExportResult(
        exportedSize: (map['exportedSize'] as num?)?.toInt() ?? 0,
        readbackVerified: (map['readbackVerified'] as bool?) ?? false,
      );
}

class PickerRecovery {
  const PickerRecovery({required this.requestId, required this.canResume});

  final String requestId;
  final bool canResume;
}

class ShareImportSummary {
  const ShareImportSummary({
    required this.imported,
    required this.skipped,
    required this.failed,
  });

  final int imported;
  final int skipped;
  final int failed;

  factory ShareImportSummary.fromMap(Map<Object?, Object?> map) =>
      ShareImportSummary(
        imported: (map['imported'] as num?)?.toInt() ?? 0,
        skipped: (map['skipped'] as num?)?.toInt() ?? 0,
        failed: (map['failed'] as num?)?.toInt() ?? 0,
      );
}

abstract class VaultService {
  void setOnNativeScreenLocked(void Function()? handler);
  void setOnDeleteConfirmation(
    void Function(String sessionId, bool visible)? handler,
  );
  void setOnPendingShares(void Function(int count)? handler);
  Future<VaultSnapshot> status();
  Future<VaultSnapshot> setup({
    required String displayName,
    required String password,
  });
  Future<VaultUnlockResponse> unlock(String password);
  Future<VaultSnapshot> changePassword({
    required String sessionId,
    required String currentPassword,
    required String newPassword,
  });
  Future<VaultSnapshot> setAutoLockSeconds({
    required String sessionId,
    required int seconds,
  });
  Future<VaultSnapshot> lock();
  Future<bool> verifySession(String sessionId);

  Future<List<VaultItem>> listItems(String sessionId);
  Future<PickerRecovery?> pickerRecovery(String sessionId);
  Future<bool> resolvePickerRecovery({
    required String sessionId,
    required String requestId,
    required bool resume,
  });
  Future<Uint8List?> readThumbnail({
    required String sessionId,
    required String itemId,
  });
  Future<VaultItem?> importPickCopyOnly({
    required String sessionId,
    bool all = false,
  });
  Future<VaultPlaybackGrant> createPlaybackGrant({
    required String sessionId,
    required String itemId,
  });
  Future<void> closePlaybackGrant(String streamId);
  Future<VaultExportResult?> exportPickDecrypted({
    required String sessionId,
    required String itemId,
  });
  Future<VaultHealthReport> runHealthCheckAndRebuild(String sessionId);
  Future<VaultDeleteOutcome> deleteOriginalVerified({
    required String sessionId,
    required String itemId,
  });
  Future<List<VaultDeleteOutcome>> reconcilePendingDeleteRequests(
    String sessionId,
  );
  Future<VaultSnapshot> configureDecoyPassword({
    required String sessionId,
    required String realPassword,
    required String decoyPassword,
  });
  Future<VaultSnapshot> disableDecoySpace({
    required String sessionId,
    required String realPassword,
  });
  Future<int> pendingShareCount();
  Future<void> dismissPendingShares();
  Future<ShareImportSummary> importPendingShares(String sessionId);
  Future<String?> readDebugCrash({bool manual = false});
  Future<void> debugBreadcrumb(String tag);
}

class MethodChannelVaultService implements VaultService {
  static const _channel = MethodChannel('vp/vault');
  static const _events = MethodChannel('vp/vault_events');
  void Function()? _onScreenLocked;
  void Function(String sessionId, bool visible)? _onDeleteConfirmation;
  void Function(int count)? _onPendingShares;

  void _ensureEventHandler() {
    if (_onScreenLocked == null &&
        _onDeleteConfirmation == null &&
        _onPendingShares == null) {
      _events.setMethodCallHandler(null);
      return;
    }
    _events.setMethodCallHandler((call) async {
      if (call.method == 'screen_locked') _onScreenLocked?.call();
      if (call.method == 'delete_confirmation') {
        final args = call.arguments as Map;
        _onDeleteConfirmation?.call(
          args['sessionId'] as String,
          args['visible'] == true,
        );
      }
      if (call.method == 'pending_share') {
        final count = (call.arguments as num?)?.toInt() ?? 0;
        _onPendingShares?.call(count);
      }
    });
  }

  @override
  void setOnNativeScreenLocked(void Function()? handler) {
    _onScreenLocked = handler;
    _ensureEventHandler();
  }

  @override
  void setOnDeleteConfirmation(
    void Function(String sessionId, bool visible)? handler,
  ) {
    _onDeleteConfirmation = handler;
    _ensureEventHandler();
  }

  @override
  void setOnPendingShares(void Function(int count)? handler) {
    _onPendingShares = handler;
    _ensureEventHandler();
  }

  Future<T> _call<T>(String method, [Object? args]) async {
    try {
      return await _channel.invokeMethod<T>(method, args) as T;
    } on PlatformException catch (e) {
      throw VaultException(e.code);
    }
  }

  Future<T?> _callNullable<T>(String method, [Object? args]) async {
    try {
      return await _channel.invokeMethod<T>(method, args);
    } on PlatformException catch (e) {
      throw VaultException(e.code);
    }
  }

  @override
  Future<VaultSnapshot> status() async {
    final map = await _call<Map<Object?, Object?>>('status');
    return VaultSnapshot.fromMap(map);
  }

  @override
  Future<VaultSnapshot> setup({
    required String displayName,
    required String password,
  }) async {
    final map = await _call<Map<Object?, Object?>>('setup', {
      'displayName': displayName,
      'password': password,
    });
    return VaultSnapshot.fromMap(map);
  }

  @override
  Future<VaultUnlockResponse> unlock(String password) async {
    final map = await _call<Map<Object?, Object?>>('unlock', {
      'password': password,
    });
    final outcome = switch (map['outcome'] as String?) {
      'success' => VaultUnlockResult.success,
      'invalid' => VaultUnlockResult.invalid,
      'uninitialized' => VaultUnlockResult.uninitialized,
      _ => VaultUnlockResult.corrupted,
    };
    final snapshot = VaultSnapshot.fromMap(
      map['snapshot'] as Map<Object?, Object?>,
    );
    return VaultUnlockResponse(outcome, snapshot);
  }

  @override
  Future<VaultSnapshot> changePassword({
    required String sessionId,
    required String currentPassword,
    required String newPassword,
  }) async {
    final map = await _call<Map<Object?, Object?>>('changePassword', {
      'sessionId': sessionId,
      'currentPassword': currentPassword,
      'newPassword': newPassword,
    });
    return VaultSnapshot.fromMap(map);
  }

  @override
  Future<VaultSnapshot> setAutoLockSeconds({
    required String sessionId,
    required int seconds,
  }) async {
    final map = await _call<Map<Object?, Object?>>('setAutoLockSeconds', {
      'sessionId': sessionId,
      'seconds': seconds,
    });
    return VaultSnapshot.fromMap(map);
  }

  @override
  Future<VaultSnapshot> lock() async {
    final map = await _call<Map<Object?, Object?>>('lock');
    return VaultSnapshot.fromMap(map);
  }

  @override
  Future<bool> verifySession(String sessionId) async {
    return _call<bool>('verifySession', {'sessionId': sessionId});
  }

  @override
  Future<List<VaultItem>> listItems(String sessionId) async {
    final rows = await _call<List<Object?>>('listItems', {
      'sessionId': sessionId,
    });
    return [
      for (final row in rows)
        if (row is Map<Object?, Object?>) VaultItem.fromMap(row),
    ];
  }

  @override
  Future<Uint8List?> readThumbnail({
    required String sessionId,
    required String itemId,
  }) async {
    return _callNullable<Uint8List>('readThumbnail', {
      'sessionId': sessionId,
      'itemId': itemId,
    });
  }

  @override
  Future<PickerRecovery?> pickerRecovery(String sessionId) async {
    final map = await _callNullable<Map<Object?, Object?>>('pickerRecovery', {
      'sessionId': sessionId,
    });
    if (map == null) return null;
    return PickerRecovery(
      requestId: map['requestId'] as String,
      canResume: map['canResume'] == true,
    );
  }

  @override
  Future<bool> resolvePickerRecovery({
    required String sessionId,
    required String requestId,
    required bool resume,
  }) => _call<bool>('resolvePickerRecovery', {
    'sessionId': sessionId,
    'requestId': requestId,
    'resume': resume,
  });

  @override
  Future<VaultItem?> importPickCopyOnly({
    required String sessionId,
    bool all = false,
  }) async {
    final map = await _callNullable<Map<Object?, Object?>>(
      'importPickCopyOnly',
      {'sessionId': sessionId, 'all': all},
    );
    return map == null ? null : VaultItem.fromMap(map);
  }

  @override
  Future<VaultPlaybackGrant> createPlaybackGrant({
    required String sessionId,
    required String itemId,
  }) async {
    final map = await _call<Map<Object?, Object?>>('createPlaybackGrant', {
      'sessionId': sessionId,
      'itemId': itemId,
    });
    return VaultPlaybackGrant.fromMap(map);
  }

  @override
  Future<void> closePlaybackGrant(String streamId) async {
    await _callNullable<void>('closePlaybackGrant', {'streamId': streamId});
  }

  @override
  Future<VaultExportResult?> exportPickDecrypted({
    required String sessionId,
    required String itemId,
  }) async {
    final map = await _callNullable<Map<Object?, Object?>>(
      'exportPickDecrypted',
      {'sessionId': sessionId, 'itemId': itemId},
    );
    return map == null ? null : VaultExportResult.fromMap(map);
  }

  @override
  Future<VaultHealthReport> runHealthCheckAndRebuild(String sessionId) async {
    final map = await _call<Map<Object?, Object?>>('runHealthCheckAndRebuild', {
      'sessionId': sessionId,
    });
    return VaultHealthReport.fromMap(map);
  }

  @override
  Future<VaultDeleteOutcome> deleteOriginalVerified({
    required String sessionId,
    required String itemId,
  }) async {
    final map = await _call<Map<Object?, Object?>>('deleteOriginalVerified', {
      'sessionId': sessionId,
      'itemId': itemId,
    });
    return VaultDeleteOutcome.fromMap(map);
  }

  @override
  Future<List<VaultDeleteOutcome>> reconcilePendingDeleteRequests(
    String sessionId,
  ) async {
    final rows = await _call<List<Object?>>('reconcilePendingDeleteRequests', {
      'sessionId': sessionId,
    });
    return [
      for (final row in rows)
        if (row is Map<Object?, Object?>) VaultDeleteOutcome.fromMap(row),
    ];
  }

  @override
  Future<VaultSnapshot> configureDecoyPassword({
    required String sessionId,
    required String realPassword,
    required String decoyPassword,
  }) async {
    final map = await _call<Map<Object?, Object?>>('configureDecoyPassword', {
      'sessionId': sessionId,
      'realPassword': realPassword,
      'decoyPassword': decoyPassword,
    });
    return VaultSnapshot.fromMap(map);
  }

  @override
  Future<VaultSnapshot> disableDecoySpace({
    required String sessionId,
    required String realPassword,
  }) async {
    final map = await _call<Map<Object?, Object?>>('disableDecoySpace', {
      'sessionId': sessionId,
      'realPassword': realPassword,
    });
    return VaultSnapshot.fromMap(map);
  }

  @override
  Future<int> pendingShareCount() async {
    return (await _callNullable<int>('pendingShareCount')) ?? 0;
  }

  @override
  Future<void> dismissPendingShares() async {
    await _callNullable<void>('dismissPendingShares');
  }

  @override
  Future<ShareImportSummary> importPendingShares(String sessionId) async {
    final map = await _call<Map<Object?, Object?>>('importPendingShares', {
      'sessionId': sessionId,
    });
    return ShareImportSummary.fromMap(map);
  }

  @override
  Future<String?> readDebugCrash({bool manual = false}) async {
    return _callNullable<String>('readDebugCrash', {'manual': manual});
  }

  @override
  Future<void> debugBreadcrumb(String tag) async {
    await _callNullable<void>('debugBreadcrumb', {'tag': tag});
  }
}

final vaultServiceProvider = Provider<VaultService>(
  (_) => MethodChannelVaultService(),
);
