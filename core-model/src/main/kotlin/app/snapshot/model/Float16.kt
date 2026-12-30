package app.snapshot.model

/**
 * IEEE-754 binary16 (FP16) conversion helpers for compact L2-normalized embedding storage.
 * Pure Kotlin so :core-model and :core-engine run identically on JVM and Android ART.
 */
object Float16 {
    fun floatToHalf(value: Float): Short {
        val bits = java.lang.Float.floatToRawIntBits(value)
        val sign = (bits ushr 16) and 0x8000
        var exp = ((bits ushr 23) and 0xFF) - 127 + 15
        var mant = bits and 0x007FFFFF

        if (exp <= 0) {
            if (exp < -10) return sign.toShort()
            mant = mant or 0x00800000
            val shift = 14 - exp
            var halfMant = mant ushr shift
            if (((mant ushr (shift - 1)) and 1) != 0) {
                halfMant += 1
            }
            return (sign or halfMant).toShort()
        } else if (exp == 0xFF - 127 + 15) {
            return if (mant == 0) {
                (sign or 0x7C00).toShort() // Inf
            } else {
                (sign or 0x7E00 or (mant ushr 13)).toShort() // NaN
            }
        } else if (exp >= 31) {
            return (sign or 0x7C00).toShort() // Overflow -> Inf
        }

        // Round-to-nearest
        mant += 0x00001000
        if ((mant and 0x00800000) != 0) {
            mant = 0
            exp += 1
            if (exp >= 31) return (sign or 0x7C00).toShort()
        }
        return (sign or (exp shl 10) or (mant ushr 13)).toShort()
    }

    fun halfToFloat(half: Short): Float {
        val h = half.toInt() and 0xFFFF
        val sign = (h and 0x8000) shl 16
        val exp = (h ushr 10) and 0x1F
        val mant = h and 0x03FF

        val outBits = when (exp) {
            0 -> {
                if (mant == 0) {
                    sign
                } else {
                    var m = mant
                    var e = 127 - 14
                    while ((m and 0x0400) == 0) {
                        m = m shl 1
                        e -= 1
                    }
                    m = m and 0x03FF
                    sign or (e shl 23) or (m shl 13)
                }
            }
            31 -> {
                sign or 0x7F800000 or (mant shl 13)
            }
            else -> {
                sign or ((exp + (127 - 15)) shl 23) or (mant shl 13)
            }
        }
        return java.lang.Float.intBitsToFloat(outBits)
    }

    fun encodeNormalized(src: FloatArray): ShortArray {
        var sumSq = 0.0
        for (v in src) sumSq += v.toDouble() * v.toDouble()
        val invNorm = if (sumSq > 1e-12) (1.0 / kotlin.math.sqrt(sumSq)).toFloat() else 0f
        return ShortArray(src.size) { i -> floatToHalf(src[i] * invNorm) }
    }

    fun dotFp16(a: ShortArray, b: ShortArray): Float {
        val n = minOf(a.size, b.size)
        var acc = 0f
        for (i in 0 until n) {
            acc += halfToFloat(a[i]) * halfToFloat(b[i])
        }
        return acc
    }
}
