package com.sjtu.classmic.dsp

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

class BiquadFilterTest {

    private fun measureSteadyStateSineGainDb(
        filter: BiquadFilter,
        freqHz: Double,
        sampleRate: Int,
        totalSeconds: Double = 1.0,
        skipSeconds: Double = 0.4
    ): Double {
        val totalSamples = (sampleRate * totalSeconds).toInt()
        val skipSamples = (sampleRate * skipSeconds).toInt()
        val input = FloatArray(totalSamples) { idx ->
            sin(2.0 * PI * freqHz * idx / sampleRate).toFloat()
        }
        val output = input.copyOf()
        filter.processInPlace(output)

        var inSq = 0.0
        var outSq = 0.0
        for (i in skipSamples until totalSamples) {
            inSq += input[i] * input[i]
            outSq += output[i] * output[i]
        }
        val count = (totalSamples - skipSamples).toDouble()
        val inRms = sqrt(inSq / count)
        val outRms = sqrt(outSq / count)
        return 20.0 * log10(outRms / inRms)
    }

    @Test
    fun butterworth100Hz_attenuates40HzMoreThan12dB_andPasses1kHzWithinHalfDb() {
        for (sampleRate in listOf(48_000, 16_000)) {
            val hpf40 = BiquadFilter.butterworthHighPass(100.0, sampleRate)
            val gain40Db = measureSteadyStateSineGainDb(hpf40, 40.0, sampleRate)
            assertTrue(
                "100 Hz HPF @ $sampleRate Hz should attenuate 40 Hz by > 12 dB, actual gain = $gain40Db dB",
                gain40Db < -12.0
            )

            val hpf1k = BiquadFilter.butterworthHighPass(100.0, sampleRate)
            val gain1kDb = measureSteadyStateSineGainDb(hpf1k, 1000.0, sampleRate)
            assertTrue(
                "100 Hz HPF @ $sampleRate Hz passband attenuation at 1 kHz should be < 0.5 dB, actual = $gain1kDb dB",
                abs(gain1kDb) < 0.5
            )
        }
    }

    @Test
    fun butterworth120Hz_attenuates40HzMoreThan12dB_andPasses1kHzWithinHalfDb() {
        for (sampleRate in listOf(48_000, 16_000)) {
            val hpf40 = BiquadFilter.butterworthHighPass(120.0, sampleRate)
            val gain40Db = measureSteadyStateSineGainDb(hpf40, 40.0, sampleRate)
            assertTrue(
                "120 Hz HPF @ $sampleRate Hz should attenuate 40 Hz by > 12 dB, actual gain = $gain40Db dB",
                gain40Db < -12.0
            )

            val hpf1k = BiquadFilter.butterworthHighPass(120.0, sampleRate)
            val gain1kDb = measureSteadyStateSineGainDb(hpf1k, 1000.0, sampleRate)
            assertTrue(
                "120 Hz HPF @ $sampleRate Hz passband attenuation at 1 kHz should be < 0.5 dB, actual = $gain1kDb dB",
                abs(gain1kDb) < 0.5
            )
        }
    }

    @Test
    fun butterworth140HzDeskAntiVibration_attenuates40HzMoreThan20dB_andPasses1kHzWithinHalfDb() {
        for (sampleRate in listOf(48_000, 16_000)) {
            val hpf40 = BiquadFilter.butterworthHighPass(140.0, sampleRate)
            val gain40Db = measureSteadyStateSineGainDb(hpf40, 40.0, sampleRate)
            assertTrue(
                "140 Hz HPF @ $sampleRate Hz should attenuate 40 Hz desk vibration by > 20 dB, actual = $gain40Db dB",
                gain40Db < -20.0
            )

            val hpf1k = BiquadFilter.butterworthHighPass(140.0, sampleRate)
            val gain1kDb = measureSteadyStateSineGainDb(hpf1k, 1000.0, sampleRate)
            assertTrue(
                "140 Hz HPF @ $sampleRate Hz passband attenuation at 1 kHz should be < 0.5 dB, actual = $gain1kDb dB",
                abs(gain1kDb) < 0.5
            )
        }
    }

    @Test
    fun voiceEqFilters_matchExpectedPresenceAndHighShelfResponse() {
        val sampleRate = 48_000
        val peaking = BiquadFilter.peakingEq(centerHz = 2200.0, sampleRate = sampleRate, q = 1.0, gainDb = 2.5)
        val peakResponse = peaking.magnitudeResponseDb(2200.0, sampleRate)
        assertTrue("Peaking EQ at 2200 Hz should be ~+2.5 dB, got $peakResponse", abs(peakResponse - 2.5) < 0.05)

        val shelf = BiquadFilter.highShelf(shelfHz = 6500.0, sampleRate = sampleRate, gainDb = -3.0, slope = 1.0)
        val shelfLowPass = shelf.magnitudeResponseDb(500.0, sampleRate)
        val shelfHighStop = shelf.magnitudeResponseDb(15000.0, sampleRate)
        assertTrue("High-shelf at 500 Hz should stay flat, got $shelfLowPass", abs(shelfLowPass) < 0.1)
        assertTrue("High-shelf at 15 kHz should attenuate near -3 dB, got $shelfHighStop", abs(shelfHighStop + 3.0) < 0.2)
    }
}
