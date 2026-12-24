package com.github.kr328.clash.service.backup

import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * A backup on disk: a zip, in the open or behind a password.
 *
 * With a password: the magic, the rounds of PBKDF2-HMAC-SHA256 (4 bytes), a salt
 * (16 bytes), then the zip in pieces of [PIECE] bytes, each sealed with
 * AES-256-GCM. The nonce counts the pieces and marks the last one, so pieces
 * cannot be moved, left out or cut off unseen. The salt makes the key new for
 * every file, so no nonce is used twice with one key.
 */
object BackupFile {
    class WrongPasswordException : IOException("Wrong password or damaged backup")
    class NotBackupException(cause: Throwable? = null) : IOException("Not a backup of this app", cause)

    private val MAGIC = "CMFABAK1".toByteArray()
    private const val SALT = 16
    private const val TAG = 16
    private const val PIECE = 64 * 1024
    private const val ROUNDS = 310_000
    private const val MAX_ROUNDS = 5_000_000

    /** Limits for what is unpacked, far above any real backup. */
    private const val MAX_ENTRIES = 10_000
    private const val MAX_BYTES = 512L * 1024 * 1024

    fun isEncrypted(file: File): Boolean {
        val head = ByteArray(MAGIC.size)

        return file.inputStream().use { it.readFully(head) == head.size } && head.contentEquals(MAGIC)
    }

    /** Packs [root]; an empty [password] leaves the zip readable to anyone. */
    fun pack(root: File, output: OutputStream, password: String) {
        val stream = if (password.isEmpty()) output else SealingStream(output, password)

        ZipOutputStream(stream).use { zip ->
            root.walkTopDown().filter { it.isFile }.sorted().forEach { file ->
                zip.putNextEntry(ZipEntry(file.relativeTo(root).invariantSeparatorsPath))
                file.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
    }

    /** Unpacks into the empty directory [root], and nowhere outside it. */
    fun unpack(file: File, root: File, password: String) {
        val base = root.canonicalFile

        file.inputStream().buffered().use { raw ->
            val source = if (isEncrypted(file)) OpeningStream(raw, password) else raw

            try {
                var entries = 0
                var bytes = 0L

                ZipInputStream(source).use { zip ->
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        val target = File(base, entry.name).canonicalFile

                        if (!target.path.startsWith(base.path + File.separator)) throw NotBackupException()
                        if (++entries > MAX_ENTRIES) throw NotBackupException()
                        if (entry.isDirectory) continue

                        target.parentFile!!.mkdirs()
                        target.outputStream().use { out ->
                            val buffer = ByteArray(PIECE)

                            while (true) {
                                val read = zip.read(buffer)

                                if (read < 0) break

                                bytes += read
                                if (bytes > MAX_BYTES) throw NotBackupException()

                                out.write(buffer, 0, read)
                            }
                        }
                    }
                    // The rest, so that a backup cut short is noticed.
                    source.readBytesAndForget()
                }
                if (entries == 0) throw NotBackupException()
            } catch (e: WrongPasswordException) {
                throw e
            } catch (e: NotBackupException) {
                throw e
            } catch (e: java.util.zip.ZipException) {
                throw NotBackupException(e)
            } catch (e: EOFException) {
                throw NotBackupException(e)
            }
        }
    }

    private fun InputStream.readBytesAndForget() {
        val buffer = ByteArray(8192)

        while (read(buffer) >= 0) Unit
    }

    /** Reads until [buffer] is full or the end; says how much there was. */
    private fun InputStream.readFully(buffer: ByteArray): Int {
        var offset = 0

        while (offset < buffer.size) {
            val read = read(buffer, offset, buffer.size - offset)

            if (read < 0) break

            offset += read
        }

        return offset
    }

    private fun keyOf(password: String, salt: ByteArray, rounds: Int): SecretKeySpec {
        val spec = PBEKeySpec(password.toCharArray(), salt, rounds, 256)

        try {
            return SecretKeySpec(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded, "AES")
        } finally {
            spec.clearPassword()
        }
    }

    private fun cipher(mode: Int, key: SecretKeySpec, index: Int, last: Boolean): Cipher {
        val nonce = ByteBuffer.allocate(12).putInt(4, index).put(8, if (last) 1 else 0).array()

        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, key, GCMParameterSpec(TAG * 8, nonce))
        }
    }

    private class SealingStream(private val output: OutputStream, password: String) : OutputStream() {
        private val piece = ByteArray(PIECE)
        private var filled = 0
        private var index = 0
        private var closed = false
        private val key: SecretKeySpec

        init {
            val salt = ByteArray(SALT).also(SecureRandom()::nextBytes)

            output.write(MAGIC)
            output.write(ByteBuffer.allocate(4).putInt(ROUNDS).array())
            output.write(salt)

            key = keyOf(password, salt, ROUNDS)
        }

        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) {
            var offset = off
            var left = len

            while (left > 0) {
                // Only when more follows, so that the last piece is known as such.
                if (filled == PIECE) seal(false)

                val count = minOf(left, PIECE - filled)

                b.copyInto(piece, filled, offset, offset + count)
                filled += count
                offset += count
                left -= count
            }
        }

        private fun seal(last: Boolean) {
            output.write(cipher(Cipher.ENCRYPT_MODE, key, index++, last).doFinal(piece, 0, filled))
            filled = 0
        }

        override fun close() {
            if (closed) return

            closed = true
            seal(true)
            output.close()
        }
    }

    private class OpeningStream(input: InputStream, password: String) : InputStream() {
        private val input = DataInputStream(input)
        private val sealed = ByteArray(PIECE + TAG)
        private var ahead: Int
        private var piece = ByteArray(0)
        private var offset = 0
        private var index = 0
        private var ended = false
        private val key: SecretKeySpec

        init {
            this.input.skipFully(MAGIC.size)

            val rounds = this.input.readInt()
            val salt = ByteArray(SALT).also(this.input::readFully)

            if (rounds !in 1..MAX_ROUNDS) throw NotBackupException()

            key = keyOf(password, salt, rounds)
            ahead = this.input.read()
        }

        private fun DataInputStream.skipFully(count: Int) = readFully(ByteArray(count))

        /** Opens the next piece; the byte after it tells whether it is the last. */
        private fun next(): Boolean {
            if (ended) return false
            if (ahead < 0) throw WrongPasswordException()

            sealed[0] = ahead.toByte()

            val rest = ByteArray(sealed.size - 1)
            val size = 1 + (input as InputStream).readFully(rest)

            rest.copyInto(sealed, 1, 0, size - 1)
            ahead = input.read()
            ended = ahead < 0

            try {
                piece = cipher(Cipher.DECRYPT_MODE, key, index++, ended).doFinal(sealed, 0, size)
            } catch (e: GeneralSecurityException) {
                throw WrongPasswordException()
            }
            offset = 0

            return true
        }

        override fun read(): Int {
            val one = ByteArray(1)

            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            while (offset == piece.size) if (!next()) return -1

            val count = minOf(len, piece.size - offset)

            piece.copyInto(b, off, offset, offset + count)
            offset += count

            return count
        }

        override fun close() = input.close()
    }
}
