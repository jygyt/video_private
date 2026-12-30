import 'dart:async';

import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../auth/auth_controller.dart';
import '../library/library.dart';
import 'nas_service.dart';

class NasState {
  const NasState({this.servers = const [], this.loading = false});

  final List<NasServer> servers;
  final bool loading;

  NasState copyWith({List<NasServer>? servers, bool? loading}) => NasState(
    servers: servers ?? this.servers,
    loading: loading ?? this.loading,
  );
}

final nasProvider = NotifierProvider<NasController, NasState>(
  NasController.new,
);

class NasController extends Notifier<NasState> {
  String? _loadedSessionId;

  NasService get _service => ref.read(nasServiceProvider);

  @override
  NasState build() {
    ref.listen<AuthState>(authProvider, (_, next) {
      if (!next.isUnlocked) {
        _loadedSessionId = null;
        state = const NasState();
      } else if (next.sessionId != _loadedSessionId) {
        unawaited(refresh());
      }
    });
    final cur = ref.read(authProvider);
    if (cur.isUnlocked && cur.sessionId != _loadedSessionId) {
      Future.microtask(refresh);
    }
    return const NasState();
  }

  Future<void> refresh() async {
    final auth = ref.read(authProvider);
    final sid = auth.sessionId;
    if (!auth.isUnlocked || sid == null) {
      _loadedSessionId = null;
      state = const NasState();
      return;
    }
    _loadedSessionId = sid;
    state = state.copyWith(loading: true);
    try {
      final list = await _service.listServers(sid);
      if (!ref.mounted || ref.read(authProvider).sessionId != sid) return;
      state = NasState(servers: list, loading: false);
    } catch (_) {
      if (ref.mounted) state = state.copyWith(loading: false);
    }
  }

  Future<NasServer?> saveServer({
    required NasServer server,
    String password = '',
  }) async {
    final sid = ref.read(authProvider).sessionId;
    if (sid == null) return null;
    final saved = await _service.saveServer(
      sessionId: sid,
      server: server,
      password: password,
    );
    await refresh();
    return saved;
  }

  Future<void> deleteServer(String serverId) async {
    final sid = ref.read(authProvider).sessionId;
    if (sid == null) return;
    await _service.deleteServer(sessionId: sid, serverId: serverId);
    await refresh();
  }

  Future<LocalVideo?> openNasStream(NasServer server, NasEntry entry) async {
    final sid = ref.read(authProvider).sessionId;
    if (sid == null) return null;
    final grant = await _service.createPlaybackGrant(
      sessionId: sid,
      serverId: server.id,
      entry: entry,
    );
    return LocalVideo(
      grant.media3Uri,
      grant.name,
      grant.size,
      isPrivate: false,
      streamId: grant.streamId,
      mpvUrl: grant.mpvUrl,
      mpvToken: grant.mpvToken,
      media3Subtitles: grant.media3Subtitles,
      mpvSubtitles: grant.mpvSubtitles,
    );
  }
}
