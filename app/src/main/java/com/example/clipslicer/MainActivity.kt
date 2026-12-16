package com.example.clipslicer

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import java.io.File
import java.nio.ByteBuffer
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {

    private var selectedUri: Uri? = null
    private lateinit var tvSelectedVideo: TextView
    private lateinit var etSegmentSec: EditText
    private lateinit var btnSlice: Button
    private lateinit var tvStatus: TextView

    private val pickVideoLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
            selectedUri = uri
            tvSelectedVideo.text = if (uri != null) {
                "Выбрано: ${uri.lastPathSegment ?: uri.toString()}"
            } else {
                "Видео не выбрано"
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvSelectedVideo = findViewById(R.id.tvSelectedVideo)
        etSegmentSec = findViewById(R.id.etSegmentSec)
        btnSlice = findViewById(R.id.btnSlice)
        tvStatus = findViewById(R.id.tvStatus)

        findViewById<Button>(R.id.btnPickVideo).setOnClickListener {
            pickVideoLauncher.launch("video/*")
        }

        btnSlice.setOnClickListener {
            val uri = selectedUri
            if (uri == null) {
                tvStatus.text = "Сначала выбери видео!"
                return@setOnClickListener
            }

            val sec = etSegmentSec.text.toString().replace(",", ".").toDoubleOrNull()
            if (sec == null || sec <= 0.2) {
                tvStatus.text = "Введи корректную длину (например 1.5)"
                return@setOnClickListener
            }

            btnSlice.isEnabled = false
            tvStatus.text = "Нарезаю видео..."

            thread {
                try {
                    val count = sliceVideoBySeconds(uri, (sec * 1_000_000L).toLong())
                    runOnUiThread {
                        tvStatus.text = "Готово! Создано фрагментов: $count\nПапка: Download/ClipSlicer"
                        btnSlice.isEnabled = true
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        tvStatus.text = "Ошибка: ${e.message ?: "неизвестная ошибка"}"
                        btnSlice.isEnabled = true
                    }
                }
            }
        }
    }

    private fun sliceVideoBySeconds(uri: Uri, segmentDurationUs: Long): Int {
        val outDir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "ClipSlicer"
        )
        if (!outDir.exists()) outDir.mkdirs()

        val extractor = MediaExtractor()
        contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
            extractor.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
        } ?: throw IllegalStateException("Не удалось открыть файл видео")

        var videoTrackIndex = -1
        var videoFormat: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val format = extractor.getTrackFormat(i)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: ""
            if (mime.startsWith("video/")) {
                videoTrackIndex = i
                videoFormat = format
                break
            }
        }

        if (videoTrackIndex < 0 || videoFormat == null) {
            extractor.release()
            throw IllegalStateException("В файле нет видеодорожки")
        }

        extractor.selectTrack(videoTrackIndex)

        val maxInputSize = if (videoFormat.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
            videoFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
        } else {
            1024 * 1024
        }
        val buffer = ByteBuffer.allocate(maxInputSize.coerceAtLeast(1024 * 1024))
        val bufferInfo = MediaCodec.BufferInfo()

        var partIndex = 0
        var currentStartUs: Long? = null
        var muxer: MediaMuxer? = null
        var muxerTrackIndex = -1
        var hasSamplesInCurrentPart = false

        fun closeCurrentMuxer() {
            if (muxer != null) {
                try {
                    if (hasSamplesInCurrentPart) {
                        muxer.stop()
                    }
                } finally {
                    muxer.release()
                    muxer = null
                }
            }
            hasSamplesInCurrentPart = false
        }

        try {
            while (true) {
                val sampleSize = extractor.readSampleData(buffer, 0)
                if (sampleSize < 0) break

                val ptsUs = extractor.sampleTime
                val isKeyFrame = (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_KEYFRAMER) != 0

                if (currentStartUs == null) {
                    currentStartUs = ptsUs
                }

                val elapsedUs = ptsUs - currentStartUs
                if (elapsedUs >= segmentDurationUs && isKeyFrame) {
                    closeCurrentMuxer()
                    partIndex++
                    currentStartUs = ptsUs
                }

                if (muxer == null) {
                    val outFile = File(outDir, String.format("clip_%03d.mp4", partIndex))
                    muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                    muxerTrackIndex = muxer.addTrack(videoFormat)
                    muxer.start()
                }

                bufferInfo.offset = 0
                bufferInfo.size = sampleSize
                bufferInfo.presentationTimeUs = (ptsUs - currentStartUs).coerceAtLeast(0L)
                bufferInfo.flags = extractor.sampleFlags

                muxer.writeSampleData(muxerTrackIndex, buffer, bufferInfo)
                hasSamplesInCurrentPart = true
                extractor.advance()
            }
        } finally {
            closeCurrentMuxer()
            extractor.release()
        }

        return if (hasSamplesInCurrentPart || partIndex > 0) partIndex + 1 else 0
    }
}
