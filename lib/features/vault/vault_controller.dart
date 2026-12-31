import 'dart:async';
import 'dart:typed_data';

import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../auth/auth_controller.dart';
import '../auth/vault_service.dart';
import '../library/library.dart';

class VaultState {
  const VaultState({
    this.items = const [],
    this.folders = const [],
    this.thumbnails = const {},
    this.loading = false,
    this.busyMessage,
    this.pickerRecovery,
  });

  final List<VaultItem> items;
  final List<String> folders;
  final Map<String, Uint8List> thumbnails;
  final bool loading;
  final String? busyMessage;
  final PickerRecovery? pickerRecovery;

  VaultState copyWith({
    List<VaultItem>? items,
    List<String>? folders,
    Map<String, Uint8List>? thumbnails,
    bool? loading,
    String? busyMessage,
    bool clearBusy = false,
    PickerRecovery? pickerRecovery,
    bool clearPicker = false,
  }) => VaultState(
    items: items ?? this.items,
    folders: folders ?? this.folders,
    thumbnails: thumbnails ?? this.thumbnails,
    loading: loading ?? this.loading,
    busyMessage: clearBusy ? null : (busyMessage ?? this.busyMessage),
    pickerRecovery: clearPicker
        ? null
        : (pickerRecovery ?? this.pickerRecovery),
  );
}

final vaultProvider = NotifierProvider<VaultController, VaultState>(
  VaultController.new,
);

class VaultController extends Notifier<VaultState> {
  String? _loadedSessionId;
  int _refreshId = 0;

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
    final refreshId = ++_refreshId;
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
      final folders = await _service.listVaultFolders(sid);
      if (!_isCurrent(sid) || refreshId != _refreshId) return;
      state = state.copyWith(items: items, folders: folders, loading: false);
      for (final item in items) {
        if (item.hasThumbnail && !state.thumbnails.containsKey(item.id)) {
          unawaited(_loadThumbnail(sid, item.id));
        }
      }
      if (state.busyMessage != null) return;
      final recovery = await _service.pickerRecovery(sid);
      if (!_isCurrent(sid) ||
          refreshId != _refreshId ||
          state.busyMessage != null) {
        return;
      }
      state = state.copyWith(
        pickerRecovery: recovery,
        clearPicker: recovery == null,
      );
    } on VaultException catch (e) {
      if (!_isCurrent(sid) || refreshId != _refreshId) return;
      state = state.copyWith(loading: false);
      if (e.code == 'locked') {
        await ref.read(authProvider.notifier).lockNow();
      }
    } catch (_) {
      if (!_isCurrent(sid) || refreshId != _refreshId) return;
      state = state.copyWith(loading: false);
    }
  }

  bool _isCurrent(String sid) =>
      ref.mounted && ref.read(authProvider).sessionId == sid;

  Future<bool?> resolvePickerRecovery(
    PickerRecovery recovery, {
    required bool resume,
  }) async {
    final sid = ref.read(authProvider).sessionId;
    if (sid == null ||
        state.busyMessage != null ||
        state.pickerRecovery?.requestId != recovery.requestId ||
        (resume && !recovery.canResume)) {
      return null;
    }
    ++_refreshId;
    state = state.copyWith(
      clearPicker: true,
      loading: false,
      busyMessage: resume ? '正在加密复制并校验，原片会保留…' : '正在更新导入记录…',
    );
    try {
      // The picker has already returned. Background auto-lock must stay active.
      final imported = await _service.resolvePickerRecovery(
        sessionId: sid,
        requestId: recovery.requestId,
        resume: resume,
      );
      if (!_isCurrent(sid)) return null;
      if (resume) await refresh();
      return _isCurrent(sid) ? imported : null;
    } on VaultException catch (e) {
      if (!_isCurrent(sid)) return null;
      if (e.code == 'locked') {
        await ref.read(authProvider.notifier).lockNow();
        return null;
      }
      rethrow;
    } finally {
      if (_isCurrent(sid)) state = state.copyWith(clearBusy: true);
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
    ++_refreshId;
    state = state.copyWith(
      clearPicker: true,
      loading: false,
      busyMessage: '正在流式加密并全量校验（仅复制，不删原片）…',
    );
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
      if (!_isCurrent(sid)) return null;
      state = state.copyWith(clearBusy: true);
      if (e.code == 'locked') {
        await ref.read(authProvider.notifier).lockNow();
      }
      rethrow;
    } catch (_) {
      if (!_isCurrent(sid)) return null;
      state = state.copyWith(clearBusy: true);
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
      if (!_isCurrent(sid)) return null;
      state = state.copyWith(clearBusy: true);
      return result;
    } on VaultException catch (e) {
      if (!_isCurrent(sid)) return null;
      state = state.copyWith(clearBusy: true);
      if (e.code == 'locked') {
        await ref.read(authProvider.notifier).lockNow();
      }
      rethrow;
    } catch (_) {
      if (!_isCurrent(sid)) return null;
      state = state.copyWith(clearBusy: true);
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
      if (!_isCurrent(sid)) return null;
      state = state.copyWith(clearBusy: true);
      await refresh();
      return _isCurrent(sid) ? report : null;
    } on VaultException catch (e) {
      if (!_isCurrent(sid)) return null;
      state = state.copyWith(clearBusy: true);
      if (e.code == 'locked') {
        await ref.read(authProvider.notifier).lockNow();
      }
      rethrow;
    } catch (_) {
      if (!_isCurrent(sid)) return null;
      state = state.copyWith(clearBusy: true);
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
      final outcome = await _service.deleteOriginalVerified(
        sessionId: sid,
        itemId: item.id,
      );
      if (!_isCurrent(sid)) return null;
      state = state.copyWith(clearBusy: true);
      await refresh();
      return _isCurrent(sid) ? outcome : null;
    } on VaultException catch (e) {
      if (!_isCurrent(sid)) return null;
      state = state.copyWith(clearBusy: true);
      if (e.code == 'locked') {
        await ref.read(authProvider.notifier).lockNow();
      }
      rethrow;
    } catch (_) {
      if (!_isCurrent(sid)) return null;
      state = state.copyWith(clearBusy: true);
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

  Future<VaultItem?> renameItem(VaultItem item, String newName) async {
    final auth = ref.read(authProvider);
    final sid = auth.sessionId;
    if (!auth.isUnlocked || sid == null || state.busyMessage != null) {
      return null;
    }
    try {
      final updated = await _service.renameVaultItem(
        sessionId: sid,
        itemId: item.id,
        newName: newName,
      );
      if (!_isCurrent(sid)) return null;
      state = state.copyWith(
        items: [
          for (final row in state.items) row.id == item.id ? updated : row,
        ],
      );
      return updated;
    } on VaultException catch (e) {
      if (!_isCurrent(sid)) return null;
      if (e.code == 'locked') {
        await ref.read(authProvider.notifier).lockNow();
      }
      rethrow;
    }
  }

  Future<int> deleteVaultItems(List<String> itemIds) async {
    final auth = ref.read(authProvider);
    final sid = auth.sessionId;
    if (!auth.isUnlocked ||
        sid == null ||
        state.busyMessage != null ||
        itemIds.isEmpty) {
      return 0;
    }
    state = state.copyWith(busyMessage: '正在从当前私密库删除已选加密视频…');
    try {
      final count = await _service.deleteVaultItems(
        sessionId: sid,
        itemIds: itemIds,
      );
      if (!_isCurrent(sid)) return 0;
      final removed = itemIds.toSet();
      final nextThumbs = Map<String, Uint8List>.from(state.thumbnails)
        ..removeWhere((k, _) => removed.contains(k));
      state = state.copyWith(
        items: state.items
            .where((e) => !removed.contains(e.id))
            .toList(growable: false),
        thumbnails: nextThumbs,
        clearBusy: true,
      );
      await refresh();
      return count;
    } on VaultException catch (e) {
      if (!_isCurrent(sid)) return 0;
      state = state.copyWith(clearBusy: true);
      if (e.code == 'locked') {
        await ref.read(authProvider.notifier).lockNow();
      }
      rethrow;
    } catch (_) {
      if (!_isCurrent(sid)) return 0;
      state = state.copyWith(clearBusy: true);
      rethrow;
    }
  }

  Future<bool> createFolder(String name) async {
    final sid = ref.read(authProvider).sessionId;
    if (sid == null) return false;
    final folders = await _service.createVaultFolder(
      sessionId: sid,
      name: name,
    );
    if (!_isCurrent(sid)) return false;
    state = state.copyWith(folders: folders);
    return true;
  }

  Future<bool> renameFolder(String oldName, String newName) async {
    final sid = ref.read(authProvider).sessionId;
    if (sid == null) return false;
    final folders = await _service.renameVaultFolder(
      sessionId: sid,
      oldName: oldName,
      newName: newName,
    );
    if (!_isCurrent(sid)) return false;
    state = state.copyWith(folders: folders);
    await refresh();
    return true;
  }

  Future<bool> deleteFolder(String name) async {
    final sid = ref.read(authProvider).sessionId;
    if (sid == null) return false;
    final folders = await _service.deleteVaultFolder(
      sessionId: sid,
      name: name,
    );
    if (!_isCurrent(sid)) return false;
    state = state.copyWith(folders: folders);
    await refresh();
    return true;
  }

  Future<int> moveItemsToFolder(List<String> itemIds, String folderName) async {
    final sid = ref.read(authProvider).sessionId;
    if (sid == null || itemIds.isEmpty) return 0;
    final moved = await _service.moveVaultItemsToFolder(
      sessionId: sid,
      itemIds: itemIds,
      folderName: folderName,
    );
    if (!_isCurrent(sid)) return 0;
    await refresh();
    return moved;
  }
}
