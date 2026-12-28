package com.example.ai

import android.graphics.Bitmap
import android.util.Log
import com.example.model.AppLanguage
import com.example.model.AspectRatio
import com.example.model.ImageStylePreset
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.AspectRatio as GeminiAspectRatio
import com.google.firebase.ai.type.ImageConfig
import com.google.firebase.ai.type.ImagePart
import com.google.firebase.ai.type.ImageSize
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.ResponseModality
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

private const val TAG = "StudioAiService"
private const val PRIMARY_TIMEOUT_MS = 25_000L
private const val FALLBACK_TIMEOUT_MS = 35_000L
private const val IMAGE_GEN_TIMEOUT_MS = 60_000L

private val TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:429|503|504)\\b")
private val NON_TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:400|401|403)\\b")
private val TRANSIENT_SERVER_ERROR_PHRASES = listOf(
    "unavailable",
    "overloaded",
    "high demand",
    "resource exhausted",
    "resource_exhausted",
    "quota",
    "rate limit",
    "too many requests",
    "deadline exceeded"
)

data class MemeCaptionResult(
    val topText: String,
    val bottomText: String,
    val hookLine: String
)

class StudioAiService {

    private fun createTextModel(
        modelName: String,
        level: ThinkingLevel,
        systemInstructionText: String
    ): GenerativeModel = Firebase.ai.generativeModel(
        modelName = modelName,
        generationConfig = generationConfig {
            thinkingConfig = thinkingConfig {
                thinkingLevel = level
            }
        },
        systemInstruction = content { text(systemInstructionText) }
    )

    private val studioSystemPrompt = """
        You are the creative AI director inside VidMagic.
        Deliver concise, cinematic, high-converting, ready-to-use creative outputs.
        Do not wrap answers in markdown code fences or meta commentary unless requested.
        Always respond in the exact language requested by the user.
    """.trimIndent()

    private val primaryTextModel by lazy {
        createTextModel(
            modelName = "gemini-4-hydrogen",
            level = ThinkingLevel.LOW,
            systemInstructionText = studioSystemPrompt
        )
    }

    private val fallbackTextModel by lazy {
        createTextModel(
            modelName = "gemini-3.5-flash-lite",
            level = ThinkingLevel.MINIMAL,
            systemInstructionText = studioSystemPrompt
        )
    }

    private val memeSchema = Schema.obj(
        properties = mapOf(
            "topText" to Schema.string(description = "Punchy short uppercase top meme caption (max 8 words)"),
            "bottomText" to Schema.string(description = "Funny payoff uppercase bottom meme caption (max 10 words)"),
            "hookLine" to Schema.string(description = "Short viral social caption hook with 2 hashtags")
        )
    )

    private fun createMemeModel(modelName: String, level: ThinkingLevel): GenerativeModel =
        Firebase.ai.generativeModel(
            modelName = modelName,
            generationConfig = generationConfig {
                responseMimeType = "application/json"
                responseSchema = memeSchema
                maxOutputTokens = 4096
                thinkingConfig = thinkingConfig {
                    thinkingLevel = level
                }
            }
        )

    private val primaryMemeModel by lazy {
        createMemeModel("gemini-4-hydrogen", ThinkingLevel.LOW)
    }

    private val fallbackMemeModel by lazy {
        createMemeModel("gemini-3.5-flash-lite", ThinkingLevel.MINIMAL)
    }

    private fun createImageModel(aspectRatio: AspectRatio): GenerativeModel {
        val geminiRatio = when (aspectRatio) {
            AspectRatio.SQUARE -> GeminiAspectRatio.SQUARE_1x1
            AspectRatio.PORTRAIT_REEL -> GeminiAspectRatio.PORTRAIT_9x16
            AspectRatio.LANDSCAPE_16_9 -> GeminiAspectRatio.LANDSCAPE_16x9
            AspectRatio.STANDARD_4_3 -> GeminiAspectRatio.LANDSCAPE_4x3
        }
        return Firebase.ai.generativeModel(
            modelName = "gemini-nano-banana-2.1",
            generationConfig = generationConfig {
                responseModalities = listOf(ResponseModality.IMAGE)
                imageConfig = ImageConfig.builder()
                    .setAspectRatio(geminiRatio)
                    .setImageSize(ImageSize.SIZE_1K)
                    .build()
            }
        )
    }

    private fun isTransientAiFailure(e: Exception): Boolean {
        if (e is RequestTimeoutException || e is QuotaExceededException) {
            return true
        }
        if (e is ServerException) {
            val message = e.message.orEmpty().lowercase()
            if ("app check" in message || NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message)) {
                return false
            }
            return TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message) ||
                TRANSIENT_SERVER_ERROR_PHRASES.any { phrase -> phrase in message }
        }
        return false
    }

    private suspend fun <T> runWithFallback(
        primary: GenerativeModel = primaryTextModel,
        fallback: GenerativeModel = fallbackTextModel,
        block: suspend (GenerativeModel) -> T
    ): T {
        try {
            return withTimeout(PRIMARY_TIMEOUT_MS) { block(primary) }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Primary model timed out after ${PRIMARY_TIMEOUT_MS}ms; failing over", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isTransientAiFailure(e)) {
                throw e
            }
            Log.w(TAG, "Primary model hit transient error; failing over", e)
        }
        return withTimeout(FALLBACK_TIMEOUT_MS) { block(fallback) }
    }

    private suspend fun streamText(
        prompt: String,
        onChunk: (String) -> Unit
    ): String = runWithFallback { model ->
        val accumulated = StringBuilder()
        model.generateContentStream(prompt).collect { chunk ->
            val delta = chunk.text
            if (!delta.isNullOrEmpty()) {
                accumulated.append(delta)
                onChunk(accumulated.toString())
            }
        }
        accumulated.toString().trim()
    }

    suspend fun enhanceImagePrompt(
        rawPrompt: String,
        stylePreset: ImageStylePreset,
        language: AppLanguage,
        onChunk: (String) -> Unit
    ): String {
        val seed = rawPrompt.ifBlank { "Futuristic neon music studio overlooking a misty skyline" }
        val instruction = """
            Enhance this image generation prompt for a ${stylePreset.label} aesthetic (${stylePreset.promptModifier}).
            Keep it vivid, specific, and under 65 words, describing lighting, camera lens, texture, and mood.
            Write only the final enhanced prompt in ${language.displayName}.
            Original idea: $seed
        """.trimIndent()
        return streamText(instruction, onChunk)
    }

    suspend fun generateProductAdScript(
        productContext: String,
        language: AppLanguage,
        targetSeconds: Int,
        onChunk: (String) -> Unit
    ): String {
        val instruction = """
            Write a crisp, high-converting commercial presenter voiceover script in ${language.displayName} (${language.nativeName}).
            Target speaking duration: ~$targetSeconds seconds.
            Include an attention-grabbing hook, 2 key product benefits, and a clear call-to-action.
            Return only the spoken script text without stage directions or quotes.
            Product / brief: $productContext
        """.trimIndent()
        return streamText(instruction, onChunk)
    }

    suspend fun generateVideoDirectorPlan(
        prompt: String,
        durationSeconds: Int,
        language: AppLanguage,
        onChunk: (String) -> Unit
    ): String {
        val durationLabel = if (durationSeconds >= 60) "${durationSeconds / 60} min" else "$durationSeconds sec"
        val seed = prompt.ifBlank { "A cinematic night drone shot over a futuristic glowing city" }
        val instruction = """
            Create a concise AI Video Director Production Plan in ${language.displayName} for a $durationLabel video.
            Include:
            1) Shot-by-shot storyboard (3-5 scenes with timestamps)
            2) Camera movement & lens notes
            3) Lighting, color grade & audio/music cue
            Concept: $seed
        """.trimIndent()
        return streamText(instruction, onChunk)
    }

    suspend fun generateSearchBrief(
        query: String,
        attachmentContext: String,
        language: AppLanguage,
        onChunk: (String) -> Unit
    ): String {
        val instruction = """
            Analyze this creator studio search request in ${language.displayName}.
            Give a crisp 2-sentence creative brief plus 1 ready-to-paste image/video prompt.
            Query: $query
            Attachment context: $attachmentContext
        """.trimIndent()
        return streamText(instruction, onChunk)
    }

    suspend fun generateViralMeme(
        topic: String,
        language: AppLanguage
    ): MemeCaptionResult {
        val prompt = """
            Create a hilarious, relatable Gen Z creator meme about: "${topic.ifBlank { "AI editing videos at 2 AM" }}".
            Respond in ${language.displayName}.
            Keep topText and bottomText short, punchy, and uppercase.
        """.trimIndent()

        val jsonText = runWithFallback(
            primary = primaryMemeModel,
            fallback = fallbackMemeModel
        ) { model ->
            val buffer = StringBuilder()
            model.generateContentStream(prompt).collect { chunk ->
                buffer.append(chunk.text.orEmpty())
            }
            buffer.toString()
        }

        if (jsonText.isBlank()) {
            throw IllegalStateException("AI returned an empty meme response.")
        }

        val obj = JSONObject(jsonText)
        return MemeCaptionResult(
            topText = obj.optString("topText", "WHEN AI FINISHES THE EDIT").uppercase(),
            bottomText = obj.optString("bottomText", "BEFORE MY COFFEE COOLS DOWN").uppercase(),
            hookLine = obj.optString("hookLine", "POV: You just unlocked studio speed #AICreator #Reels")
        )
    }

    suspend fun generateStudioImage(
        prompt: String,
        stylePreset: ImageStylePreset,
        aspectRatio: AspectRatio
    ): Bitmap {
        val fullPrompt = "${prompt.ifBlank { "Futuristic creative media studio with glowing neon waveforms" }}, ${stylePreset.promptModifier}"
        val model = createImageModel(aspectRatio)
        return withTimeout(IMAGE_GEN_TIMEOUT_MS) {
            val response = model.generateContent(fullPrompt)
            val imagePart = response.candidates.firstOrNull()
                ?.content?.parts?.filterIsInstance<ImagePart>()
                ?.firstOrNull()
            imagePart?.image ?: throw IllegalStateException("No image was returned by the model.")
        }
    }
}
