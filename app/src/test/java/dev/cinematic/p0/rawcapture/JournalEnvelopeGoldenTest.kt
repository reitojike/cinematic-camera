package dev.cinematic.p0.rawcapture

import dev.cinematic.p0.jpegrender.original.Original24Request
import dev.cinematic.p0.raw.PhotoAdjustments
import java.io.IOException
import java.security.MessageDigest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** Binary fixtures frozen on 86995538 before the envelope refactor. */
class JournalEnvelopeGoldenTest {
    private val fingerprint = OriginalFingerprint(3, "a".repeat(64))
    private val token = "b".repeat(32)
    private val source = SharedOriginalReference("content://test/original/1", fingerprint, OriginalGrant.APP_OWNED)
    private val recipe = RenderRecipeSnapshot("test-recipe-v1", "synthetic")
    private val auto = AutoDevelopRequest("capture", 1, source, recipe, "test-renderer-v1",
        2, 2, AutoRenderQuality.FINAL_ORIGINAL, RenderedFaceState.VERIFIED_NONE,
        RenderedExposureState.SUPPORTED, AutoInputProfile.SUPPORTED)
    private val capture = CaptureReceipt("capture", 1, setOf(RawOutput.DNG), mapOf(RawOutput.DNG to 3L),
        CaptureReceiptPhase.FILES_RECEIVED, fingerprint)

    private val jpegRequest = RenderedJpegRequest("capture", 1, source, recipe, JpegOutputDescription(2, 2, 1, "sRGB", 3))
    private val stageClear = CompletedRender(jpegRequest, auto.rendererContract, RenderedResultKind.COMPLETE_STAGE_CLEAR,
        RenderedFaceState.VERIFIED_NONE, RenderedExposureState.SUPPORTED)
    private fun jpeg(render: JpegPublicationRender) =
        JpegPublicationRecord(JpegPublicationTarget(render.request.captureId, 1, token), render, fingerprint)
    private val dng = DngPublicationRecord(DngPublicationTarget("capture", token), 1, fingerprint,
        DngPublicationPhase.ROW_RECORDED, "content://media/external_primary/images/media/1")
    private val imported = DngImportRecord(DngImportTarget("import-1", token), source.uri, fingerprint,
        DngImportGrant.SESSION_ONLY)

    @Test fun captureVersions() {
        // capture-v3-no-intent.bin is capture-v3.bin truncated at its develop-intent flag with the flag
        // cleared and the digest recomputed: the exact bytes the former encoder wrote without an intent.
        roundTrip("capture-v3-no-intent", capture, CaptureReceiptCodec::encode, CaptureReceiptCodec::decode, ::captureFields)
        // Receipts frozen with a retired capture-time develop intent stay readable; only the intent is dropped.
        readOnly("capture-v3", capture, CaptureReceiptCodec::decode, ::captureFields)
        readOnly("capture-v4", capture, CaptureReceiptCodec::decode, ::captureFields)
        listOf("capture-v3", "capture-v4").forEach { legacy ->
            assertArrayEquals(legacy, fixture("capture-v3-no-intent"),
                CaptureReceiptCodec.encode(CaptureReceiptCodec.decode(fixture(legacy))))
        }
        reject("capture-v1", CaptureReceiptCodec::decode, "Unsupported capture journal version")
        reject("capture-v2", CaptureReceiptCodec::decode, "Unsupported capture journal version")
        boundaries("capture", CaptureReceiptCodec::decode,
            "Invalid capture journal length", "Capture journal checksum mismatch",
            "Unsupported capture journal version", "Invalid capture journal magic", trailing = "Trailing capture receipt data")
    }

    @Test fun jpegVersions() {
        val completed = syntheticOriginalCompletion(jpegRequest, auto.rendererContract, token, fingerprint)
        val adjustments = PhotoAdjustments.NONE
        val trialRequest = jpegRequest.copy(captureId = "TRIAL24_capture", recipe = ManualOriginal24Render.recipe(.5, adjustments))
        val trial = ManualOriginal24Render(trialRequest, OriginalRasterGeometry(2, 2, 1, 2, 2, true),
            fingerprint, .5, -.25, adjustments)
        roundTrip("jpeg-v1", jpeg(stageClear), JpegPublicationCodec::encode, JpegPublicationCodec::decode)
        readOnly("jpeg-legacy-v1", jpeg(stageClear).copy(revision = 7), JpegPublicationCodec::decode)
        roundTrip("jpeg-v2", jpeg(completed), JpegPublicationCodec::encode, JpegPublicationCodec::decode)
        roundTrip("jpeg-v3", jpeg(trial), JpegPublicationCodec::encode, JpegPublicationCodec::decode)
        fun sizedJpeg(payload: String) = jpeg(wideOriginalCompletion(payload))
        val jpegPayload = limitPayload(1061)
        roundTripAtLimit("jpeg", sizedJpeg(jpegPayload),
            JpegPublicationCodec::encode, JpegPublicationCodec::decode)
        assertTooLarge(JpegPublicationTooLarge::class.java, "JPEG journal too large") {
            JpegPublicationCodec.encode(sizedJpeg(jpegPayload + "x"))
        }
        boundaries("jpeg", JpegPublicationCodec::decode,
            "Invalid JPEG journal length", "JPEG journal checksum mismatch", "Unknown JPEG journal schema")
    }

    @Test fun autoDevelopVersions() {
        // auto-v2-manual.bin is auto-v2.bin with only the quality ordinal changed from FINAL_ORIGINAL (0) to
        // MANUAL_BOUNDED_1024_PRELIMINARY (2) and the digest recomputed: the v2 layout interactive records keep.
        roundTrip("auto-v2-manual", AutoDevelopRecord(auto.copy(quality = AutoRenderQuality.MANUAL_BOUNDED_1024_PRELIMINARY)),
            AutoDevelopCodec::encode, AutoDevelopCodec::decode)
        // Records of the removed automatic path are no longer read; the frozen bytes stay as rejection fixtures.
        // Without the v3 original evidence, a v2 record cannot reach the 4096-byte envelope limit.
        reject("auto-v1", AutoDevelopCodec::decode, "Unknown auto-develop schema")
        reject("auto-v3", AutoDevelopCodec::decode, "Unknown auto-develop schema")
        reject("auto-at-limit", AutoDevelopCodec::decode, "Unknown auto-develop schema", expectedSize = 4096)
        reject("auto-v2", AutoDevelopCodec::decode, "Reserved auto-develop quality")
        boundaries("auto", AutoDevelopCodec::decode,
            "Invalid auto-develop journal length", "Auto-develop checksum mismatch", "Unknown auto-develop schema")
    }

    @Test fun dngPublicationVersions() {
        roundTrip("dng-v2", dng, DngPublicationCodec::encode, DngPublicationCodec::decode)
        reject("dng-v1", DngPublicationCodec::decode, "Unsupported publication journal version")
        boundaries("dng", DngPublicationCodec::decode,
            "Invalid publication journal length", "Publication journal checksum mismatch", "Unsupported publication journal version", "Unknown publication journal format", trailing = "Trailing publication journal data")
    }

    @Test fun dngImportVersionAndEncodeLimit() {
        val v1 = roundTrip("import-v1", imported, DngImportCodec::encode, DngImportCodec::decode)
        val atLimit = imported.copy(sourceUri = source.uri + "x".repeat(4096 - v1.size))
        roundTripAtLimit("import", atLimit, DngImportCodec::encode, DngImportCodec::decode)
        boundaries("import", DngImportCodec::decode,
            "Invalid import length", "Import checksum mismatch", "Unknown import format")
        assertTooLarge(IllegalArgumentException::class.java, "Import metadata too large") {
            DngImportCodec.encode(atLimit.copy(sourceUri = atLimit.sourceUri + "x"))
        }
    }

    @Test fun manualAttemptVersion() {
        val request = Original24Request(ManualOriginal24Requests.identity(source), 1, source, .7)
        val record = ManualOriginal24AttemptRecord(request, 1, ManualOriginal24AttemptPhase.STARTED)
        roundTrip("attempt-v1", record, ManualOriginal24AttemptCodec::encode, ManualOriginal24AttemptCodec::decode)
        boundaries("attempt", ManualOriginal24AttemptCodec::decode,
            "Invalid manual attempt length", "Manual attempt checksum mismatch", "Unknown manual attempt schema", trailing = "Noncanonical manual attempt")
    }

    private fun wideOriginalCompletion(payload: String): CompletedRender {
        val policy = RenderPolicyVersion("p".repeat(64), 1)
        val prefix = "content://test/"
        val request = RenderedJpegRequest("c".repeat(64), 1,
            source.copy(uri = prefix + "\uD83D\uDE00".repeat((1024 - prefix.length) / 4)),
            RenderRecipeSnapshot("s".repeat(64), payload), jpegRequest.output)
        return syntheticOriginalCompletion(request, "r".repeat(64), token, fingerprint,
            OriginalRenderDeclaration(policy, policy, policy, policy, -4.0, 4.0))
    }

    // Java's modified UTF-8 writes a NUL in two bytes and an ASCII letter in one.
    private fun limitPayload(modifiedUtfBytes: Int): String =
        "\u0000".repeat(modifiedUtfBytes / 2) + "x".repeat(modifiedUtfBytes % 2)

    private fun <E : Exception> assertTooLarge(type: Class<E>, message: String, encode: () -> ByteArray) {
        val failure = assertThrows(type) { encode() }
        assertEquals(type, failure.javaClass)
        assertEquals(message, failure.message)
    }

    @Test fun legacyCaptureIntentFramingIsStillChecked() {
        val payload = fixture("capture-v3").let { it.copyOf(it.size - 32) }
        val flag = 8 + 1 + "capture".length + 8 + 1 + 1 + 8 + 8 + 1 + 32 // Frozen intent flag offset.
        fun mutated(offset: Int, value: Int) = payload.copyOf().also { it[offset] = value.toByte() }
            .let { it + MessageDigest.getInstance("SHA-256").digest(it) }
        listOf(
            mutated(flag, 2) to "Invalid capture develop intent flag",
            mutated(flag + 1, 1) to "Strict capture intent requires version four",
            mutated(flag + 1, 2) to "Unknown requested capture quality",
        ).forEach { (bytes, message) ->
            val failure = assertThrows(IOException::class.java) { CaptureReceiptCodec.decode(bytes) }
            assertEquals(IOException::class.java, failure.javaClass)
            assertEquals(message, failure.message)
        }
    }

    private fun captureFields(value: CaptureReceipt): List<Any?> = listOf(value.captureId, value.revision,
        value.expectedFormats, value.receivedBytes, value.phase, value.originalFingerprint)

    private fun <T> roundTrip(name: String, value: T, encode: (T) -> ByteArray, decode: (ByteArray) -> T,
        fields: (T) -> Any? = { it }): ByteArray {
        val encoded = encode(value)
        val golden = fixture(name)
        assertArrayEquals(name, golden, encoded)
        assertEquals(name, fields(value), fields(decode(golden)))
        return golden
    }

    private fun <T> readOnly(name: String, value: T, decode: (ByteArray) -> T, fields: (T) -> Any? = { it }) {
        assertEquals(name, fields(value), fields(decode(fixture(name))))
    }

    private fun <T> roundTripAtLimit(name: String, value: T, encode: (T) -> ByteArray, decode: (ByteArray) -> T) {
        assertEquals(4096, roundTrip("$name-at-limit", value, encode, decode).size)
    }

    private fun boundaries(name: String, decode: (ByteArray) -> Any?, length: String, checksum: String,
        version: String, magic: String = version, trailing: String? = null) {
        // Three formats use a checksummed body with padding to reach the envelope limit.
        // This verifies that the decoder reaches the body check at 4096 bytes.
        if (trailing != null) reject("$name-at-limit", decode, trailing, expectedSize = 4096)
        reject("$name-over-limit", decode, length, expectedSize = 4097)
        reject("$name-corrupt", decode, checksum)
        reject("$name-unknown-version", decode, version)
        reject("$name-wrong-magic", decode, magic)
    }

    private fun reject(name: String, decode: (ByteArray) -> Any?, message: String, expectedSize: Int? = null) {
        val bytes = fixture(name)
        expectedSize?.let { assertEquals(name, it, bytes.size) }
        val failure = assertThrows(name, IOException::class.java) { decode(bytes) }
        when (name) {
            "capture-v1", "capture-v2", "dng-v1", "capture-unknown-version", "dng-unknown-version" -> {
                assertEquals(UnrecoverableCaptureReason.UNSUPPORTED_JOURNAL_VERSION,
                    (failure as UnrecoverableCaptureException).reason)
            }
            else -> assertEquals(name, IOException::class.java, failure.javaClass)
        }
        assertEquals(name, message, failure.message)
    }

    private fun fixture(name: String): ByteArray =
        requireNotNull(javaClass.getResourceAsStream("/journal-golden/$name.bin")) { "Missing golden $name" }
            .use { it.readBytes() }
}
