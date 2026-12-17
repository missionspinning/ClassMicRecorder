package com.sjtu.classmic.audio

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 防断电防丢失 16-bit PCM 单声道 WAV 写入器。
 * - 构造时写入标准 44 字节 RIFF/WAVE/fmt/data 头部
 * - 每写入约 syncIntervalSeconds（默认 5 秒）数据自动同步回写 RIFF 与 data chunk 字节数并 fsync
 * - 确保遭遇异常中断时已落盘内容完全可播放与可转录
 */
class WavFileWriter(
    val file: File,
    val sampleRate: Int,
    private val channels: Int = 1,
    private val bitsPerSample: Int = 16,
    private val syncIntervalSeconds: Int = 5
) : Closeable {

    private val raf: RandomAccessFile
    private val bytesPerSample = channels * (bitsPerSample / 8)
    private val syncByteThreshold: Long =
        sampleRate.toLong() * bytesPerSample * syncIntervalSeconds.coerceAtLeast(1)

    private var byteWorkBuffer = ByteArray(0)
    private var bytesSinceLastSync = 0L
    private var isClosed = false

    var totalDataBytes: Long = 0L
        private set

    init {
        file.parentFile?.mkdirs()
        raf = RandomAccessFile(file, "rw")
        raf.setLength(0L)
        raf.write(buildHeaderBytes(0L))
        raf.fd.sync()
    }

    /**
     * 写入 16-bit PCM 小端样本，到达同步周期自动回写文件头并落盘。
     */
    @Synchronized
    fun writeSamples(samples: ShortArray, count: Int = samples.size) {
        if (isClosed || count <= 0) return

        val byteCount = count * 2
        if (byteWorkBuffer.size < byteCount) {
            byteWorkBuffer = ByteArray(byteCount)
        }

        var offset = 0
        for (i in 0 until count) {
            val s = samples[i].toInt()
            byteWorkBuffer[offset++] = (s and 0xFF).toByte()
            byteWorkBuffer[offset++] = ((s ushr 8) and 0xFF).toByte()
        }

        raf.write(byteWorkBuffer, 0, byteCount)
        totalDataBytes += byteCount
        bytesSinceLastSync += byteCount

        if (bytesSinceLastSync >= syncByteThreshold) {
            syncHeader()
            bytesSinceLastSync = 0L
        }
    }

    /**
     * 立即将当前的 RIFF chunk 与 data chunk 长度回写到文件头并执行底层同步。
     */
    @Synchronized
    fun syncHeader() {
        if (isClosed) return
        val currentEnd = HEADER_SIZE + totalDataBytes
        val riffChunkSize = (36L + totalDataBytes).coerceAtMost(0xFFFFFFFFL).toInt()
        val dataChunkSize = totalDataBytes.coerceAtMost(0xFFFFFFFFL).toInt()

        val sizeBuf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)

        // Offset 4: RIFF ChunkSize = 36 + Subchunk2Size
        raf.seek(4L)
        sizeBuf.clear()
        sizeBuf.putInt(riffChunkSize)
        raf.write(sizeBuf.array())

        // Offset 40: data Subchunk2Size
        raf.seek(40L)
        sizeBuf.clear()
        sizeBuf.putInt(dataChunkSize)
        raf.write(sizeBuf.array())

        // 回到文件末尾继续追加
        raf.seek(currentEnd)
        raf.fd.sync()
    }

    @Synchronized
    override fun close() {
        if (isClosed) return
        try {
            syncHeader()
        } finally {
            isClosed = true
            raf.close()
        }
    }

    private fun buildHeaderBytes(dataBytes: Long): ByteArray {
        val byteRate = sampleRate * channels * (bitsPerSample / 8)
        val blockAlign = (channels * (bitsPerSample / 8)).toShort()
        val riffSize = (36L + dataBytes).coerceAtMost(0xFFFFFFFFL).toInt()
        val dataSize = dataBytes.coerceAtMost(0xFFFFFFFFL).toInt()

        return ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(riffSize)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16) // PCM Subchunk1Size
            putShort(1.toShort()) // AudioFormat = 1 (PCM)
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(byteRate)
            putShort(blockAlign)
            putShort(bitsPerSample.toShort())
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataSize)
        }.array()
    }

    companion object {
        const val HEADER_SIZE = 44
    }
}
