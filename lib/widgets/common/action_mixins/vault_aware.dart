import 'package:aves/model/filters/covered/stored_album.dart';
import 'package:aves/model/filters/filters.dart';
import 'package:aves/model/vaults/vaults.dart';
import 'package:aves/services/common/services.dart';
import 'package:aves/widgets/common/action_mixins/feedback.dart';
import 'package:aves/widgets/common/extensions/build_context.dart';
import 'package:aves/widgets/dialogs/aves_dialog.dart';
import 'package:aves/widgets/dialogs/filter_editors/password_dialog.dart';
import 'package:aves/widgets/dialogs/filter_editors/pattern_dialog.dart';
import 'package:aves/widgets/dialogs/filter_editors/pin_dialog.dart';
import 'package:aves_model/aves_model.dart';
import 'package:flutter/services.dart';
import 'package:local_auth/local_auth.dart';
import 'package:material_ui/material_ui.dart';

mixin VaultAwareMixin on FeedbackMixin {
  Future<bool> _tryUnlock(BuildContext context, String dirPath) async {
    if (!vaults.isVault(dirPath) || !vaults.isLocked(dirPath)) return true;

    final details = vaults.detailsForPath(dirPath);
    if (details == null) return false;

    final lockType = await securityService.getVaultLockType(details.name) ?? details.lockType;
    String? pass;
    if (lockType == .system) {
      try {
        final confirmed = await LocalAuthentication().authenticate(
          localizedReason: context.l10n.authenticateToUnlockVault,
        );
        if (!confirmed) return false;
      } on PlatformException catch (e, stack) {
        if (!{'auth_in_progress', 'NotAvailable'}.contains(e.code)) {
          // `auth_in_progress`: `Authentication in progress`
          // `NotAvailable`: `Required security features not enabled`
          await reportService.recordError(e, stack);
        }
        return false;
      }
    } else {
      pass = await _askPass(context, lockType, needConfirmation: false);
      if (pass == null) return false;
    }

    return await vaults.unlock(context, dirPath, lockType: lockType, pass: pass);
  }

  Future<String?> _askPass(BuildContext context, VaultLockType lockType, {required bool needConfirmation}) async {
    final (dialog, routeName) = switch (lockType) {
      .system => throw ArgumentError.value(lockType),
      .pattern => (PatternDialog(needConfirmation: needConfirmation), PatternDialog.routeName),
      .pin => (PinDialog(needConfirmation: needConfirmation), PinDialog.routeName),
      .password => (PasswordDialog(needConfirmation: needConfirmation), PasswordDialog.routeName),
    };
    return await showAvesDialog<String>(
      context: context,
      builder: (context) => dialog,
      routeSettings: RouteSettings(name: routeName),
    );
  }

  Future<bool> unlockAlbum(BuildContext context, String dirPath) async {
    final success = await _tryUnlock(context, dirPath);
    if (!success) {
      showFeedback(context, FeedbackType.warn, context.l10n.genericFailureFeedback);
    }
    return success;
  }

  Future<bool> unlockFilter(BuildContext context, CollectionFilter filter) {
    return filter is StoredAlbumFilter ? unlockAlbum(context, filter.album) : Future.value(true);
  }

  Future<bool> unlockFilters(BuildContext context, Set<CollectionFilter> filters) async {
    var unlocked = true;
    await Future.forEach(filters, (filter) async {
      if (unlocked) {
        unlocked = await unlockFilter(context, filter);
      }
    });
    return unlocked;
  }

  void lockFilters(Set<CollectionFilter> filters) => vaults.lock(filters.whereType<StoredAlbumFilter>().map((v) => v.album).toSet());

  Future<bool> setVaultPass(BuildContext context, String vaultName, VaultLockType lockType) async {
    final l10n = context.l10n;
    String? pass;
    if (lockType == .system) {
      try {
        final confirmed = await LocalAuthentication().authenticate(
          localizedReason: l10n.authenticateToConfigureVault,
        );
        if (!confirmed) return false;
      } on PlatformException catch (e, stack) {
        await showWarningDialog(
          context: context,
          message: e.message ?? l10n.genericFailureFeedback,
        );
        await reportService.recordError(e, stack);
        return false;
      }
    } else {
      pass = await _askPass(context, lockType, needConfirmation: true);
      if (pass == null) return false;
    }

    final success = await securityService.setVaultPass(vaultName, lockType, pass);
    if (!success) {
      await showWarningDialog(
        context: context,
        message: l10n.genericFailureFeedback,
      );
    }
    return success;
  }
}
