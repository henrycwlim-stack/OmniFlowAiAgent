package com.omniflow.aiagent.ai

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class GeminiJudgeClient(
    private val apiKey: String,
    private val model: String = "gemini-2.5-flash"
) {
    companion object {
        private const val MAX_SCREEN_JSON_CHARS = 60_000
        private val httpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(45, TimeUnit.SECONDS)
                .callTimeout(60, TimeUnit.SECONDS)
                .build()
        }
    }

    private val jsonParser = Json { ignoreUnknownKeys = true; isLenient = true }

    private val systemInstruction = """
        You are a universal Android UI automation judge. Given the user's goal, a learned user demonstration trace,
        the recent actions, and the current UI tree as JSON (plus an optional screenshot), choose the single best next action.

        Coordinates:
        - target_bounds is [left, top, right, bottom] in FULL-RESOLUTION screen pixels.
        - Copy target_bounds from an element's "bounds" in the UI tree JSON. The screenshot is downscaled to 50%,
          so never derive pixel coordinates from the image; use it only to understand the layout.

        Rules:
        1. Use MULTI_TAP only when rapid consecutive taps on the same control are needed (count 2-10).
        2. Before tapping an entry card, check its status labels (e.g. "Session full", "FULL", "BOOKED", "SOLD OUT",
           "UNAVAILABLE"); elements with "disabled": true cannot be tapped.
        3. Elements with "busy": true are loading spinners: prefer WAIT until they disappear.
        4. If the screen is not where the goal expects (navigation overshoot, unexpected modal), recover: dismiss the
           modal or tap the correct tab/entry point. Use BACK only when no on-screen recovery exists.
        5. Do not repeat an action from RECENT ACTIONS that already failed to change the screen; try an alternative.
        6. For SCROLL_* actions, set target_bounds to the scroll container you want to move, if known.
        7. Return COMPLETE only when the goal is visibly achieved, or ABORT if blocked with no alternative.
    """.trimIndent()

    suspend fun decideNextAction(
        userGoal: String,
        learnedTraceSummary: String,
        currentScreenJson: String,
        recentHistory: List<String>,
        screenshotBase64: String? = null
    ): AgentDecision {
        require(apiKey.isNotBlank()) { "Gemini API key is empty" }

        val screen = if (currentScreenJson.length > MAX_SCREEN_JSON_CHARS) {
            currentScreenJson.take(MAX_SCREEN_JSON_CHARS) + " ...[truncated]"
        } else currentScreenJson

        val promptText = buildString {
            appendLine("USER GOAL: $userGoal")
            appendLine()
            appendLine("LEARNED DEMONSTRATION TRACE:")
            appendLine(learnedTraceSummary)
            appendLine()
            appendLine("RECENT ACTIONS TAKEN (most recent last):")
            appendLine(recentHistory.joinToString("\n").ifEmpty { "None" })
            appendLine()
            appendLine("CURRENT SCREEN UI TREE:")
            append(screen)
        }

        val partsArray = JSONArray().apply {
            put(JSONObject().put("text", promptText))
            if (!screenshotBase64.isNullOrBlank()) {
                put(JSONObject().put("inlineData", JSONObject().put("mimeType", "image/jpeg").put("data", screenshotBase64)))
            }
        }

        val requestPayload = JSONObject().apply {
            put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemInstruction))))
            put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", partsArray)))
            put("generationConfig", JSONObject().apply {
                put("temperature", 0.1)
                put("responseMimeType", "application/json")
                put("responseSchema", buildResponseSchema())
            })
        }

        val request = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
            .header("x-goog-api-key", apiKey) // keep the key out of the URL (logs, proxies)
            .post(requestPayload.toString().toRequestBody("application/json".toMediaType()))
            .build()

        val bodyString = execute(request)
        return parseDecision(bodyString)
    }

    /** Cancellable OkHttp call: cancelling the coroutine (Stop button) aborts the network request. */
    private suspend fun execute(request: Request): String = suspendCancellableCoroutine { cont ->
        val call = httpClient.newCall(request)
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    val body = it.body?.string().orEmpty()
                    if (!it.isSuccessful) {
                        val msg = runCatching { JSONObject(body).getJSONObject("error").getString("message") }
                            .getOrDefault(body.take(300))
                        if (cont.isActive) cont.resumeWithException(IllegalStateException("Gemini API error ${it.code}: $msg"))
                    } else if (cont.isActive) {
                        cont.resume(body)
                    }
                }
            }
        })
    }

    private fun parseDecision(bodyString: String): AgentDecision {
        val root = JSONObject(bodyString)
        root.optJSONObject("promptFeedback")?.optString("blockReason")?.takeIf { it.isNotBlank() }?.let {
            throw IllegalStateException("Gemini blocked the prompt: $it")
        }
        val candidate = root.optJSONArray("candidates")?.optJSONObject(0)
            ?: throw IllegalStateException("Gemini returned no candidates")
        val parts = candidate.optJSONObject("content")?.optJSONArray("parts")
            ?: throw IllegalStateException("Gemini returned no content (finishReason=${candidate.optString("finishReason")})")
        val raw = (0 until parts.length()).joinToString("") { parts.optJSONObject(it)?.optString("text").orEmpty() }
        if (raw.isBlank()) throw IllegalStateException("Gemini returned an empty decision")
        return jsonParser.decodeFromString(AgentDecision.serializer(), raw)
    }

    private fun buildResponseSchema(): JSONObject = JSONObject().apply {
        put("type", "OBJECT")
        put("required", JSONArray(listOf("reasoning", "action", "wait_after_ms")))
        put("properties", JSONObject().apply {
            put("reasoning", JSONObject().put("type", "STRING"))
            put("action", JSONObject().apply {
                put("type", "STRING")
                put("enum", JSONArray(AgentActionType.entries.map { it.name }))
            })
            put("target_bounds", JSONObject().apply {
                put("type", "ARRAY")
                put("items", JSONObject().put("type", "INTEGER"))
                put("minItems", 4)
                put("maxItems", 4)
            })
            put("multi_tap_config", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject().apply {
                    put("count", JSONObject().put("type", "INTEGER"))
                    put("tap_duration_ms", JSONObject().put("type", "INTEGER"))
                    put("interval_ms", JSONObject().put("type", "INTEGER"))
                })
            })
            put("input_text", JSONObject().put("type", "STRING"))
            put("wait_after_ms", JSONObject().put("type", "INTEGER"))
        })
        put("propertyOrdering", JSONArray(listOf("reasoning", "action", "target_bounds", "multi_tap_config", "input_text", "wait_after_ms")))
    }
}
