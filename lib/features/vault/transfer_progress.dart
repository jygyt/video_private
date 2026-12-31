import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';

/// The native worker sends only counters and a phase. Never render provider text.
class TransferOverlay extends StatefulWidget {
  const TransferOverlay({
    super.key,
    required this.sessionId,
    required this.onLock,
  });

  final String? sessionId;
  final VoidCallback onLock;

  @override
  State<TransferOverlay> createState() => _TransferOverlayState();
}

class _TransferOverlayState extends State<TransferOverlay> {
  static const _channel = MethodChannel('vp/transfers');
  static const _labels = {
    'PREPARING': '正在准备文件',
    'ENCRYPTING': '正在加密',
    'VERIFYING_IMPORT': '正在校验入库文件',
    'EXPORTING': '正在解密导出',
    'VERIFYING_EXPORT': '正在校验导出文件',
    'CHECKING_COPY': '正在复核库内副本',
    'CHECKING_ORIGINAL': '正在核对原片',
  };

  String? _label;
  int _index = 1, _count = 1, _bytes = 0;
  int? _total;

  @override
  void initState() {
    super.initState();
    _channel.setMethodCallHandler(_receive);
  }

  @override
  void didUpdateWidget(TransferOverlay oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (widget.sessionId != oldWidget.sessionId) _label = null;
  }

  Future<void> _receive(MethodCall call) async {
    final args = call.arguments;
    if (!mounted ||
        widget.sessionId == null ||
        args is! Map ||
        args['sessionId'] != widget.sessionId) {
      return;
    }
    if (call.method == 'end') {
      setState(() => _label = null);
    } else if (call.method == 'progress') {
      setState(() {
        _label = _labels[args['stage']];
        _index = args['index'] as int? ?? 1;
        _count = args['count'] as int? ?? 1;
        _bytes = args['bytes'] as int? ?? 0;
        _total = args['total'] as int?;
      });
    }
  }

  @override
  void dispose() {
    _channel.setMethodCallHandler(null);
    super.dispose();
  }

  static String _size(int value) {
    if (value < 1024) return '$value B';
    if (value < 1 << 20) return '${(value / 1024).toStringAsFixed(1)} KiB';
    if (value < 1 << 30) return '${(value / (1 << 20)).toStringAsFixed(1)} MiB';
    return '${(value / (1 << 30)).toStringAsFixed(1)} GiB';
  }

  @override
  Widget build(BuildContext context) {
    final title = _label;
    if (title == null) return const SizedBox.shrink();
    final total = _total;
    final fraction = total != null && total > 0
        ? (_bytes / total).clamp(0.0, 1.0)
        : null;
    final colors = Theme.of(context).colorScheme;
    return Stack(
      fit: StackFit.expand,
      children: [
        const ModalBarrier(dismissible: false, color: Color(0xaa000000)),
        SafeArea(
          child: Center(
            child: SingleChildScrollView(
              padding: const EdgeInsets.all(20),
              child: ConstrainedBox(
                constraints: const BoxConstraints(maxWidth: 400),
                child: Material(
                  color: colors.surface,
                  borderRadius: BorderRadius.circular(20),
                  child: Padding(
                    padding: const EdgeInsets.fromLTRB(22, 22, 22, 12),
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.stretch,
                      mainAxisSize: MainAxisSize.min,
                      children: [
                        if (_count > 1)
                          Padding(
                            padding: const EdgeInsets.only(bottom: 8),
                            child: Text(
                              '第 $_index 项，共 $_count 项',
                              style: TextStyle(color: colors.onSurfaceVariant),
                            ),
                          ),
                        Row(
                          children: [
                            Expanded(
                              child: Text(
                                title,
                                style: Theme.of(context).textTheme.titleLarge,
                              ),
                            ),
                            if (fraction != null)
                              Text(
                                '${(fraction * 100).floor()}%',
                                style: TextStyle(
                                  color: colors.primary,
                                  fontSize: 18,
                                ),
                              ),
                          ],
                        ),
                        const SizedBox(height: 18),
                        LinearProgressIndicator(
                          value: fraction,
                          semanticsLabel: title,
                          minHeight: 6,
                          borderRadius: BorderRadius.circular(6),
                        ),
                        const SizedBox(height: 10),
                        if (_bytes > 0 || fraction != null)
                          Text(
                            fraction == null
                                ? '已处理 ${_size(_bytes)}'
                                : '${_size(_bytes)} / ${_size(total!)}',
                          ),
                        const SizedBox(height: 14),
                        Text(
                          '请保持应用在前台。锁屏会中断当前任务，已入库的文件会保留。',
                          style: TextStyle(
                            color: colors.onSurfaceVariant,
                            height: 1.5,
                          ),
                        ),
                        Align(
                          alignment: Alignment.centerRight,
                          child: TextButton.icon(
                            onPressed: widget.onLock,
                            icon: const Icon(
                              Icons.lock_outline_rounded,
                              size: 18,
                            ),
                            label: const Text('锁定并中断'),
                          ),
                        ),
                      ],
                    ),
                  ),
                ),
              ),
            ),
          ),
        ),
      ],
    );
  }
}
