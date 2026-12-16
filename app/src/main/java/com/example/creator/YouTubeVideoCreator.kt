package com.example.creator

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.Log
import androidx.core.content.FileProvider
import com.example.BuildConfig
import com.example.live.MayaSpeaker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import kotlin.math.cos
import kotlin.math.sin

@Serializable
data class VideoScene(
    val sceneTitle: String,
    val narration: String,
    val visualCaption: String,
    val colorStartHex: String = "#1A0B2E",
    val colorEndHex: String = "#7B2CBF"
)

@Serializable
data class YouTubeStoryProject(
    val title: String,
    val description: String,
    val tags: List<String>,
    val scenes: List<VideoScene>
)

sealed class VideoCreationState {
    data object Idle : VideoCreationState()
    data class GeneratingStory(val topic: String) : VideoCreationState()
    data class SynthesizingVoice(val progressPercent: Int, val currentScene: String) : VideoCreationState()
    data class RenderingVideo(val progressPercent: Int, val currentScene: String) : VideoCreationState()
    data class Ready(
        val project: YouTubeStoryProject,
        val videoFile: File,
        val shareUri: Uri?,
        val hasAudioTrack: Boolean,
        val durationSeconds: Int
    ) : VideoCreationState()
    data class Error(val message: String) : VideoCreationState()
}

object YouTubeVideoCreator {
    private const val TAG = "MayaYouTubeCreator"

    private val _state = MutableStateFlow<VideoCreationState>(VideoCreationState.Idle)
    val state: StateFlow<VideoCreationState> = _state.asStateFlow()

    private val _showStudioDialog = MutableStateFlow(false)
    val showStudioDialog: StateFlow<Boolean> = _showStudioDialog.asStateFlow()

    private val json = Json { ignoreUnknownKeys = true }
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .build()

    fun openStudioDialog() {
        _showStudioDialog.value = true
    }

    fun closeStudioDialog() {
        _showStudioDialog.value = false
    }

    suspend fun createStoryVideo(
        context: Context,
        topicPrompt: String
    ): VideoCreationState = withContext(Dispatchers.IO) {
        val cleanTopic = topicPrompt.trim().ifBlank { "एक जादुई और प्रेरणादायक हिंदी कहानी" }
        _showStudioDialog.value = true
        _state.value = VideoCreationState.GeneratingStory(cleanTopic)

        try {
            // 1. Generate AI Story & Scene Script using Gemini API (or graceful fallback)
            val project = generateAiStoryScript(context, cleanTopic)

            // 2. Synthesize female Hindi voiceover WAVs for every scene
            val workDir = File(context.cacheDir, "youtube_videos").apply { mkdirs() }
            val wavFiles = mutableListOf<File?>()
            val sceneDurationsSec = mutableListOf<Float>()

            project.scenes.forEachIndexed { index, scene ->
                val progress = ((index + 1) * 100) / project.scenes.size.coerceAtLeast(1)
                _state.value = VideoCreationState.SynthesizingVoice(progress, scene.sceneTitle)
                val wavFile = File(workDir, "scene_${System.currentTimeMillis()}_$index.wav")
                val ok = MayaSpeaker.synthesizeToWavFile(context, scene.narration, wavFile)
                if (ok && wavFile.exists() && wavFile.length() > 44) {
                    wavFiles.add(wavFile)
                    val sec = estimateWavDurationSeconds(wavFile).coerceIn(2.5f, 18.0f)
                    sceneDurationsSec.add(sec)
                } else {
                    wavFiles.add(null)
                    val approxSec = (scene.narration.length / 11.5f).coerceIn(3.5f, 12.0f)
                    sceneDurationsSec.add(approxSec)
                }
            }

            // 3. Render real 720x1280 MP4 video with H.264 MediaCodec + MediaMuxer
            val outputVideo = File(workDir, "maya_youtube_${System.currentTimeMillis()}.mp4")
            val hasAudio = renderMp4WithScenes(
                project = project,
                wavFiles = wavFiles,
                sceneDurations = sceneDurationsSec,
                outputFile = outputVideo
            )

            // Clean up temp scene WAVs
            wavFiles.forEach { try { it?.delete() } catch (_: Exception) {} }

            // 4. Export copy to Movies/MayaYouTube via MediaStore so YouTube app picks it up in Gallery
            val exportedUri = exportToMediaStore(context, outputVideo, project.title)
            val shareUri = exportedUri ?: try {
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", outputVideo)
            } catch (_: Exception) {
                Uri.fromFile(outputVideo)
            }

            val totalSec = sceneDurationsSec.sum().toInt().coerceAtLeast(5)
            val ready = VideoCreationState.Ready(
                project = project,
                videoFile = outputVideo,
                shareUri = shareUri,
                hasAudioTrack = hasAudio,
                durationSeconds = totalSec
            )
            _state.value = ready
            ready
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create YouTube story video", e)
            val err = VideoCreationState.Error(e.message ?: "वीडियो बनाने में त्रुटि आई")
            _state.value = err
            err
        }
    }

    fun shareVideoToYouTube(context: Context, uri: Uri, title: String, description: String) {
        try {
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "video/mp4"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, title)
                putExtra(Intent.EXTRA_TEXT, "$title\n\n$description")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val ytPackage = "com.google.android.youtube"
            val ytTest = Intent(shareIntent).apply { setPackage(ytPackage) }
            if (ytTest.resolveActivity(context.packageManager) != null) {
                context.startActivity(ytTest)
            } else {
                val chooser = Intent.createChooser(shareIntent, "YouTube पर वीडियो शेयर/अपलोड करें").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(chooser)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error sharing video to YouTube", e)
        }
    }

    private fun generateAiStoryScript(context: Context, topic: String): YouTubeStoryProject {
        val prefs = context.getSharedPreferences("ZoyaPrefs", Context.MODE_PRIVATE)
        val apiKey = prefs.getString("api_key", "")?.takeIf { it.isNotBlank() }
            ?: com.example.settings.UserSettingsManager.getGeminiApiKey(context).takeIf { it.isNotBlank() }
            ?: BuildConfig.GEMINI_API_KEY.takeIf { it.isNotBlank() && it != "MY_GEMINI_API_KEY" }
            ?: ""

        if (apiKey.isNotBlank() && apiKey != "YOUR_API_KEY") {
            try {
                val prompt = """
                    You are an award-winning Hindi YouTube Shorts / Story scriptwriter.
                    Create a captivating, emotional 4-scene Hindi YouTube story video about: "$topic".
                    Respond ONLY with valid JSON matching this exact schema (no markdown fences):
                    {
                      "title": "Catchy Hindi YouTube Title",
                      "description": "Engaging 2-line Hindi YouTube description with hashtags",
                      "tags": ["hindi story", "motivation", "youtube shorts"],
                      "scenes": [
                        {
                          "sceneTitle": "दृश्य 1: शुरुआत",
                          "narration": "2 natural Hindi sentences for voiceover",
                          "visualCaption": "Short punchy Hindi screen text",
                          "colorStartHex": "#1A0B2E",
                          "colorEndHex": "#6D28D9"
                        }
                      ]
                    }
                    Keep total scenes exactly 4. Write narration in warm, natural Hindi Devanagari.
                """.trimIndent()

                val bodyJson = buildJsonObject {
                    putJsonArray("contents") {
                        add(buildJsonObject {
                            putJsonArray("parts") {
                                add(buildJsonObject { put("text", prompt) })
                            }
                        })
                    }
                    putJsonObject("generationConfig") {
                        put("responseMimeType", "application/json")
                        put("temperature", 0.8)
                    }
                }.toString()

                val req = Request.Builder()
                    .url("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.0-flash:generateContent?key=$apiKey")
                    .post(bodyJson.toRequestBody("application/json".toMediaType()))
                    .build()

                httpClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val raw = resp.body?.string() ?: ""
                        val root = json.parseToJsonElement(raw).jsonObject
                        val candidateText = root["candidates"]?.jsonArray?.firstOrNull()
                            ?.jsonObject?.get("content")?.jsonObject
                            ?.get("parts")?.jsonArray?.firstOrNull()
                            ?.jsonObject?.get("text")?.jsonPrimitive?.content ?: ""

                        val cleanedJson = candidateText
                            .removePrefix("```json")
                            .removePrefix("```")
                            .removeSuffix("```")
                            .trim()

                        if (cleanedJson.startsWith("{")) {
                            val parsed = json.decodeFromString<YouTubeStoryProject>(cleanedJson)
                            if (parsed.scenes.isNotEmpty()) {
                                return parsed
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Gemini REST story call failed, using rich local story script: ${e.message}")
            }
        }

        // Rich Hindi story fallback if offline or API key unconfigured
        val cleanSubject = topic.replace(Regex("(?i)(youtube|channel|video|create|banao|story|कहानी|वीडियो|चैनल|बनाओ|के लिए)"), "").trim()
            .ifBlank { "सपनों की उड़ान" }

        return YouTubeStoryProject(
            title = "$cleanSubject — दिल को छू लेने वाली हिंदी कहानी | Maya AI Story",
            description = "$cleanSubject पर आधारित एक खूबसूरत और प्रेरणादायक हिंदी कहानी। अगर पसंद आए तो लाइक और सब्सक्राइब ज़रूर करें! #HindiStory #Inspiration #MayaAI",
            tags = listOf("Hindi Story", cleanSubject, "Motivational Story", "YouTube Shorts", "Maya AI"),
            scenes = listOf(
                VideoScene(
                    sceneTitle = "भाग 1: एक नई शुरुआत",
                    narration = "एक छोटे से गाँव में एक लड़का अपने बड़े सपनों के साथ रहता था। लोग हँसते थे, पर उसने कभी हार नहीं मानी।",
                    visualCaption = "सपने वो नहीं जो नींद में आएँ...",
                    colorStartHex = "#0F172A",
                    colorEndHex = "#4C1D95"
                ),
                VideoScene(
                    sceneTitle = "भाग 2: कठिन इम्तिहान",
                    narration = "रास्ते में कई मुश्किलें आईं और कई बार अंधेरा भी छाया। लेकिन हर ठोकर ने उसे और मज़बूत बना दिया।",
                    visualCaption = "हर मुश्किल के पीछे एक नया सवेरा होता है",
                    colorStartHex = "#1E1B4B",
                    colorEndHex = "#BE185D"
                ),
                VideoScene(
                    sceneTitle = "भाग 3: मेहनत का उजाला",
                    narration = "दिन-रात की सच्ची मेहनत आखिरकार रंग लाई। जिस काम को दुनिया नामुमकिन कहती थी, उसने कर दिखाया।",
                    visualCaption = "सच्ची लगन हर ताले की चाबी है",
                    colorStartHex = "#064E3B",
                    colorEndHex = "#0284C7"
                ),
                VideoScene(
                    sceneTitle = "भाग 4: संदेश",
                    narration = "याद रखिए, आपकी कहानी की कलम आपके अपने हाथ में है। आज ही शुरुआत कीजिए और दुनिया को अपनी चमक दिखाइए!",
                    visualCaption = "चैनल को Subscribe करना न भूलें ❤️",
                    colorStartHex = "#31102F",
                    colorEndHex = "#EA580C"
                )
            )
        )
    }

    private fun estimateWavDurationSeconds(wavFile: File): Float {
        return try {
            val bytes = wavFile.readBytes()
            if (bytes.size <= 44) return 4.0f
            val buf = ByteBuffer.wrap(bytes, 0, 44).order(ByteOrder.LITTLE_ENDIAN)
            val byteRate = buf.getInt(28).coerceAtLeast(16000)
            val dataSize = (bytes.size - 44).coerceAtLeast(1)
            dataSize.toFloat() / byteRate.toFloat()
        } catch (_: Exception) {
            4.5f
        }
    }

    private fun renderMp4WithScenes(
        project: YouTubeStoryProject,
        wavFiles: List<File?>,
        sceneDurations: List<Float>,
        outputFile: File
    ): Boolean {
        val width = 720
        val height = 1280
        val fps = 24
        val bitRate = 2_400_000

        val videoFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }

        val videoEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        videoEncoder.configure(videoFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val inputSurface = videoEncoder.createInputSurface()
        videoEncoder.start()

        val muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var videoTrackIndex = -1
        var muxerStarted = false

        val bufferInfo = MediaCodec.BufferInfo()
        val totalDurationSec = sceneDurations.sum().coerceAtLeast(1f)
        var ptsOffsetUs = 0L

        // Paints for rich animated visual frames
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        val starPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(145, 10, 12, 28) }
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3f
            color = Color.argb(180, 0, 229, 255)
        }
        val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(220, 236, 72, 153) }
        val badgeTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 30f
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }
        val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#00E5FF")
            textSize = 44f
            typeface = Typeface.DEFAULT_BOLD
        }
        val narrationPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 42f
            typeface = Typeface.DEFAULT_BOLD
        }
        val captionPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FDE047")
            textSize = 34f
            typeface = Typeface.DEFAULT_BOLD
        }
        val progressBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(80, 255, 255, 255) }
        val progressFgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#00E5FF") }

        fun drainVideoEncoder(endOfStream: Boolean) {
            if (endOfStream) {
                videoEncoder.signalEndOfInputStream()
            }
            while (true) {
                val outIndex = videoEncoder.dequeueOutputBuffer(bufferInfo, 10_000)
                when {
                    outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (!endOfStream) break
                    }
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        if (!muxerStarted) {
                            videoTrackIndex = muxer.addTrack(videoEncoder.outputFormat)
                            muxer.start()
                            muxerStarted = true
                        }
                    }
                    outIndex >= 0 -> {
                        val encoded = videoEncoder.getOutputBuffer(outIndex)
                        if (encoded != null && bufferInfo.size > 0 && muxerStarted && (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            encoded.position(bufferInfo.offset)
                            encoded.limit(bufferInfo.offset + bufferInfo.size)
                            muxer.writeSampleData(videoTrackIndex, encoded, bufferInfo)
                        }
                        videoEncoder.releaseOutputBuffer(outIndex, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            break
                        }
                    }
                }
            }
        }

        val frameDurationUs = 1_000_000L / fps
        var elapsedSec = 0f

        project.scenes.forEachIndexed { sceneIdx, scene ->
            val durationSec = sceneDurations.getOrElse(sceneIdx) { 4.5f }
            val frameCount = (durationSec * fps).toInt().coerceAtLeast(24)
            val startColor = safeParseColor(scene.colorStartHex, Color.parseColor("#1A0B2E"))
            val endColor = safeParseColor(scene.colorEndHex, Color.parseColor("#6D28D9"))

            for (f in 0 until frameCount) {
                if (f % 12 == 0) {
                    val overallProgress = (((elapsedSec + (f.toFloat() / fps)) / totalDurationSec) * 100f).toInt().coerceIn(1, 99)
                    _state.value = VideoCreationState.RenderingVideo(overallProgress, scene.sceneTitle)
                }

                val canvas = inputSurface.lockCanvas(null)
                try {
                    val t = f.toFloat() / frameCount.toFloat()
                    // Animated gradient sky
                    bgPaint.shader = LinearGradient(
                        0f, 0f,
                        width * (0.4f + 0.6f * sin(t * Math.PI).toFloat()), height.toFloat(),
                        startColor, endColor, Shader.TileMode.CLAMP
                    )
                    canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)

                    // Subtle moving starfield
                    for (s in 0 until 24) {
                        val sx = ((s * 97 + f * 3) % width).toFloat()
                        val sy = ((s * 173 + (cos((t + s) * 2.0) * 18).toInt()) % height).toFloat().coerceAtLeast(0f)
                        starPaint.alpha = 80 + ((s * 29 + f * 7) % 160)
                        canvas.drawCircle(sx, sy, (2 + s % 4).toFloat(), starPaint)
                    }

                    // Channel / Episode Pill
                    val pillRect = RectF(130f, 110f, width - 130f, 175f)
                    canvas.drawRoundRect(pillRect, 35f, 35f, badgePaint)
                    canvas.drawText("✨ MAYA AI YOUTUBE STUDIO ✨", width / 2f, 154f, badgeTextPaint)

                    // Main Glass Story Card
                    val cardRect = RectF(52f, 240f, width - 52f, height - 210f)
                    canvas.drawRoundRect(cardRect, 36f, 36f, cardPaint)
                    canvas.drawRoundRect(cardRect, 36f, 36f, borderPaint)

                    // Scene Title
                    canvas.save()
                    canvas.translate(92f, 300f)
                    val titleLayout = StaticLayout.Builder.obtain(
                        scene.sceneTitle, 0, scene.sceneTitle.length, titlePaint, width - 184
                    ).setAlignment(Layout.Alignment.ALIGN_NORMAL).build()
                    titleLayout.draw(canvas)
                    canvas.restore()

                    // Story Narration Text
                    canvas.save()
                    canvas.translate(92f, 440f)
                    val narLayout = StaticLayout.Builder.obtain(
                        scene.narration, 0, scene.narration.length, narrationPaint, width - 184
                    ).setLineSpacing(12f, 1.1f).setAlignment(Layout.Alignment.ALIGN_NORMAL).build()
                    narLayout.draw(canvas)
                    canvas.restore()

                    // Highlighted Hook Caption
                    canvas.save()
                    canvas.translate(92f, height - 350f)
                    val capLayout = StaticLayout.Builder.obtain(
                        scene.visualCaption, 0, scene.visualCaption.length, captionPaint, width - 184
                    ).setAlignment(Layout.Alignment.ALIGN_CENTER).build()
                    capLayout.draw(canvas)
                    canvas.restore()

                    // Overall Video Progress Bar
                    val globalFrac = ((elapsedSec + (f.toFloat() / fps)) / totalDurationSec).coerceIn(0f, 1f)
                    val barY = height - 135f
                    canvas.drawRoundRect(RectF(64f, barY, width - 64f, barY + 14f), 7f, 7f, progressBgPaint)
                    canvas.drawRoundRect(RectF(64f, barY, 64f + (width - 128f) * globalFrac, barY + 14f), 7f, 7f, progressFgPaint)
                } finally {
                    inputSurface.unlockCanvasAndPost(canvas)
                }

                drainVideoEncoder(false)
                ptsOffsetUs += frameDurationUs
            }
            elapsedSec += durationSec
        }

        drainVideoEncoder(true)
        try { videoEncoder.stop() } catch (_: Exception) {}
        try { videoEncoder.release() } catch (_: Exception) {}
        try { inputSurface.release() } catch (_: Exception) {}
        try { if (muxerStarted) muxer.stop() } catch (_: Exception) {}
        try { muxer.release() } catch (_: Exception) {}

        // Try muxing synthesized female Hindi WAV voiceover into final MP4 if available
        return try {
            val validWavs = wavFiles.filterNotNull().filter { it.exists() && it.length() > 44 }
            if (validWavs.isNotEmpty() && outputFile.exists()) {
                muxAudioIntoMp4(outputFile, validWavs, sceneDurations)
            } else {
                false
            }
        } catch (e: Exception) {
            Log.w(TAG, "Audio mux skipped, pure visual MP4 preserved: ${e.message}")
            false
        }
    }

    private fun muxAudioIntoMp4(
        videoOnlyFile: File,
        wavFiles: List<File>,
        sceneDurations: List<Float>
    ): Boolean {
        val firstWav = wavFiles.firstOrNull() ?: return false
        val header = firstWav.readBytes()
        if (header.size < 44) return false
        val hdrBuf = ByteBuffer.wrap(header, 0, 44).order(ByteOrder.LITTLE_ENDIAN)
        val channels = hdrBuf.getShort(22).toInt().coerceIn(1, 2)
        val sampleRate = hdrBuf.getInt(24).coerceIn(8000, 48000)

        // Assemble combined raw PCM stream padded/aligned across scenes
        val pcmStream = ByteArrayOutputStream()
        wavFiles.forEach { wav ->
            val all = wav.readBytes()
            if (all.size > 44) {
                pcmStream.write(all, 44, all.size - 44)
            }
        }
        val pcmBytes = pcmStream.toByteArray()
        if (pcmBytes.isEmpty()) return false

        val aacTemp = File(videoOnlyFile.parentFile, "audio_only_${System.currentTimeMillis()}.mp4")
        val audioFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, 96_000)
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }

        val audioEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        audioEncoder.configure(audioFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        audioEncoder.start()

        val audioMuxer = MediaMuxer(aacTemp.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var audioTrack = -1
        var audioMuxerStarted = false
        val info = MediaCodec.BufferInfo()

        var offset = 0
        var totalSamples = 0L
        var eosSent = false

        while (true) {
            if (!eosSent) {
                val inIdx = audioEncoder.dequeueInputBuffer(5000)
                if (inIdx >= 0) {
                    val buf = audioEncoder.getInputBuffer(inIdx)
                    if (offset < pcmBytes.size && buf != null) {
                        buf.clear()
                        val chunk = minOf(buf.capacity(), pcmBytes.size - offset)
                        buf.put(pcmBytes, offset, chunk)
                        val ptsUs = (totalSamples * 1_000_000L) / sampleRate
                        audioEncoder.queueInputBuffer(inIdx, 0, chunk, ptsUs, 0)
                        offset += chunk
                        totalSamples += chunk / (2 * channels)
                    } else {
                        val ptsUs = (totalSamples * 1_000_000L) / sampleRate
                        audioEncoder.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        eosSent = true
                    }
                }
            }

            val outIdx = audioEncoder.dequeueOutputBuffer(info, 5000)
            if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (!audioMuxerStarted) {
                    audioTrack = audioMuxer.addTrack(audioEncoder.outputFormat)
                    audioMuxer.start()
                    audioMuxerStarted = true
                }
            } else if (outIdx >= 0) {
                val encoded = audioEncoder.getOutputBuffer(outIdx)
                if (encoded != null && info.size > 0 && audioMuxerStarted && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    encoded.position(info.offset)
                    encoded.limit(info.offset + info.size)
                    audioMuxer.writeSampleData(audioTrack, encoded, info)
                }
                audioEncoder.releaseOutputBuffer(outIdx, false)
                if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
            }
        }

        try { audioEncoder.stop() } catch (_: Exception) {}
        try { audioEncoder.release() } catch (_: Exception) {}
        try { if (audioMuxerStarted) audioMuxer.stop() } catch (_: Exception) {}
        try { audioMuxer.release() } catch (_: Exception) {}

        if (!audioMuxerStarted || !aacTemp.exists()) return false

        // Combine videoOnlyFile + aacTemp into merged MP4
        val mergedFile = File(videoOnlyFile.parentFile, "merged_${System.currentTimeMillis()}.mp4")
        val videoExtractor = android.media.MediaExtractor().apply { setDataSource(videoOnlyFile.absolutePath) }
        val audioExtractor = android.media.MediaExtractor().apply { setDataSource(aacTemp.absolutePath) }

        val finalMuxer = MediaMuxer(mergedFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        videoExtractor.selectTrack(0)
        audioExtractor.selectTrack(0)
        val vTrack = finalMuxer.addTrack(videoExtractor.getTrackFormat(0))
        val aTrack = finalMuxer.addTrack(audioExtractor.getTrackFormat(0))
        finalMuxer.start()

        val copyBuf = ByteBuffer.allocate(256 * 1024)
        val copyInfo = MediaCodec.BufferInfo()

        while (true) {
            val sampleSize = videoExtractor.readSampleData(copyBuf, 0)
            if (sampleSize < 0) break
            copyInfo.offset = 0
            copyInfo.size = sampleSize
            copyInfo.presentationTimeUs = videoExtractor.sampleTime
            copyInfo.flags = videoExtractor.sampleFlags
            finalMuxer.writeSampleData(vTrack, copyBuf, copyInfo)
            videoExtractor.advance()
        }

        while (true) {
            val sampleSize = audioExtractor.readSampleData(copyBuf, 0)
            if (sampleSize < 0) break
            copyInfo.offset = 0
            copyInfo.size = sampleSize
            copyInfo.presentationTimeUs = audioExtractor.sampleTime
            copyInfo.flags = audioExtractor.sampleFlags
            finalMuxer.writeSampleData(aTrack, copyBuf, copyInfo)
            audioExtractor.advance()
        }

        videoExtractor.release()
        audioExtractor.release()
        finalMuxer.stop()
        finalMuxer.release()
        aacTemp.delete()

        if (mergedFile.exists() && mergedFile.length() > videoOnlyFile.length()) {
            videoOnlyFile.delete()
            mergedFile.renameTo(videoOnlyFile)
            return true
        }
        mergedFile.delete()
        return false
    }

    private fun exportToMediaStore(context: Context, videoFile: File, title: String): Uri? {
        return try {
            val safeTitle = title.replace(Regex("[^a-zA-Z0-9\\u0900-\\u097F _-]"), "").take(40).ifBlank { "Maya_Story" }
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, "${safeTitle}_${System.currentTimeMillis()}.mp4")
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/MayaYouTube")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return null
            resolver.openOutputStream(uri)?.use { out ->
                videoFile.inputStream().use { input -> input.copyTo(out) }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.Video.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            }
            uri
        } catch (e: Exception) {
            Log.w(TAG, "MediaStore export optional fallback: ${e.message}")
            null
        }
    }

    private fun safeParseColor(hex: String, fallback: Int): Int {
        return try {
            Color.parseColor(hex)
        } catch (_: Exception) {
            fallback
        }
    }
}
