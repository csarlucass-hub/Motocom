package br.cesar.motocomm

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Equalizador de 3 faixas (graves, médios, agudos) + ganho.
 * Filtros "biquad" clássicos (RBJ Audio EQ Cookbook).
 */
class Equalizer(private val sampleRate: Int) {

    private class Biquad {
        var b0 = 1.0; var b1 = 0.0; var b2 = 0.0; var a1 = 0.0; var a2 = 0.0
        private var x1 = 0.0; private var x2 = 0.0; private var y1 = 0.0; private var y2 = 0.0

        fun set(nb0: Double, nb1: Double, nb2: Double, na0: Double, na1: Double, na2: Double) {
            b0 = nb0 / na0; b1 = nb1 / na0; b2 = nb2 / na0; a1 = na1 / na0; a2 = na2 / na0
        }

        fun process(x: Double): Double {
            val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1; x1 = x; y2 = y1; y1 = y
            return y
        }
    }

    private val low = Biquad()
    private val mid = Biquad()
    private val high = Biquad()
    private var gain = 1.0
    private var builtFor = -1

    /** Recalcula os filtros quando o usuário mexe nos controles. */
    fun update(bassDb: Int, midDb: Int, trebleDb: Int, gainDb: Int, version: Int) {
        if (version == builtFor) return
        builtFor = version
        val nyquistSafe = sampleRate / 2.0 * 0.8
        lowShelf(low, 250.0, bassDb.toDouble())
        peaking(mid, 1000.0, 0.9, midDb.toDouble())
        highShelf(high, minOf(3000.0, nyquistSafe), trebleDb.toDouble())
        gain = 10.0.pow(gainDb / 20.0)
    }

    /** Aplica no bloco de áudio (no lugar), com limitador para não estourar. */
    fun process(samples: ShortArray, n: Int = samples.size) {
        for (i in 0 until n) {
            var v = samples[i].toDouble()
            v = low.process(v)
            v = mid.process(v)
            v = high.process(v)
            v *= gain
            samples[i] = softClip(v)
        }
    }

    private fun softClip(v: Double): Short {
        val limit = 30000.0
        val out = when {
            v > limit -> limit + (v - limit) / (1 + (v - limit) / 2767.0)
            v < -limit -> -limit + (v + limit) / (1 - (v + limit) / 2767.0)
            else -> v
        }
        return out.coerceIn(-32767.0, 32767.0).toInt().toShort()
    }

    private fun lowShelf(f: Biquad, f0: Double, db: Double) {
        val a = 10.0.pow(db / 40.0)
        val w0 = 2 * PI * f0 / sampleRate
        val c = cos(w0)
        val alpha = sin(w0) / 2 * sqrt(2.0)
        val s = 2 * sqrt(a) * alpha
        f.set(
            a * ((a + 1) - (a - 1) * c + s),
            2 * a * ((a - 1) - (a + 1) * c),
            a * ((a + 1) - (a - 1) * c - s),
            (a + 1) + (a - 1) * c + s,
            -2 * ((a - 1) + (a + 1) * c),
            (a + 1) + (a - 1) * c - s
        )
    }

    private fun highShelf(f: Biquad, f0: Double, db: Double) {
        val a = 10.0.pow(db / 40.0)
        val w0 = 2 * PI * f0 / sampleRate
        val c = cos(w0)
        val alpha = sin(w0) / 2 * sqrt(2.0)
        val s = 2 * sqrt(a) * alpha
        f.set(
            a * ((a + 1) + (a - 1) * c + s),
            -2 * a * ((a - 1) + (a + 1) * c),
            a * ((a + 1) + (a - 1) * c - s),
            (a + 1) - (a - 1) * c + s,
            2 * ((a - 1) - (a + 1) * c),
            (a + 1) - (a - 1) * c - s
        )
    }

    private fun peaking(f: Biquad, f0: Double, q: Double, db: Double) {
        val a = 10.0.pow(db / 40.0)
        val w0 = 2 * PI * f0 / sampleRate
        val c = cos(w0)
        val alpha = sin(w0) / (2 * q)
        f.set(1 + alpha * a, -2 * c, 1 - alpha * a, 1 + alpha / a, -2 * c, 1 - alpha / a)
    }
}
