import 'package:aves/services/security_service.dart';
import 'package:flutter/foundation.dart';
import 'package:test/fake.dart';

class FakeSecurityService extends Fake implements SecurityService {
  Set<String> unlocked = {};

  @override
  Future<bool> deleteVaultKey(String vaultName) => SynchronousFuture(true);

  @override
  Future<bool> copyVaultKey(String fromVaultName, String toVaultName) => SynchronousFuture(true);

  @override
  Future<bool> lockAllVaultsExcept(Set<String> vaultNames) {
    unlocked = vaultNames;
    return SynchronousFuture(true);
  }
}
