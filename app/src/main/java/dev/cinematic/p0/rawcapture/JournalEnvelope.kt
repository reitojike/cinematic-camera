package dev.cinematic.p0.rawcapture

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.security.MessageDigest

/** The legacy journal frame: two big-endian header ints and a SHA-256 trailer over header and body. */
internal object JournalEnvelope {
    private const val TRAILER_BYTES = 32

    fun writeHeader(output: DataOutputStream, magic: Int, version: Int) {
        output.writeInt(magic)
        output.writeInt(version)
    }

    fun readHeader(
        input: DataInputStream,
        magic: Int,
        versions: IntRange,
        invalidMagic: String,
        unsupportedVersion: String = invalidMagic,
        unsupportedVersionError: (String) -> IOException = ::IOException,
    ): Int {
        if (input.readInt() != magic) throw IOException(invalidMagic)
        val version = input.readInt()
        if (version !in versions) throw unsupportedVersionError(unsupportedVersion)
        return version
    }

    fun requireCapacity(size: Int, maxBytes: Int, tooLarge: () -> Exception) {
        if (size > maxBytes) throw tooLarge()
    }

    fun seal(payload: ByteArray, maxBytes: Int, tooLarge: () -> Exception): ByteArray {
        requireCapacity(payload.size + TRAILER_BYTES, maxBytes, tooLarge)
        return seal(payload)
    }

    fun seal(payload: ByteArray): ByteArray = payload + digest(payload)

    fun open(
        encoded: ByteArray,
        maxBytes: Int,
        invalidLength: String,
        checksumMismatch: String,
        minBytes: Int = TRAILER_BYTES + 1,
    ): ByteArray {
        if (encoded.size !in minBytes..maxBytes) throw IOException(invalidLength)
        val payload = encoded.copyOf(encoded.size - TRAILER_BYTES)
        val trailer = encoded.copyOfRange(payload.size, encoded.size)
        if (!MessageDigest.isEqual(trailer, digest(payload))) throw IOException(checksumMismatch)
        return payload
    }

    private fun digest(payload: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(payload)
}
