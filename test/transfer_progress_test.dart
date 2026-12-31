import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:video_private/features/vault/transfer_progress.dart';

void main() {
  Future<void> send(
    WidgetTester tester, {
    String session = 'active',
    String method = 'progress',
    String stage = 'ENCRYPTING',
    int? total,
  }) async {
    final message = const StandardMethodCodec().encodeMethodCall(
      MethodCall(method, {
        'sessionId': session,
        'stage': stage,
        'index': 2,
        'count': 3,
        'bytes': 5368709120,
        'total': total,
        'name': 'private-name.mp4',
      }),
    );
    await tester.binding.defaultBinaryMessenger.handlePlatformMessage(
      'vp/transfers',
      message,
      (_) {},
    );
    await tester.pump();
  }

  testWidgets('大文件按阶段显示进度，未知大小不猜测百分比，完成后撤销遮罩', (tester) async {
    await tester.pumpWidget(
      MaterialApp(
        home: TransferOverlay(sessionId: 'active', onLock: () {}),
      ),
    );
    await send(tester);
    expect(find.text('正在加密'), findsOneWidget);
    expect(find.text('第 2 项，共 3 项'), findsOneWidget);
    expect(find.textContaining('5.0 GiB'), findsOneWidget);
    expect(find.textContaining('private-name'), findsNothing);
    LinearProgressIndicator bar() => tester.widget<LinearProgressIndicator>(
      find.byType(LinearProgressIndicator),
    );
    expect(bar().value, isNull);
    await send(tester, stage: 'VERIFYING_IMPORT', total: 10737418240);
    expect(find.text('正在校验入库文件'), findsOneWidget);
    expect(find.text('50%'), findsOneWidget);
    expect(bar().value, 0.5);
    await send(tester, method: 'end');
    expect(find.byType(LinearProgressIndicator), findsNothing);
    expect(
      find.descendant(
        of: find.byType(TransferOverlay),
        matching: find.byType(ModalBarrier),
      ),
      findsNothing,
    );
  });

  testWidgets('可主动锁定，换空间后丢弃旧进度和旧结束回调', (tester) async {
    var locked = false;
    Widget app(String? sid) => MaterialApp(
      home: TransferOverlay(sessionId: sid, onLock: () => locked = true),
    );
    await tester.pumpWidget(app('active'));
    await send(tester, stage: 'EXPORTING');
    await tester.tap(find.text('锁定并中断'));
    expect(locked, isTrue);
    await tester.pumpWidget(app(null));
    await send(tester);
    expect(find.byType(LinearProgressIndicator), findsNothing);
    await tester.pumpWidget(app('new'));
    await send(tester, session: 'new', stage: 'VERIFYING_EXPORT');
    await send(tester);
    await send(tester, method: 'end');
    expect(find.text('正在校验导出文件'), findsOneWidget);
    expect(find.text('正在加密'), findsNothing);
  });
}
