import 'dart:async';
import 'dart:typed_data';

import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../auth/auth_controller.dart';
import '../auth/vault_service.dart';
import '../library/library.dart';

class VaultState {
  const VaultState({
    this.items = const [],
    this.thumbnails = const {},
    this.loading = false,
    this.busyMessage,
  });

  final List<VaultItem> items;
  final Map<String, Uint8List> thumbnails;
  final bool loading;
  final String? busyMessage;

  VaultState copyWith({
    List<VaultItem>? items,
    Map<String, Uint8List>? thumbnails,
    bool? loading,
    String? busyMessage,
    bool clearBusy = false,
  }) => VaultState(
    items: items ?? this.items,
    thumbnails: thumbnails ?? this.thumbnails,
    loading: loading ?? this.loading,
    busyMessage: clearBusy ? null : (busyMessage ?? this.busyMessage),
  );
}

final vaultProvider = NotifierProvider<VaultController, VaultState>(
  VaultController.new,
);

class VaultController extends Notifier<VaultState> {
  String? _loadedSessionId;

  VaultService get _service => ref.read(vaultServiceProvider);

  @override
  VaultState build() {
    ref.listen<AuthState>(authProvider, (_, next) {
      if (!next.isUnlocked) {
        _loadedSessionId = null;
        state = const VaultState();
      } else if (next.sessionId != _loadedSessionId) {
        unawaited(refresh());
      }
    });
    final current = ref.read(authProvider);
    if (current.isUnlocked && current.sessionId != _loadedSessionId) {
      Future.microtask(refresh);
    }
    return const VaultState();
  }

  Future<void> refresh() async {
    final auth = ref.read(authProvider);
    final sid = auth.sessionId;
    if (!auth.isUnlocked || sid == null) {
      _loadedSessionId = null;
      state = const VaultState();
      return;
    }
    _loadedSessionId = sid;
    state = state.copyWith(loading: true);
    try {
      final items = await _service.listItems(sid);
      if (!ref.mounted || ref.read(authProvider).sessionId != sid) return;
      state = state.copyWith(items: items, loading: false);
      for (final item in items) {
        if (item.hasThumbnail && !state.thumbnails.containsKey(item.id)) {
          unawaited(_loadThumbnail(sid, item.id));
        }
      }
    } on VaultException catch (e) {
      if (!ref.mounted) return;
      state = state.copyWith(loading: false);
      if (e.code == 'locked') {
        await ref.read(authProvider.notifier).lockNow();
      }
    } catch (_) {
      if (!ref.mounted) return;
      state = state.copyWith(loading: false);
    }
  }

  Future<void> _loadThumbnail(String sid, String itemId) async {
    try {
      final bytes = await _service.readThumbnail(
        sessionId: sid,
        itemId: itemId,
      );
      if (!ref.mounted ||
          bytes == null ||
          ref.read(authProvider).sessionId != sid) {
        return;
      }
      state = state.copyWith(thumbnails: {...state.thumbnails, itemId: bytes});
    } catch (_) {
      // Missing/unreadable thumbnail falls back to icon.
    }
  }

  Future<VaultItem?> importCopyOnly({bool all = false}) async {
    final auth = ref.read(authProvider);
    final sid = auth.sessionId;
    if (!auth.isUnlocked || sid == null || state.busyMessage != null) {
      return null;
    }
    state = state.copyWith(busyMessage: '正在流式加密并全量校验（仅复制，不删原片）…');
    try {
      final item = await ref
          .read(authProvider.notifier)
          .runWithSystemPicker(
            () => _service.importPickCopyOnly(sessionId: sid, all: all),
          );
      if (!ref.mounted || ref.read(authProvider).sessionId != sid) return null;
      if (item != null) {
        final merged = [
          item,
          ...state.items.where((existing) => existing.id != item.id),
        ];
        state = state.copyWith(items: merged, clearBusy: true);
        if (item.hasThumbnail) unawaited(_loadThumbnail(sid, item.id));
      } else {
        state = state.copyWith(clearBusy: true);
      }
      return item;
    } on VaultException catch (e) {
      if (!ref.mounted) return null;
      state = state.copyWith(clearBusy: true);
      if (e.code == 'locked') {
        await ref.read(authProvider.notifier).lockNow();
      }
      rethrow;
    } catch (_) {
      if (ref.mounted) state = state.copyWith(clearBusy: true);
      rethrow;
    }
  }

  Future<LocalVideo?> openPrivatePlayback(VaultItem item) async {
    final auth = ref.read(authProvider);
    final sid = auth.sessionId;
    if (!auth.isUnlocked || sid == null) return null;
    final grant = await _service.createPlaybackGrant(
      sessionId: sid,
      itemId: item.id,
    );
    if (!ref.mounted || ref.read(authProvider).sessionId != sid) {
      unawaited(_service.closePlaybackGrant(grant.streamId));
      return null;
    }
    return LocalVideo(
      grant.media3Uri,
      grant.name,
      grant.size,
      isPrivate: true,
      vaultItemId: grant.itemId,
      streamId: grant.streamId,
      mpvUrl: grant.mpvUrl,
      mpvToken: grant.mpvToken,
      media3Subtitles: grant.media3Subtitles,
      mpvSubtitles: grant.mpvSubtitles,
    );
  }

  Future<VaultExportResult?> exportDecrypted(VaultItem item) async {
    final auth = ref.read(authProvider);
    final sid = auth.sessionId;
    if (!auth.isUnlocked || sid == null || state.busyMessage != null) {
      return null;
    }
    state = state.copyWith(busyMessage: '正在流式解密导出并回读校验…');
    try {
      final result = await ref
          .read(authProvider.notifier)
          .runWithSystemPicker(
            () => _service.exportPickDecrypted(sessionId: sid, itemId: item.id),
          );
      if (!ref.mounted) return null;
      state = state.copyWith(clearBusy: true);
      return result;
    } on VaultException catch (e) {
      if (!ref.mounted) return null;
      state = state.copyWith(clearBusy: true);
      if (e.code == 'locked') {
        await ref.read(authProvider.notifier).lockNow();
      }
      rethrow;
    } catch (_) {
      if (ref.mounted) state = state.copyWith(clearBusy: true);
      rethrow;
    }
  }

  Future<VaultHealthReport?> runHealthCheckAndRebuild() async {
    final auth = ref.read(authProvider);
    final sid = auth.sessionId;
    if (!auth.isUnlocked || sid == null || state.busyMessage != null) {
      return null;
    }
    state = state.copyWith(busyMessage: '正在执行空间健康检查与索引重建…');
    try {
      final report = await _service.runHealthCheckAndRebuild(sid);
      if (!ref.mounted) return null;
      state = state.copyWith(clearBusy: true);
      await refresh();
      return report;
    } on VaultException catch (e) {
      if (!ref.mounted) return null;
      state = state.copyWith(clearBusy: true);
      if (e.code == 'locked') {
        await ref.read(authProvider.notifier).lockNow();
      }
      rethrow;
    } catch (_) {
      if (ref.mounted) state = state.copyWith(clearBusy: true);
      rethrow;
    }
  }

  Future<VaultDeleteOutcome?> deleteOriginalVerified(VaultItem item) async {
    final auth = ref.read(authProvider);
    final sid = auth.sessionId;
    if (!auth.isUnlocked || sid == null || state.busyMessage != null) {
      return null;
    }
    state = state.copyWith(busyMessage: '正在复核密文与原文件 SHA-256 并安全删除原片…');
    try {
      final outcome = await ref
          .read(authProvider.notifier)
          .runWithSystemPicker(
            () => _service.deleteOriginalVerified(
              sessionId: sid,
              itemId: item.id,
            ),
          );
      if (!ref.mounted) return null;
      state = state.copyWith(clearBusy: true);
      await refresh();
      return outcome;
    } on VaultException catch (e) {
      if (!ref.mounted) return null;
      state = state.copyWith(clearBusy: true);
      if (e.code == 'locked') {
        await ref.read(authProvider.notifier).lockNow();
      }
      rethrow;
    } catch (_) {
      if (ref.mounted) state = state.copyWith(clearBusy: true);
      rethrow;
    }
  }

  Future<List<VaultDeleteOutcome>> reconcilePendingDeletes() async {
    final auth = ref.read(authProvider);
    final sid = auth.sessionId;
    if (!auth.isUnlocked || sid == null) return const [];
    final outcomes = await _service.reconcilePendingDeleteRequests(sid);
    if (ref.mounted) await refresh();
    return outcomes;
  }
}
