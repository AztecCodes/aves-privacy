package deckers.thibault.aves.channel.calls

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import deckers.thibault.aves.channel.calls.Coresult.Companion.safe
import deckers.thibault.aves.storage.StorageUtils
import deckers.thibault.aves.storage.VaultKeys
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.MethodChannel.MethodCallHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException

class SecurityHandler(private val context: Context) : MethodCallHandler {
    // one call at a time, so that locking is not overtaken by a pending unlocking
    private val keyScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private var sharedPreferences: SharedPreferences? = null

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "getVaultLockType" -> keyScope.launch { safe(call, result, ::getVaultLockType) }
            "unlockVault" -> keyScope.launch { safe(call, result, ::unlockVault) }
            "setVaultPass" -> keyScope.launch { safe(call, result, ::setVaultPass) }
            "copyVaultKey" -> keyScope.launch { safe(call, result, ::copyVaultKey) }
            "deleteVaultKey" -> keyScope.launch { safe(call, result, ::deleteVaultKey) }
            "lockAllVaultsExcept" -> keyScope.launch { safe(call, result, ::lockAllVaultsExcept) }
            else -> result.notImplemented()
        }
    }

    private fun getStore(): SharedPreferences {
        if (sharedPreferences == null) {
            val mainKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            sharedPreferences = EncryptedSharedPreferences.create(
                context,
                FILENAME,
                mainKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        }
        return sharedPreferences!!
    }

    private val store = object : VaultKeys.Store {
        override fun get(key: String): String? = getStore().getString(key, null)

        @SuppressLint("UseKtx")
        override fun set(changes: Map<String, String?>) {
            val editor = getStore().edit()
            changes.forEach { (key, value) -> if (value != null) editor.putString(key, value) else editor.remove(key) }
            if (!editor.commit()) throw IOException("failed to save keys")
        }
    }

    fun dispose() {
        keyScope.launch { VaultKeys.lockAllExcept(this@SecurityHandler, emptySet()) }
    }

    private fun vaultDir(vault: String) = File(StorageUtils.getVaultRoot(context), vault)

    private fun getVaultLockType(call: MethodCall, result: MethodChannel.Result) {
        val vault = call.argument<String>("vault")
        if (vault == null) {
            result.error("getVaultLockType-args", "missing arguments", null)
            return
        }

        result.success(VaultKeys.getLockType(store, vault))
    }

    private fun unlockVault(call: MethodCall, result: MethodChannel.Result) {
        val vault = call.argument<String>("vault")
        val lockType = call.argument<String>("lockType")
        val pass = call.argument<String>("pass")
        if (vault == null || lockType == null) {
            result.error("unlockVault-args", "missing arguments", null)
            return
        }

        result.success(VaultKeys.unlock(this, store, vault, lockType, pass))
    }

    private fun setVaultPass(call: MethodCall, result: MethodChannel.Result) {
        val vault = call.argument<String>("vault")
        val lockType = call.argument<String>("lockType")
        val pass = call.argument<String>("pass")
        if (vault == null || lockType == null) {
            result.error("setVaultPass-args", "missing arguments", null)
            return
        }

        VaultKeys.setPass(this, store, vaultDir(vault), lockType, pass)
        result.success(true)
    }

    private fun copyVaultKey(call: MethodCall, result: MethodChannel.Result) {
        val from = call.argument<String>("from")
        val to = call.argument<String>("to")
        if (from == null || to == null) {
            result.error("copyVaultKey-args", "missing arguments", null)
            return
        }

        VaultKeys.copy(this, store, from, vaultDir(to))
        result.success(true)
    }

    private fun deleteVaultKey(call: MethodCall, result: MethodChannel.Result) {
        val vault = call.argument<String>("vault")
        if (vault == null) {
            result.error("deleteVaultKey-args", "missing arguments", null)
            return
        }

        VaultKeys.delete(this, store, vault)
        result.success(true)
    }

    private fun lockAllVaultsExcept(call: MethodCall, result: MethodChannel.Result) {
        val vaults = call.argument<List<String>>("vaults")
        if (vaults == null) {
            result.error("lockAllVaultsExcept-args", "missing arguments", null)
            return
        }

        VaultKeys.lockAllExcept(this, vaults)
        result.success(true)
    }

    companion object {
        const val CHANNEL = "deckers.thibault/aves/security"
        const val FILENAME = "secret_shared_prefs"
    }
}