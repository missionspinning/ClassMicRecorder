package com.sjtu.classmic.audio

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.sjtu.classmic.model.RecordingSession
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 录音文件仓库：负责目录创建、文件命名、按场次聚合双轨、分享与 MediaStore 导出。
 */
class AudioRepository(private val context: Context) {

    companion object {
        private const val SUB_DIR = "ClassMic"
        const val SUFFIX_ASR_RAW = "_asr_raw.wav"
        const val SUFFIX_CLEAN_LISTEN = "_clean_listen.wav"
        private val SESSION_REGEX = Regex("^(.+)_(\\d{8}_\\d{6})_(asr_raw|clean_listen)\\.wav$")
    }

    fun getRecordingsDir(): File {
        val base = context.getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: context.filesDir
        return File(base, SUB_DIR).apply { mkdirs() }
    }

    fun sanitizeCourseName(rawTitle: String): String {
        val trimmed = rawTitle.trim().ifEmpty { "未命名课程" }
        return trimmed
            .replace(Regex("[\\\\/:*?\"<>|\\s]+"), "_")
            .trim('_')
            .ifEmpty { "未命名课程" }
            .take(48)
    }

    fun createSessionPrefix(courseTitle: String, date: Date = Date()): String {
        val safeCourse = sanitizeCourseName(courseTitle)
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(date)
        return "${safeCourse}_${ts}"
    }

    fun buildAsrRawFile(sessionPrefix: String): File =
        File(getRecordingsDir(), "$sessionPrefix$SUFFIX_ASR_RAW")

    fun buildCleanListenFile(sessionPrefix: String): File =
        File(getRecordingsDir(), "$sessionPrefix$SUFFIX_CLEAN_LISTEN")

    /**
     * 扫描 ClassMic 目录并按录音场次聚合双轨文件，按时间倒序排列。
     */
    fun loadSessions(): List<RecordingSession> {
        val dir = getRecordingsDir()
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".wav", ignoreCase = true) }
            ?: return emptyList()

        val grouped = linkedMapOf<String, Pair<File?, File?>>()

        for (file in files) {
            val match = SESSION_REGEX.matchEntire(file.name) ?: continue
            val course = match.groupValues[1]
            val tsStr = match.groupValues[2]
            val trackTag = match.groupValues[3]
            val sessionKey = "${course}_${tsStr}"

            val existing = grouped[sessionKey] ?: (null to null)
            grouped[sessionKey] = if (trackTag == "asr_raw") {
                file to existing.second
            } else {
                existing.first to file
            }
        }

        val inputFmt = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
        val displayFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())

        return grouped.entries.mapNotNull { (sessionKey, pair) ->
            val asr = pair.first
            val clean = pair.second
            val primary = clean ?: asr ?: return@mapNotNull null

            val match = SESSION_REGEX.matchEntire(primary.name) ?: return@mapNotNull null
            val courseName = match.groupValues[1].replace('_', ' ')
            val tsStr = match.groupValues[2]
            val parsedDate = runCatching { inputFmt.parse(tsStr) }.getOrNull()
            val createdMillis = parsedDate?.time ?: primary.lastModified()
            val displayTs = parsedDate?.let { displayFmt.format(it) } ?: tsStr

            val durationMs = maxOf(
                asr?.let { readWavDurationMillis(it) } ?: 0L,
                clean?.let { readWavDurationMillis(it) } ?: 0L
            )
            val totalBytes = (asr?.length() ?: 0L) + (clean?.length() ?: 0L)

            RecordingSession(
                sessionId = sessionKey,
                courseName = courseName,
                timestampDisplay = displayTs,
                createdAtMillis = createdMillis,
                asrFile = asr,
                cleanFile = clean,
                durationMillis = durationMs,
                totalBytes = totalBytes
            )
        }.sortedByDescending { it.createdAtMillis }
    }

    fun deleteSession(session: RecordingSession): Boolean {
        var ok = true
        session.asrFile?.let { if (it.exists() && !it.delete()) ok = false }
        session.cleanFile?.let { if (it.exists() && !it.delete()) ok = false }
        return ok
    }

    fun createShareIntent(file: File, chooserTitle: String = "分享录音文件"): Intent {
        val uri: Uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "audio/wav"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(shareIntent, chooserTitle)
    }

    /**
     * 通过 MediaStore 将指定 WAV 轨道导出至系统公共目录 Music/ClassMic，方便文件管理器或第三方应用直接访问。
     */
    fun exportToPublicMusic(file: File): Uri? {
        if (!file.exists()) return null
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, file.name)
            put(MediaStore.Audio.Media.MIME_TYPE, "audio/wav")
            put(MediaStore.Audio.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MUSIC}/ClassMic")
            put(MediaStore.Audio.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        return try {
            val out = resolver.openOutputStream(uri)
                ?: throw IOException("Failed to open MediaStore output stream for $uri")
            out.use { stream ->
                file.inputStream().use { input ->
                    input.copyTo(stream)
                }
            }
            values.clear()
            values.put(MediaStore.Audio.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            uri
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            null
        }
    }

    private fun readWavDurationMillis(file: File): Long {
        if (!file.exists() || file.length() <= WavFileWriter.HEADER_SIZE) return 0L
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                val header = ByteArray(WavFileWriter.HEADER_SIZE)
                if (raf.read(header) < WavFileWriter.HEADER_SIZE) return 0L
                val buf = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
                val byteRate = buf.getInt(28)
                if (byteRate <= 0) return 0L
                val dataBytes = (file.length() - WavFileWriter.HEADER_SIZE).coerceAtLeast(0L)
                (dataBytes * 1000L) / byteRate
            }
        }.getOrDefault(0L)
    }
}
