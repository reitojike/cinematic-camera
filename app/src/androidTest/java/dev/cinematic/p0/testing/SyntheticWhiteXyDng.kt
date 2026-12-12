package dev.cinematic.p0.testing

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToLong
import org.json.JSONObject

/**
 * Public non-photographic 32x24 Bayer DNG for the AsShotWhiteXY compatibility route.
 * All metadata is invented for tests. Ported from the retired DngAsShotWhiteXyTest fixture()
 * (removed with the old NativeDngDecoder JNI); only the return type (bytes instead of a temp
 * file) and the neutral argument (oracle AsShotNeutral values used as-is) changed.
 */
internal object SyntheticWhiteXyDng {
    data class Tag(val id: Int, val type: Int, val count: Int, val bytes: ByteArray, val offset: Int? = null)

    fun replace(tags: MutableList<Tag>, id: Int, change: (Tag) -> Tag) {
        val index = tags.indexOfFirst { it.id == id }; tags[index] = change(tags[index])
    }
    fun ascii(id: Int, value: String): Tag {
        val bytes = (value + '\u0000').toByteArray(Charsets.UTF_8)
        return Tag(id, 2, bytes.size, bytes)
    }
    fun shorts(id: Int, vararg values: Int, order: ByteOrder) = Tag(id, 3, values.size,
        ByteBuffer.allocate(values.size * 2).order(order).apply { values.forEach { putShort(it.toShort()) } }.array())
    fun long(id: Int, value: Int, order: ByteOrder) =
        Tag(id, 4, 1, ByteBuffer.allocate(4).order(order).putInt(value).array())
    fun rational(id: Int, values: List<Double>, signed: Boolean, order: ByteOrder) = Tag(id, if (signed) 10 else 5, values.size,
        ByteBuffer.allocate(values.size * 8).order(order).apply {
            values.forEach { putInt((it * 1_000_000).roundToLong().toInt()); putInt(1_000_000) }
        }.array())

    /**
     * Without [neutral] the file carries AsShotWhiteXY (50729) and no AsShotNeutral, so the product
     * enters the WhiteXY compatibility route. With [neutral] it carries AsShotNeutral (50728) with those
     * exact values instead and uses LibRaw's camera WB route.
     */
    fun fixture(
        x: Double = .3457, y: Double = .3585, neutral: List<Double>? = null,
        third: Boolean = false, signature: String? = null, identityCalibration: Boolean = false,
        bigEndian: Boolean = false, ambiguousIfd: Boolean = false, metadata: JSONObject? = null,
        mutate: (MutableList<Tag>, ByteOrder) -> Unit = { _, _ -> },
    ): ByteArray {
        val order = if (bigEndian) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN
        fun short(id: Int, vararg values: Int) = shorts(id, *values, order = order)
        fun uint(id: Int, value: Int) = long(id, value, order)
        fun ratios(id: Int, values: List<Double>, signed: Boolean = true) = rational(id, values, signed, order)
        fun values(name: String, fallback: List<Double>): List<Double> = if (metadata?.has(name) == true) {
            val array = metadata.getJSONArray(name)
            (0 until array.length()).map { array.getDouble(it) }
        } else fallback
        val identity = List(9) { if (it % 4 == 0) 1.0 else 0.0 }
        val tags = mutableListOf(
            uint(256, 32), uint(257, 24), short(258, 16), short(259, 1), short(262, 32803),
            ascii(271, "Synthetic"), ascii(272, "WhiteXY fixture"), uint(273, 0), short(274, 1), short(277, 1), uint(278, 24), uint(279, 1536),
            short(33421, 2, 2), Tag(33422, 1, 4, byteArrayOf(0, 1, 1, 2)), Tag(50706, 1, 4, byteArrayOf(1, 6, 0, 0)),
            short(50713, 1, 1), uint(50714, 64), uint(50717, 4095),
            ratios(50721, values("cm1", listOf(.78, -.12, -.06, -.2, 1.1, .08, .01, -.05, .82))),
            ratios(50722, values("cm2", listOf(.9, -.18, -.08, -.15, 1.05, .05, .02, -.08, .95))),
            ratios(50723, values("cc1", if (identityCalibration) identity else listOf(1.02, .01, 0.0, -.01, .99, .02, 0.0, .01, 1.03))),
            ratios(50724, values("cc2", if (identityCalibration) identity else listOf(.98, .02, .01, .01, 1.01, -.01, .02, 0.0, 1.04))),
            ratios(50727, values("ab", listOf(1.1, .95, 1.05)), false),
            short(50778, values("illum1", listOf(17.0)).single().toInt()), short(50779, values("illum2", listOf(21.0)).single().toInt()),
        )
        tags += if (neutral == null) ratios(50729, values("white_xy", listOf(x, y)), false) else ratios(50728, neutral, false)
        if (signature != null) { tags += ascii(50931, signature); tags += ascii(50932, signature) }
        if (third) {
            tags += short(52529, 23)
            tags += ratios(52530, identity)
            tags += ratios(52531, identity)
        }
        if (ambiguousIfd) tags += uint(330, 0)
        mutate(tags, order)
        tags.sortBy { it.id }
        val start = 8 + 2 + tags.size * 12 + 4
        val subIfd = start + tags.sumOf { if (it.bytes.size > 4) it.bytes.size else 0 }
        val rawOffset = subIfd + if (ambiguousIfd) 34 else 0
        val buffer = ByteBuffer.allocate(rawOffset + 1536).order(order)
        val marker = if (bigEndian) 'M' else 'I'
        buffer.put(marker.code.toByte()).put(marker.code.toByte()).putShort(42).putInt(8).putShort(tags.size.toShort())
        var extra = start
        for (tag in tags) {
            buffer.putShort(tag.id.toShort()).putShort(tag.type.toShort()).putInt(tag.count)
            when {
                tag.offset != null -> buffer.putInt(tag.offset)
                tag.id == 273 -> buffer.putInt(rawOffset)
                tag.id == 330 -> buffer.putInt(subIfd)
                tag.bytes.size <= 4 -> { buffer.put(tag.bytes); repeat(4 - tag.bytes.size) { buffer.put(0) } }
                else -> { buffer.putInt(extra); System.arraycopy(tag.bytes, 0, buffer.array(), extra, tag.bytes.size); extra += tag.bytes.size }
            }
        }
        buffer.putInt(0)
        if (ambiguousIfd) {
            buffer.position(subIfd)
            buffer.putShort(1).putShort(50729.toShort()).putShort(5).putInt(2).putInt(subIfd + 18).putInt(0)
            buffer.putInt(3457).putInt(10000).putInt(3585).putInt(10000)
        }
        buffer.position(rawOffset)
        repeat(24) { row -> repeat(32) { col -> buffer.putShort((164 + (col * 65 + row * 25) % 3500).toShort()) } }
        return buffer.array()
    }
}
