package com.github.kr328.clash.service

import com.github.kr328.clash.service.backup.BackupFile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Random
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class BackupFileTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var source: File
    private lateinit var file: File

    @Before
    fun setUp() {
        source = folder.newFolder("source")
        file = folder.newFile("backup")

        source.resolve("a.json").writeText("""{"password":"made-up-secret"}""")
        source.resolve("profiles/x").mkdirs()
        // Not to be compressed, and longer than some pieces.
        source.resolve("profiles/x/rules.mrs").writeBytes(ByteArray(300_000).also(Random(1)::nextBytes))
    }

    private fun pack(password: String) = file.outputStream().use { BackupFile.pack(source, it, password) }

    private fun unpack(password: String, from: File = file): File =
        folder.newFolder().also { BackupFile.unpack(from, it, password) }

    private fun assertSame(root: File) {
        assertEquals(source.resolve("a.json").readText(), root.resolve("a.json").readText())
        assertArrayEquals(
            source.resolve("profiles/x/rules.mrs").readBytes(),
            root.resolve("profiles/x/rules.mrs").readBytes()
        )
    }

    @Test
    fun comesBackWithThePassword() {
        pack("correct horse 密码")

        assertTrue(BackupFile.isEncrypted(file))
        assertFalse(String(file.readBytes(), Charsets.ISO_8859_1).contains("made-up-secret"))
        assertFalse(String(file.readBytes(), Charsets.ISO_8859_1).contains("a.json"))
        assertSame(unpack("correct horse 密码"))
    }

    @Test
    fun comesBackWithoutOne() {
        pack("")

        assertFalse(BackupFile.isEncrypted(file))
        assertSame(unpack(""))
    }

    @Test
    fun refusesAWrongPassword() {
        pack("one")

        assertThrows(BackupFile.WrongPasswordException::class.java) { unpack("two") }
        assertThrows(BackupFile.WrongPasswordException::class.java) { unpack("") }
    }

    @Test
    fun noticesEveryChange() {
        pack("one")

        val whole = file.readBytes()
        val header = 8 + 4 + 16
        val piece = 64 * 1024 + 16

        fun damaged(bytes: ByteArray) {
            val other = folder.newFile().also { it.writeBytes(bytes) }

            assertThrows(BackupFile.WrongPasswordException::class.java) { unpack("one", other) }
        }

        damaged(whole.copyOf().also { it[header + 10] = (it[header + 10] + 1).toByte() })
        // Cut off between two pieces, and in the middle of one.
        damaged(whole.copyOf(header + piece))
        damaged(whole.copyOf(whole.size - 5))
        // Two pieces in each other's place.
        damaged(
            whole.copyOfRange(0, header) + whole.copyOfRange(header + piece, header + 2 * piece) +
                    whole.copyOfRange(header, header + piece) + whole.copyOfRange(header + 2 * piece, whole.size)
        )
    }

    /** As automatic backups are: the password was there once, and only its key later. */
    @Test
    fun comesBackWithThePasswordOfAKeptKey() {
        val made = BackupFile.Key.of("correct horse 密码")
        val kept = BackupFile.Key(made.secret.copyOf(), made.salt.copyOf(), made.rounds)
        val again = folder.newFile()

        file.outputStream().use { BackupFile.pack(source, it, kept) }
        again.outputStream().use { BackupFile.pack(source, it, kept) }

        assertTrue(BackupFile.isEncrypted(file))
        assertFalse(String(file.readBytes(), Charsets.ISO_8859_1).contains("a.json"))
        assertSame(unpack("correct horse 密码"))
        assertSame(unpack("correct horse 密码", again))
        assertThrows(BackupFile.WrongPasswordException::class.java) { unpack("other") }

        // The same content under the same password, and no two pieces alike.
        val header = 8 + 4 + 16 + 16
        assertFalse(
            file.readBytes().copyOfRange(header, header + 64).contentEquals(
                again.readBytes().copyOfRange(header, header + 64)
            )
        )

        val changed = folder.newFile()
        changed.writeBytes(file.readBytes().also { it[header - 1] = (it[header - 1] + 1).toByte() })
        assertThrows(BackupFile.WrongPasswordException::class.java) { unpack("correct horse 密码", changed) }
    }

    @Test
    fun comesBackWithoutAKey() {
        file.outputStream().use { BackupFile.pack(source, it, null as BackupFile.Key?) }

        assertFalse(BackupFile.isEncrypted(file))
        assertSame(unpack(""))
    }

    @Test
    fun refusesOtherFiles() {
        file.writeText("proxies: []")
        assertThrows(BackupFile.NotBackupException::class.java) { unpack("") }

        file.writeText("")
        assertThrows(BackupFile.NotBackupException::class.java) { unpack("") }
    }

    @Test
    fun staysInItsDirectory() {
        ZipOutputStream(file.outputStream()).use {
            it.putNextEntry(ZipEntry("../outside.txt"))
            it.write(1)
            it.closeEntry()
        }

        assertThrows(BackupFile.NotBackupException::class.java) { unpack("") }
        assertFalse(folder.root.resolve("outside.txt").exists())
    }
}
