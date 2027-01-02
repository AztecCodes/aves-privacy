import 'package:aves/model/settings/settings.dart';
import 'package:aves/widgets/common/basic/gestures/gesture_detector.dart';
import 'package:material_ui/material_ui.dart';

class const InteractiveAppBarTitle({
  super.key,
  final GestureTapCallback? onTap,
  final GestureLongPressCallback? onLongPress,
  required final Widget child,
}) extends StatelessWidget {
  @override
  Widget build(BuildContext context) {
    final textScaler = MediaQuery.textScalerOf(context);
    return AGestureDetector(
      onTap: onTap,
      onLongPress: onLongPress,
      // same as the app bar, which would otherwise win and absorb the long press
      longPressTimeout: settings.longPressTimeout,
      // use a `Container` with a dummy color to make it expand
      // so that we can also detect taps around the title `Text`
      child: Container(
        alignment: .centerStart,
        color: Colors.transparent,
        height: textScaler.scale(kToolbarHeight),
        child: child,
      ),
    );
  }
}
