package com.flexfly.ultron.ai

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Grounded web search for Ultron via Gemini generateContent + the google_search
 * tool. Same API key as the Live session.
 *
 * Quota resilience (real-world Oct 2026 behaviour of free-tier keys):
 * - The whole key shares ONE daily budget; heavy Live voice usage drains it, and
 *   then every model returns HTTP 429 RESOURCE_EXHAUSTED for the rest of the day.
 * - Per-minute buckets exist per model family, so one model 429ing does not mean
 *   the whole key is dry. [callSearchApi] therefore walks a model CHAIN, skipping
 *   models that 429'd within the last ~75s, and reads the error text to tell a
 *   per-minute hiccup from the hard daily cap.
 * - Failures surface as friendly Hinglish lines ("limit", not "fail fail") so
 *   Ultron never sounds broken.
 */
// NOTE: an object (singleton) — ToolHandler calls WebAnswerClient.search statically.
object WebAnswerClient {

    private const val TAG = "WebAnswerClient"

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    // Newest first per the key's own model list (Oct 2026); Lite models last —
    // same-family quota, but worth trying when the big ones are cooling off.
    private val MODEL_CHAIN = listOf(
        "gemini-3.8-flash",
        "gemini-3.7-flash",
        "gemini-3.6-flash",
        "gemini-3.5-flash",
        "gemini-flash-latest",
        "gemini-3.5-flash-lite",
        "gemini-3.1-flash-lite",
    )

    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

    /**
     * Per-model 429 cooldown: epoch-ms until which a model is skipped in the chain
     * (per-minute quota buckets don't reset faster than this).
     */
    private val busyUntil = ConcurrentHashMap<String, Long>()

    /** Set once the key's daily budget is observed dry — skip the chain for a while. */
    @Volatile private var dailyDryUntil: Long = 0L

    /** The message Google returned when the daily budget dried — surfaced verbatim-ish. */
    @Volatile private var dailyDryMessage: String? = null

    private class QuotaException(val isDaily: Boolean, message: String) : Exception(message)

    /**
     * Runs a grounded web search for [query] using [apiKey]. Delivers a short
     * spoken-friendly answer to [onResult], or a plain failure line to [onError] —
     * never throws into the caller's coroutine scope.
     */
    fun search(
        apiKey: String,
        query: String,
        onResult: (String) -> Unit,
        onError: (String) -> Unit,
    ) {
        if (apiKey.isBlank()) {
            onError("Boss, Gemini API key settings mein daal do, phir search turant chalega.")
            return
        }
        if (query.isBlank()) {
            onError("Boss, kya search karna hai batao.")
            return
        }
        scope.launch {
            try {
                val answer = callSearchApi(apiKey, query)
                if (answer.isNullOrBlank()) {
                    onError("Boss, search se kuch clear jawaab nahi mila. Dobara try karun?")
                } else {
                    onResult(answer)
                }
            } catch (e: QuotaException) {
                Log.e(TAG, "❌ Web search quota: ${e.message}", e)
                if (e.isDaily) {
                    onError(
                        "Boss, search ki aaj ki free Google limit poori ho chuki hai — " +
                            "aaj kaafi use ho chuki. Ek-do ghante baad ya kal subah try " +
                            "karne se pakka chalega. Tab tak jo yaad hai wo bata deta hun."
                    )
                } else {
                    onError(
                        "Boss, search thodi busy hai — Google ki per-minute limit chal rahi hai. " +
                            "Ek-ek minute baad same sawal dobara poochh lena, pakka kar dunga."
                    )
                }
            } catch (e: Exception) {
                Log.e(TAG, "❌ Web search failed: ${e.message}", e)
                onError("Boss, web search is waqt tak na chal paayi: ${e.message ?: "network error"}.")
            }
        }
    }

    /** Tries the model chain until one speaks; throws QuotaException with the verdict. */
    private fun callSearchApi(apiKey: String, query: String): String? {
        if (System.currentTimeMillis() < dailyDryUntil) {
            throw QuotaException(true, dailyDryMessage ?: "daily quota drained")
        }
        val now = System.currentTimeMillis()
        var lastMinuteQuota = false

        for (model in MODEL_CHAIN) {
            val ready = busyUntil[model] ?: 0L
            if (now < ready) continue
            try {
                val answer = callSearchOnModel(apiKey, model, query)
                Log.d(TAG, "✅ search OK on $model")
                dailyDryUntil = 0L
                return answer
            } catch (e: QuotaException) {
                if (e.isDaily) throw e
                lastMinuteQuota = true
                busyUntil[model] = now + MINUTE_COOLDOWN_MS
                Log.w(TAG, "⏳ $model rate-limited (minute bucket) — cooling off, next model")
            }
        }

        if (lastMinuteQuota) {
            throw QuotaException(
                false,
                "all ${MODEL_CHAIN.size} chain models rate-limited (minute buckets)",
            )
        }
        // No model was even picked (everything cooling off) — treat like minute-limit.
        throw QuotaException(false, "all chain models cooling off")
    }

    /** Single model attempt. Throws QuotaException(isDaily) on hard daily caps. */
    private fun callSearchOnModel(apiKey: String, model: String, query: String): String? {
        val payload = buildPayload(query)
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"
        val request = Request.Builder()
            .url(url)
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .header("x-goog-api-key", apiKey)
            .build()

        client.newCall(request).execute().use { response ->
            val bodyStr = response.body?.string() ?: ""
            Log.d(TAG, "generateContent($model) → HTTP ${response.code}")

            if (!response.isSuccessful) {
                handleHttpFailure(model, response, bodyStr)
            }

            val json = JSONObject(bodyStr)
            if (json.has("error")) {
                handleHttpFailure(model, response, bodyStr, fromErrorBlock = true)
            }

            val candidate = json.optJSONArray("candidates")?.optJSONObject(0)
            val answer = candidate
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
                ?.let { parts ->
                    buildString {
                        for (i in 0 until parts.length()) {
                            val t = parts.optJSONObject(i)?.optString("text", "").orEmpty()
                            if (t.isNotBlank()) append(t)
                        }
                    }.trim()
                }

            logCitations(candidate?.optJSONObject("groundingMetadata"))

            return answer?.takeIf { it.isNotBlank() }
        }
    }

    /** 4xx/5xx triage: daily vs minute quota vs dead model vs everything else. */
    private fun handleHttpFailure(model: String, response: Response, bodyStr: String, fromErrorBlock: Boolean = false) {
        val code = response.code
        val message = try {
            JSONObject(if (fromErrorBlock || bodyStr.trimStart().startsWith("{")) bodyStr else "{}")
                .optJSONObject("error")?.optString("message", "HTTP $code") ?: "HTTP $code"
        } catch (e: Exception) {
            "HTTP $code"
        }
        Log.e(TAG, "Search error ($code) on $model: $message")

        if (code == 429) {
            // Distinguish the hard daily cap from a refillable minute bucket.
            // Quota metric ids embed PerDay / PerMinute tokens in the error details.
            val daily = bodyStr.contains("PerDay", ignoreCase = true) ||
                message.contains("per day", ignoreCase = true)
            if (daily) {
                dailyDryMessage = message
                dailyDryUntil = System.currentTimeMillis() + DAILY_RETRY_HINT_MS
                throw QuotaException(true, message)
            }
            throw QuotaException(false, message)
        }
        if (code == 400) throw Exception("Bad request (model/tool mismatch on $model)")
        if (code == 401 || code == 403) throw Exception("Invalid API key ya access nahi hai")
        if (code == 404) throw Exception("Model not found: $model")
        if (code == 503 || code == 502 || code == 500) throw Exception("Google server down ($code)")
        throw Exception("HTTP $code: ${message.take(160)}")
    }

    private fun buildPayload(query: String): JSONObject = JSONObject().apply {
        put("contents", JSONArray().apply {
            put(JSONObject().apply {
                put("role", "user")
                put("parts", JSONArray().put(JSONObject().apply {
                    put(
                        "text",
                        "Answer this using current web information, concisely and " +
                            "conversationally for a spoken reply. No markdown, no bullet " +
                            "points, no URLs in the answer. Question: $query",
                    )
                }))
            })
        })
        // Enable Google Search grounding (current models use the `google_search` tool).
        put("tools", JSONArray().put(JSONObject().put("google_search", JSONObject())))
        // Docs recommend temperature 1.0 for ideal grounded results.
        put("generationConfig", JSONObject().put("temperature", 1.0))
    }

    /**
     * Extracts source citations from `groundingMetadata.groundingChunks[].web` and logs
     * them. Intentionally NOT surfaced to the spoken reply — logged/stored only, per spec.
     */
    private fun logCitations(groundingMetadata: JSONObject?) {
        if (groundingMetadata == null) {
            Log.d(TAG, "No groundingMetadata (answer may be ungrounded)")
            return
        }
        val queries = groundingMetadata.optJSONArray("webSearchQueries")
        if (queries != null && queries.length() > 0) {
            Log.d(TAG, "🔎 Search queries: ${queries.join(", ")}")
        }
        val chunks = groundingMetadata.optJSONArray("groundingChunks") ?: return
        for (i in 0 until chunks.length()) {
            val web = chunks.optJSONObject(i)?.optJSONObject("web") ?: continue
            val title = web.optString("title", "?")
            val uri = web.optString("uri", "?")
            Log.d(TAG, "📎 Source ${i + 1}: $title — $uri")
        }
    }

    // Constants (object-level, no companion needed)
    private const val MINUTE_COOLDOWN_MS: Long = 75_000L
    /** After the day-cap is known dry, stop hammering the chain for 10 minutes. */
    private const val DAILY_RETRY_HINT_MS: Long = 10 * 60_000L
}
