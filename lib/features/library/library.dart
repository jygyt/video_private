import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../auth/vault_service.dart';

class LocalVideo {
  const LocalVideo(
    this.uri,
    this.name,
    this.size, {
    this.isPrivate = false,
    this.vaultItemId,
    this.streamId,
    this.mpvUrl,
    this.mpvToken,
    this.media3Subtitles = const [],
    this.mpvSubtitles = const [],
  });

  final String uri;
  final String name;
  final int? size;
  final bool isPrivate;
  final String? vaultItemId;
  final String? streamId;
  final String? mpvUrl;
  final String? mpvToken;
  final List<VaultSubtitleRef> media3Subtitles;
  final List<VaultSubtitleRef> mpvSubtitles;

  String get extension =>
      name.contains('.') ? name.split('.').last.toLowerCase() : '';
  String get details {
    final bytes = size;
    return [
      if (extension.isNotEmpty && extension.length <= 6)
        extension.toUpperCase(),
      if (bytes != null && bytes > 0)
        bytes >= 1 << 30
            ? '${(bytes / (1 << 30)).toStringAsFixed(2)} GB'
            : '${(bytes / (1 << 20)).toStringAsFixed(1)} MB',
    ].join('   ·   ');
  }
}

class PlaybackQueueEntry {
  const PlaybackQueueEntry({required this.id, required this.name, this.video});

  final String id;
  final String name;
  final LocalVideo? video;
}

class PlaybackRequest {
  const PlaybackRequest({
    required this.initial,
    this.queue = const [],
    this.initialIndex = 0,
    this.resolveEntry,
  });

  final LocalVideo initial;
  final List<PlaybackQueueEntry> queue;
  final int initialIndex;
  final Future<LocalVideo?> Function(PlaybackQueueEntry entry)? resolveEntry;
}

class StorageAccessService {
  static const _channel = MethodChannel('vp/files');

  Future<List<LocalVideo>> pick({required bool all}) async {
    final result = await _channel.invokeListMethod<Object?>('pick', {
      'all': all,
    });
    return [
      for (final record in result ?? const [])
        if (record is Map &&
            record['uri'] is String &&
            Uri.tryParse(record['uri'])?.scheme == 'content')
          LocalVideo(record['uri'], record['name'] ?? '本地视频', record['size']),
    ];
  }
}

final storageProvider = Provider((_) => StorageAccessService());
final libraryProvider = NotifierProvider<Library, List<LocalVideo>>(
  Library.new,
);

// File grants, titles and progress are intentionally limited to this process.
class Library extends Notifier<List<LocalVideo>> {
  final _positions = <String, Duration>{};
  @override
  List<LocalVideo> build() => const [];

  void add(List<LocalVideo> incoming) {
    final byUri = {
      for (final file in [...incoming, ...state]) file.uri: file,
    };
    state = byUri.values.toList(growable: false);
  }

  Duration resume(LocalVideo file) => _positions[file.uri] ?? Duration.zero;

  void remember(LocalVideo file, Duration position, Duration duration) {
    if (!ref.mounted ||
        duration <= Duration.zero ||
        !state.any((entry) => entry.uri == file.uri)) {
      return;
    }
    if (duration - position <= const Duration(seconds: 2)) {
      _positions.remove(file.uri);
    } else {
      _positions[file.uri] = position;
    }
    state = [...state];
  }

  void clear() {
    _positions.clear();
    state = const [];
  }
}

String clock(Duration value) {
  String pair(int n) => n.toString().padLeft(2, '0');
  return [
    if (value.inHours > 0) pair(value.inHours),
    pair(value.inMinutes.remainder(60)),
    pair(value.inSeconds.remainder(60)),
  ].join(':');
}
