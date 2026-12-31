import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

class ScannedMediaItem {
  const ScannedMediaItem({
    required this.path,
    required this.name,
    required this.folder,
    required this.ext,
    required this.mime,
    required this.kind,
    required this.size,
    required this.durationMs,
    required this.segmentCount,
    required this.isBrowserDownload,
    required this.lastModifiedMs,
  });

  final String path;
  final String name;
  final String folder;
  final String ext;
  final String mime;
  final String kind;
  final int size;
  final int durationMs;
  final int segmentCount;
  final bool isBrowserDownload;
  final int lastModifiedMs;

  bool get isM3u8 => kind == 'm3u8_bundle';

  String get sizeLabel => size >= 1 << 30
      ? '${(size / (1 << 30)).toStringAsFixed(2)} GB'
      : '${(size / (1 << 20)).toStringAsFixed(1)} MB';

  Map<String, Object?> toNativeMap() => {
    'path': path,
    'name': name,
    'ext': ext,
    'mime': mime,
    'kind': kind,
    'durationMs': durationMs,
  };

  factory ScannedMediaItem.fromMap(Map<Object?, Object?> map) =>
      ScannedMediaItem(
        path: (map['path'] as String?) ?? '',
        name: (map['name'] as String?) ?? '本地视频',
        folder: (map['folder'] as String?) ?? '',
        ext: (map['ext'] as String?) ?? '',
        mime: (map['mime'] as String?) ?? 'application/octet-stream',
        kind: (map['kind'] as String?) ?? 'single_file',
        size: (map['size'] as num?)?.toInt() ?? 0,
        durationMs: (map['durationMs'] as num?)?.toInt() ?? 0,
        segmentCount: (map['segmentCount'] as num?)?.toInt() ?? 1,
        isBrowserDownload: (map['isBrowserDownload'] as bool?) ?? false,
        lastModifiedMs: (map['lastModifiedMs'] as num?)?.toInt() ?? 0,
      );
}

class BatchImportSummary {
  const BatchImportSummary({
    required this.imported,
    this.skipped = 0,
    required this.failed,
    required this.deleted,
    required this.kept,
    this.vendorShadow = 0,
  });

  final int imported;
  final int skipped;
  final int failed;
  final int deleted;
  final int kept;
  final int vendorShadow;

  factory BatchImportSummary.fromMap(Map<Object?, Object?> map) =>
      BatchImportSummary(
        imported: (map['imported'] as num?)?.toInt() ?? 0,
        skipped: (map['skipped'] as num?)?.toInt() ?? 0,
        failed: (map['failed'] as num?)?.toInt() ?? 0,
        deleted: (map['deleted'] as num?)?.toInt() ?? 0,
        kept: (map['kept'] as num?)?.toInt() ?? 0,
        vendorShadow: (map['vendorShadow'] as num?)?.toInt() ?? 0,
      );
}

class LocalScanResult {
  const LocalScanResult({required this.items, this.folders = const []});

  final List<ScannedMediaItem> items;
  final List<String> folders;
}

abstract class LocalScannerService {
  Future<bool> hasAllFilesAccess();
  Future<bool> requestAllFilesAccess();

  /// A null folder scans recursively. An empty string lists the storage root.
  Future<LocalScanResult> scanLocalVideos({
    required int requestId,
    String? folder,
  });
  Future<void> cancelScan(int requestId);
  Future<BatchImportSummary> importScannedItems({
    required String sessionId,
    required List<ScannedMediaItem> items,
    required bool deleteAfterVerify,
  });
}

class MethodChannelLocalScannerService implements LocalScannerService {
  static const _channel = MethodChannel('vp/scanner');

  @override
  Future<bool> hasAllFilesAccess() async {
    final map = await _channel.invokeMethod<Map<Object?, Object?>>(
      'permissionStatus',
    );
    return (map?['hasAllFilesAccess'] as bool?) ?? false;
  }

  @override
  Future<bool> requestAllFilesAccess() async {
    final granted = await _channel.invokeMethod<bool>('requestAllFilesAccess');
    return granted ?? false;
  }

  @override
  Future<LocalScanResult> scanLocalVideos({
    required int requestId,
    String? folder,
  }) async {
    final result = await _channel.invokeMapMethod<String, Object?>(
      'scanLocalVideos',
      {'requestId': requestId, 'folder': folder},
    );
    return LocalScanResult(
      folders: (result?['folders'] as List?)?.cast<String>() ?? const [],
      items: [
        for (final row in result?['items'] as List? ?? const [])
          if (row is Map<Object?, Object?>) ScannedMediaItem.fromMap(row),
      ],
    );
  }

  @override
  Future<void> cancelScan(int requestId) async {
    try {
      await _channel.invokeMethod<void>('cancelScan', {'requestId': requestId});
    } on MissingPluginException {
      // Android also cancels outstanding work when the Activity is destroyed.
    }
  }

  @override
  Future<BatchImportSummary> importScannedItems({
    required String sessionId,
    required List<ScannedMediaItem> items,
    required bool deleteAfterVerify,
  }) async {
    final map = await _channel.invokeMethod<Map<Object?, Object?>>(
      'importScannedItems',
      {
        'sessionId': sessionId,
        'items': [for (final item in items) item.toNativeMap()],
        'deleteAfterVerify': deleteAfterVerify,
      },
    );
    return BatchImportSummary.fromMap(map ?? const {});
  }
}

final localScannerServiceProvider = Provider<LocalScannerService>(
  (_) => MethodChannelLocalScannerService(),
);
