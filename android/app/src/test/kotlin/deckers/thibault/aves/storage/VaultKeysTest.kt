package deckers.thibault.aves.storage

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException

internal class TestStore : VaultKeys.Store {
    val values = HashMap<String, String>()

    override fun get(key: String) = values[key]
    override fun set(changes: Map<String, String?>) = changes.forEach { (key, value) -> if (value != null) values[key] = value else values.remove(key) }
}

class VaultKeysTest {
    @TempDir
    lateinit var root: File

    private val store = TestStore()
    private val dir get() = File(root, "a")

    private fun lock() = VaultKeys.lockAllExcept(this, emptySet())
    private fun setPass(pass: String?, vaultDir: File = dir) = VaultKeys.setPass(this, store, vaultDir, if (pass == null) "system" else "pin", pass)
    private fun unlock(pass: String?, vault: String = "a") = VaultKeys.unlock(this, store, vault, "pin", pass)

    @AfterEach
    fun tearDown() = lock()

    @Test
    fun onlyRightPasswordGivesKey() {
        setPass("1234")
        val key = VaultKeys.get("a")!!
        assertFalse(store.values.values.any { it.contains(key.toHexString()) || it.contains("1234") })
        assertEquals("pin", VaultKeys.getLockType(store, "a"))

        lock()
        assertNull(VaultKeys.get("a"))
        listOf("1235", "", null).forEach { assertFalse(unlock(it)) }
        assertNull(VaultKeys.get("a"))
        assertTrue(unlock("1234"))
        assertArrayEquals(key, VaultKeys.get("a"))
    }

    @Test
    fun changingPasswordKeepsKey() {
        setPass("1234")
        val key = VaultKeys.get("a")
        listOf("new", null, "last").forEach { pass ->
            setPass(pass)
            lock()
            assertFalse(unlock("1234"))
            assertTrue(unlock(pass))
            assertArrayEquals(key, VaultKeys.get("a"))
        }
    }

    @Test
    fun storedPasswordIsReplacedByKey() {
        store.values["vault_pass_a"] = "1234"
        assertFalse(unlock("1235"))
        assertFalse(unlock(null))
        assertEquals(setOf("vault_pass_a"), store.values.keys)
        assertTrue(unlock("1234"))
        assertEquals(setOf("vault_key_a"), store.values.keys)
        lock()
        assertTrue(unlock("1234"))
    }

    @Test
    fun keyOfExistingFilesIsNotReplaced() {
        setPass("1234")
        setPass("1234", File(root, "b"))
        assertFalse(VaultKeys.isSame("a", "b"))
        val stored = HashMap(store.values)
        dir.mkdirs()
        File(dir, "photo.jpg").writeText("")

        assertThrows(IOException::class.java) { VaultKeys.copy(this, store, "b", dir) }
        lock()
        assertThrows(IOException::class.java) { setPass("new") }
        assertEquals(stored, store.values)
        assertFalse(VaultKeys.isSame("a", "b"), "locked vaults")
    }

    @Test
    fun copiedKeyOpensWithSamePassword() {
        setPass("1234")
        VaultKeys.copy(this, store, "a", File(root, "b"))
        assertTrue(VaultKeys.isSame("a", "b"))
        VaultKeys.delete(this, store, "a")
        lock()
        assertEquals(setOf("vault_key_b"), store.values.keys)
        assertTrue(unlock("1234", "b"))
    }
}
