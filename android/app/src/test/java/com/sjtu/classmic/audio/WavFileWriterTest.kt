package com.sjtu.classmic.audio

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WavFileWriterTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun wavFileWriter_writesValid44BytePcmHeader_andAutoSyncsMidRecording() {
        val outFile = tempFolder.newFile("test_sync_recording.wav")
        val sampleRate = 16_000
        // 设置 1 秒自动同步间隔以便测试中间同步行为
        val writer = WavFileWriter(
            file = outFile,
            sampleRate = sampleRate,
            channels = 1,
            bitsPerSample = 16,
            syncIntervalSeconds = 1
        )

        val oneSecondSamples = ShortArray(sampleRate) { idx ->
            ((idx % 200) - 100).toShort()
        }
        writer.writeSamples(oneSecondSamples, oneSecondSamples.size)

        // 未关闭前即校验磁盘头部已被自动回写（1 秒 = 32,000 字节）
        val expectedMidDataBytes = sampleRate * 2
        RandomAccessFile(outFile, "r").use { raf ->
            val midHeader = ByteArray(44)
            raf.readFully(midHeader)
            val buf = ByteBuffer.wrap(midHeader).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals("RIFF", String(midHeader, 0, 4, Charsets.US_ASCII))
            assertEquals(36 + expectedMidDataBytes, buf.getInt(4))
            assertEquals("WAVE", String(midHeader, 8, 4, Charsets.US_ASCII))
            assertEquals(expectedMidDataBytes, buf.getInt(40))
        }

        // 再写入半秒数据并关闭
        val halfSecondSamples = ShortArray(sampleRate / 2) { idx -> (idx * 3).toShort() }
        writer.writeSamples(halfSecondSamples, halfSecondSamples.size)
        writer.close()

        val totalSamples = sampleRate + sampleRate / 2
        val expectedTotalDataBytes = totalSamples * 2
        assertEquals(44L + expectedTotalDataBytes, outFile.length())

        val fullBytes = outFile.readBytes()
        val buf = ByteBuffer.wrap(fullBytes).order(ByteOrder.LITTLE_ENDIAN)

        assertEquals("RIFF", String(fullBytes, 0, 4, Charsets.US_ASCII))
        assertEquals(36 + expectedTotalDataBytes, buf.getInt(4))
        assertEquals("WAVE", String(fullBytes, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(fullBytes, 12, 4, Charsets.US_ASCII))
        assertEquals(16, buf.getInt(16)) // PCM chunk size
        assertEquals(1.toShort(), buf.getShort(20)) // AudioFormat = PCM
        assertEquals(1.toShort(), buf.getShort(22)) // Mono
        assertEquals(sampleRate, buf.getInt(24)) // SampleRate
        assertEquals(sampleRate * 2, buf.getInt(28)) // ByteRate
        assertEquals(2.toShort(), buf.getShort(32)) // BlockAlign
        assertEquals(16.toShort(), buf.getShort(34)) // BitsPerSample
        assertEquals("data", String(fullBytes, 36, 4, Charsets.US_ASCII))
        assertEquals(expectedTotalDataBytes, buf.getInt(40))

        // 验证前几个及末尾几个 PCM 样本的小端序字节精确无误
        assertEquals(oneSecondSamples[0], buf.getShort(44))
        assertEquals(oneSecondSamples[123], buf.getShort(44 + 123 * 2))
        val lastSampleOffset = 44 + (totalSamples - 1) * 2
        assertEquals(halfSecondSamples.last(), buf.getShort(lastSampleOffset))
    }
}
