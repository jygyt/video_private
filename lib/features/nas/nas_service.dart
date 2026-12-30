import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../auth/vault_service.dart';

class NasException implements Exception {
  const NasException(this.code, [this.detail]);
  final String code;
  final String? detail;
}

class NasServer {
  const NasServer({
    required this.id,
    required this.name,
    required this.protocol,
    required this.baseUrl,
    this.shareName = '',
    this.domain = '',
    this.username = '',
    this.hasPassword = false,
    this.allowPlaintextNoAuth = false,
    this.trustedCertSha256,
  });

  final String id;
  final String name;
  final String protocol;
  final String baseUrl;
  final String shareName;
  final String domain;
  final String username;
  final bool hasPassword;
  final bool allowPlaintextNoAuth;
  final String? trustedCertSha256;

  String get subtitle => protocol == 'smb'
      ? 'SMB · $baseUrl / $shareName'
      : 'WebDAV · $baseUrl';

  factory NasServer.fromMap(Map<Object?, Object?> map) => NasServer(
    id: (map['id'] as String?) ?? '',
    name: (map['name'] as String?) ?? 'NAS',
    protocol: (map['protocol'] as String?) ?? 'webdav',
    baseUrl: (map['baseUrl'] as String?) ?? '',
    shareName: (map['shareName'] as String?) ?? '',
    domain: (map['domain'] as String?) ?? '',
    username: (map['username'] as String?) ?? '',
    hasPassword: (map['hasPassword'] as bool?) ?? false,
    allowPlaintextNoAuth: (map['allowPlaintextNoAuth'] as bool?) ?? false,
    trustedCertSha256: map['trustedCertSha256'] as String?,
  );
}

class NasSubtitle {
  const NasSubtitle({
    required this.path,
    required this.name,
    required this.format,
  });

  final String path;
  final String name;
  final String format;

  Map<String, Object?> toMap() => {
    'path': path,
    'name': name,
    'format': format,
  };

  factory NasSubtitle.fromMap(Map<Object?, Object?> map) => NasSubtitle(
    path: (map['path'] as String?) ?? '',
    name: (map['name'] as String?) ?? '字幕',
    format: (map['format'] as String?) ?? 'srt',
  );
}

class NasEntry {
  const NasEntry({
    required this.path,
    required this.name,
    required this.isDirectory,
    required this.size,
    required this.ext,
    required this.mime,
    this.subtitles = const [],
  });

  final String path;
  final String name;
  final bool isDirectory;
  final int size;
  final String ext;
  final String mime;
  final List<NasSubtitle> subtitles;

  String get details => [
    if (ext.isNotEmpty && ext.length <= 6) ext.toUpperCase(),
    if (size > 0)
      size >= 1 << 30
          ? '${(size / (1 << 30)).toStringAsFixed(2)} GB'
          : '${(size / (1 << 20)).toStringAsFixed(1)} MB',
    if (subtitles.isNotEmpty) '${subtitles.length} 条外挂字幕',
  ].join('   ·   ');

  factory NasEntry.fromMap(Map<Object?, Object?> map) {
    final rawSubs = (map['subtitles'] as List<Object?>?) ?? const [];
    return NasEntry(
      path: (map['path'] as String?) ?? '',
      name: (map['name'] as String?) ?? '',
      isDirectory: (map['isDirectory'] as bool?) ?? false,
      size: (map['size'] as num?)?.toInt() ?? 0,
      ext: (map['ext'] as String?) ?? '',
      mime: (map['mime'] as String?) ?? 'application/octet-stream',
      subtitles: [
        for (final row in rawSubs)
          if (row is Map<Object?, Object?>) NasSubtitle.fromMap(row),
      ],
    );
  }
}

abstract class NasService {
  Future<List<NasServer>> listServers(String sessionId);
  Future<NasServer> saveServer({
    required String sessionId,
    required NasServer server,
    String password = '',
  });
  Future<void> deleteServer({
    required String sessionId,
    required String serverId,
  });
  Future<List<NasEntry>> browse({
    required String sessionId,
    required String serverId,
    String subPath = '',
  });
  Future<VaultPlaybackGrant> createPlaybackGrant({
    required String sessionId,
    required String serverId,
    required NasEntry entry,
  });
}

class MethodChannelNasService implements NasService {
  static const _channel = MethodChannel('vp/nas');

  Future<T> _call<T>(String method, [Object? args]) async {
    try {
      return await _channel.invokeMethod<T>(method, args) as T;
    } on PlatformException catch (e) {
      throw NasException(e.code, e.message);
    }
  }

  @override
  Future<List<NasServer>> listServers(String sessionId) async {
    final rows = await _call<List<Object?>>('listServers', {
      'sessionId': sessionId,
    });
    return [
      for (final row in rows)
        if (row is Map<Object?, Object?>) NasServer.fromMap(row),
    ];
  }

  @override
  Future<NasServer> saveServer({
    required String sessionId,
    required NasServer server,
    String password = '',
  }) async {
    final map = await _call<Map<Object?, Object?>>('saveServer', {
      'sessionId': sessionId,
      'id': server.id,
      'name': server.name,
      'protocol': server.protocol,
      'baseUrl': server.baseUrl,
      'shareName': server.shareName,
      'domain': server.domain,
      'username': server.username,
      'password': password,
      'allowPlaintextNoAuth': server.allowPlaintextNoAuth,
      'trustedCertSha256': server.trustedCertSha256,
    });
    return NasServer.fromMap(map);
  }

  @override
  Future<void> deleteServer({
    required String sessionId,
    required String serverId,
  }) async {
    try {
      await _channel.invokeMethod<void>('deleteServer', {
        'sessionId': sessionId,
        'serverId': serverId,
      });
    } on PlatformException catch (e) {
      throw NasException(e.code, e.message);
    }
  }

  @override
  Future<List<NasEntry>> browse({
    required String sessionId,
    required String serverId,
    String subPath = '',
  }) async {
    final rows = await _call<List<Object?>>('browse', {
      'sessionId': sessionId,
      'serverId': serverId,
      'subPath': subPath,
    });
    return [
      for (final row in rows)
        if (row is Map<Object?, Object?>) NasEntry.fromMap(row),
    ];
  }

  @override
  Future<VaultPlaybackGrant> createPlaybackGrant({
    required String sessionId,
    required String serverId,
    required NasEntry entry,
  }) async {
    final map = await _call<Map<Object?, Object?>>('createPlaybackGrant', {
      'sessionId': sessionId,
      'serverId': serverId,
      'remotePath': entry.path,
      'name': entry.name,
      'mime': entry.mime,
      'subtitles': [for (final s in entry.subtitles) s.toMap()],
    });
    return VaultPlaybackGrant.fromMap(map);
  }
}

final nasServiceProvider = Provider<NasService>(
  (_) => MethodChannelNasService(),
);
