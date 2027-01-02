import 'package:aves/model/settings/settings.dart';
import 'package:aves/widgets/common/bars/app_bar/title.dart';
import 'package:aves/widgets/common/basic/gestures/ink_well.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';

import '../common.dart';

void main() {
  setUpAll(() async {
    await setUpAllServices();
    await setUpServices();
  });

  tearDownAll(() async {
    await tearDownAllServices();
  });

  testWidgets('long press on title is not absorbed by the app bar', (tester) async {
    settings.longPressTimeoutMillis = 400;
    var pressed = 0;
    await tester.pumpWidget(
      MaterialApp(
        home: Material(
          // same as in `AvesAppBar`
          child: AInkResponse(
            onLongPress: () {},
            longPressTimeout: settings.longPressTimeout,
            child: InteractiveAppBarTitle(
              onLongPress: () => pressed++,
              child: const Text('title'),
            ),
          ),
        ),
      ),
    );
    await tester.longPress(find.text('title'));
    await tester.pumpAndSettle();
    expect(pressed, 1);
  });
}
