import 'package:aves/services/common/channel.dart';
import 'package:aves/services/common/services.dart';
import 'package:aves_model/aves_model.dart';
import 'package:aves_utils/aves_utils.dart';
import 'package:flutter/services.dart';

// vault files are only readable while the key of their vault is unlocked
abstract class SecurityService {
  Future<VaultLockType?> getVaultLockType(String vaultName);

  // returns whether the password is right
  Future<bool> unlockVault(String vaultName, VaultLockType lockType, String? pass);

  // for a new vault, or an unlocked one
  Future<bool> setVaultPass(String vaultName, VaultLockType lockType, String? pass);

  Future<bool> copyVaultKey(String fromVaultName, String toVaultName);

  Future<bool> deleteVaultKey(String vaultName);

  Future<bool> lockAllVaultsExcept(Set<String> vaultNames);
}

class PlatformSecurityService implements SecurityService {
  static const _platform = AvesMethodChannel('deckers.thibault/aves/security');

  @override
  Future<VaultLockType?> getVaultLockType(String vaultName) async {
    try {
      final result = await _platform.invokeMethod('getVaultLockType', <String, Object?>{
        'vault': vaultName,
      });
      return VaultLockType.values.safeByName(result as String?);
    } on PlatformException catch (e, stack) {
      await reportService.recordError(e, stack);
    }
    return null;
  }

  @override
  Future<bool> unlockVault(String vaultName, VaultLockType lockType, String? pass) => _invoke('unlockVault', {
    'vault': vaultName,
    'lockType': lockType.name,
    'pass': pass,
  });

  @override
  Future<bool> setVaultPass(String vaultName, VaultLockType lockType, String? pass) => _invoke('setVaultPass', {
    'vault': vaultName,
    'lockType': lockType.name,
    'pass': pass,
  });

  @override
  Future<bool> copyVaultKey(String fromVaultName, String toVaultName) => _invoke('copyVaultKey', {
    'from': fromVaultName,
    'to': toVaultName,
  });

  @override
  Future<bool> deleteVaultKey(String vaultName) => _invoke('deleteVaultKey', {
    'vault': vaultName,
  });

  @override
  Future<bool> lockAllVaultsExcept(Set<String> vaultNames) => _invoke('lockAllVaultsExcept', {
    'vaults': vaultNames.toList(),
  });

  Future<bool> _invoke(String method, Map<String, Object?> arguments) async {
    try {
      return await _platform.invokeMethod(method, arguments) as bool;
    } on PlatformException catch (e, stack) {
      await reportService.recordError(e, stack);
    }
    return false;
  }
}
