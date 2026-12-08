package br.cesar.motocomm

/**
 * Compressão de voz G.711 μ-law (a mesma da telefonia).
 * Cada amostra de 16 bits vira 1 byte: metade do tráfego no Bluetooth,
 * com qualidade boa para voz.
 */
object MuLaw {
    private const val BIAS = 0x84
    private const val CLIP = 32635

    private val decodeTable = ShortArray(256) { decodeSlow(it) }

    fun encode(sample: Short): Byte {
        var s = sample.toInt()
        val sign = if (s < 0) 0x80 else 0
        if (s < 0) s = -s
        if (s > CLIP) s = CLIP
        s += BIAS
        var exponent = 7
        var mask = 0x4000
        while (exponent > 0 && (s and mask) == 0) {
            exponent--
            mask = mask shr 1
        }
        val mantissa = (s shr (exponent + 3)) and 0x0F
        return (sign or (exponent shl 4) or mantissa).inv().toByte()
    }

    fun decode(b: Byte): Short = decodeTable[b.toInt() and 0xFF]

    private fun decodeSlow(value: Int): Short {
        val u = value.inv() and 0xFF
        val sign = u and 0x80
        val exponent = (u shr 4) and 0x07
        val mantissa = u and 0x0F
        val s = (((mantissa shl 3) + BIAS) shl exponent) - BIAS
        return (if (sign != 0) -s else s).toShort()
    }
}
