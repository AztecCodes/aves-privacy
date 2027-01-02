package deckers.thibault.aves.storage

import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Each vault has a random key, necessary to read its files, in addition to their own key in the Android Keystore.
 * It is stored encrypted by a key derived from the vault password, so it is only available while the vault is unlocked.
 * Changing the password only changes how the vault key is stored, not the key itself.
 *
 * Vaults relying on the system lock have no password, so their key is stored as is.
 *
 * stored as: lock type | hex of the vault key, or of: salt (16), IV (12), encrypted vault key (32 + 16)
 */
object VaultKeys {
    private const val KEY_SIZE = 32
    private const val SALT_SIZE = 16
    private const val IV_SIZE = 12
    private const val TAG_SIZE = 16
    private const val SEPARATOR = '|'

    interface Store {
        fun get(key: String): String?

        // all or nothing, only returns once it is on storage
        fun set(changes: Map<String, String?>)
    }

    // by owner, as several activities may unlock the same vault
    private val unlocked = ConcurrentHashMap<Pair<Any, String>, ByteArray>()

    fun get(vault: String): ByteArray? = unlocked.entries.firstOrNull { it.key.second == vault }?.value

    fun isSame(vault1: String, vault2: String) = get(vault1)?.contentEquals(get(vault2)) == true

    fun lockAllExcept(owner: Any, vaults: Collection<String>) {
        unlocked.keys.removeAll { it.first == owner && it.second !in vaults }
    }

    // lets a long operation finish, even when vaults get locked meanwhile (e.g. as the screen turns off)
    inline fun <T> keepUnlocked(block: () -> T): T {
        val owner = Any()
        keepFor(owner)
        try {
            return block()
        } finally {
            lockAllExcept(owner, emptySet())
        }
    }

    @PublishedApi
    internal fun keepFor(owner: Any) = unlocked.entries.toList().forEach { (ownerAndVault, key) -> unlocked[owner to ownerAndVault.second] = key }

    // the lock type is stored along the key, so that it always matches the password
    fun getLockType(store: Store, vault: String): String? = store.get(storeKey(vault))?.substringBefore(SEPARATOR)

    // returns whether the password is right
    fun unlock(owner: Any, store: Store, vault: String, lockType: String, pass: String?): Boolean {
        val stored = store.get(storeKey(vault))
        if (stored == null) {
            // vaults used to store the password itself
            if (pass != store.get(legacyPassKey(vault))) return false
            save(owner, store, vault, newKey(), lockType, pass)
            return true
        }

        val bytes = stored.substringAfter(SEPARATOR).hexToByteArray()
        val key = if (bytes.size == KEY_SIZE) bytes.takeIf { pass == null } else pass?.let { decrypt(bytes, it) }
        key ?: return false
        unlocked[owner to vault] = key
        return true
    }

    // sets the password of an unlocked vault, or of a new one
    fun setPass(owner: Any, store: Store, vaultDir: File, lockType: String, pass: String?) {
        val vault = vaultDir.name
        val key = unlocked[owner to vault] ?: newKey().also { ensureReplaceable(store, vaultDir) }
        save(owner, store, vault, key, lockType, pass)
    }

    // for a vault about to get the items of another one
    fun copy(owner: Any, store: Store, from: String, toDir: File) {
        val to = toDir.name
        val key = unlocked[owner to from] ?: throw IOException("vault=$from is locked")
        ensureReplaceable(store, toDir)
        store.set(mapOf(storeKey(to) to store.get(storeKey(from))))
        unlocked[owner to to] = key
    }

    fun delete(owner: Any, store: Store, vault: String) {
        store.set(mapOf(storeKey(vault) to null, legacyPassKey(vault) to null))
        unlocked.remove(owner to vault)
    }

    private fun save(owner: Any, store: Store, vault: String, key: ByteArray, lockType: String, pass: String?) {
        val bytes = if (pass == null) key else encrypt(key, pass)
        store.set(mapOf(storeKey(vault) to "$lockType$SEPARATOR${bytes.toHexString()}", legacyPassKey(vault) to null))
        unlocked[owner to vault] = key
    }

    // losing the key of existing files is losing these files
    private fun ensureReplaceable(store: Store, vaultDir: File) {
        if (store.get(storeKey(vaultDir.name)) != null && !vaultDir.list().isNullOrEmpty()) throw IOException("vault=${vaultDir.name} has files and is locked")
    }

    private fun storeKey(vault: String) = "vault_key_$vault"

    private fun legacyPassKey(vault: String) = "vault_pass_$vault"

    private fun newKey() = randomBytes(KEY_SIZE)

    private fun randomBytes(size: Int) = ByteArray(size).also { SecureRandom().nextBytes(it) }

    private fun encrypt(key: ByteArray, pass: String): ByteArray {
        val salt = randomBytes(SALT_SIZE)
        val iv = randomBytes(IV_SIZE)
        return salt + iv + crypt(Cipher.ENCRYPT_MODE, pass, salt, iv, key)
    }

    private fun decrypt(bytes: ByteArray, pass: String): ByteArray? {
        if (bytes.size != SALT_SIZE + IV_SIZE + KEY_SIZE + TAG_SIZE) throw GeneralSecurityException("unexpected size=${bytes.size}")
        val salt = bytes.copyOf(SALT_SIZE)
        val iv = bytes.copyOfRange(SALT_SIZE, SALT_SIZE + IV_SIZE)
        return try {
            crypt(Cipher.DECRYPT_MODE, pass, salt, iv, bytes.copyOfRange(SALT_SIZE + IV_SIZE, bytes.size))
        } catch (_: AEADBadTagException) {
            null
        }
    }

    private fun crypt(mode: Int, pass: String, salt: ByteArray, iv: ByteArray, input: ByteArray): ByteArray {
        // slow on purpose, to slow down guessing passwords. Stored keys depend on these values.
        val parameters = Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
            .withVersion(Argon2Parameters.ARGON2_VERSION_13)
            .withMemoryAsKB(32 * 1024)
            .withIterations(3)
            .withParallelism(1)
            .withSalt(salt)
            .build()
        val passKey = ByteArray(KEY_SIZE)
        Argon2BytesGenerator().apply { init(parameters) }.generateBytes(pass.toByteArray(), passKey)

        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(passKey, "AES"), GCMParameterSpec(TAG_SIZE * 8, iv))
        }.doFinal(input)
    }
}
