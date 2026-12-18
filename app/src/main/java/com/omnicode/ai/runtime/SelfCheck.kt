package com.omnicode.ai.runtime

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.Base64
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.resume

/**
 * ধাপ ১ — এজেন্টের "চোখ": সেলফ-চেক লুপ।
 *
 * The agent builds an HTML page but cannot see the result. This object
 * renders the page in a hidden WebView, screenshots it, and sends the
 * screenshot to the user's own vision combo through OmniRoute, which
 * replies with a concrete list of visual problems (or OK). The screen
 * then feeds that list back to the code combo to fix, up to 3 rounds.
 * No combo or model is hardcoded: the caller resolves the user's
 * vision combo from their dashboard list.
 */
object SelfCheck {

    data class Critique(val ok: Boolean, val text: String)

    /** Newest HTML file to check: prefer files the run just changed. */
    fun findHtmlFile(workspace: File, changedFiles: List<String>): File? {
        for (rel in changedFiles) {
            if (rel.endsWith(".html", ignoreCase = true)) {
                val f = File(workspace, rel)
                if (f.isFile) return f
            }
        }
        // Otherwise the most recently modified .html near the workspace root.
        val candidates = mutableListOf<File>()
        workspace.listFiles()?.forEach { f ->
            if (f.isFile && f.name.endsWith(".html", ignoreCase = true)) candidates.add(f)
            else if (f.isDirectory && !f.name.startsWith(".")) {
                f.listFiles()?.forEach { inner ->
                    if (inner.isFile && inner.name.endsWith(".html", ignoreCase = true)) {
                        candidates.add(inner)
                    }
                }
            }
        }
        return candidates.maxByOrNull { it.lastModified() }
    }

    /**
     * Renders [htmlFile] in an off-screen WebView (phone-size viewport)
     * and saves a PNG screenshot. Returns null if rendering fails.
     */
    suspend fun captureScreenshot(context: Context, htmlFile: File): File? =
        withContext(Dispatchers.Main) {
            val width = 390
            val height = 780
            val webView = WebView(context)
            try {
                webView.settings.javaScriptEnabled = true
                webView.settings.domStorageEnabled = true
                webView.settings.loadWithOverviewMode = true
                webView.settings.useWideViewPort = true
                webView.setInitialScale(100)
                val widthSpec = android.view.View.MeasureSpec.makeMeasureSpec(
                    width, android.view.View.MeasureSpec.EXACTLY
                )
                val heightSpec = android.view.View.MeasureSpec.makeMeasureSpec(
                    height, android.view.View.MeasureSpec.EXACTLY
                )
                webView.measure(widthSpec, heightSpec)
                webView.layout(0, 0, width, height)

                val loaded = withTimeoutOrNull(20000) {
                    suspendCancellableCoroutine<Boolean> { cont ->
                        webView.webViewClient = object : WebViewClient() {
                            override fun onPageFinished(view: WebView?, url: String?) {
                                if (cont.isActive) cont.resume(true)
                            }
                        }
                        webView.loadUrl("file://" + htmlFile.absolutePath)
                    }
                }
                if (loaded != true) return@withContext null
                // Let animations/canvas draw a few frames before capturing.
                delay(1500)
                webView.measure(widthSpec, heightSpec)
                webView.layout(0, 0, width, height)

                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bitmap)
                webView.draw(canvas)

                val dir = File(context.filesDir, "selfcheck").apply { mkdirs() }
                val out = File(dir, "shot_${System.currentTimeMillis()}.png")
                out.outputStream().use { stream ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)
                }
                bitmap.recycle()
                out
            } catch (e: Exception) {
                null
            } finally {
                try {
                    webView.stopLoading()
                    webView.destroy()
                } catch (_: Exception) {
                }
            }
        }

    /**
     * Sends the screenshot to the user's vision combo via OmniRoute and
     * asks for a strict visual verdict. Throws with a readable message
     * (HTTP code included) when the gateway or combo fails, so the UI
     * can show the real error instead of pretending it checked.
     */
    suspend fun critique(
        context: Context,
        screenshot: File,
        userTask: String,
        visionCombo: String
    ): Critique = withContext(Dispatchers.IO) {
        val bytes = screenshot.readBytes()
        val base64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
        val prompt = """
            You are a strict visual QA reviewer. The attached screenshot shows a web page an AI agent just built.
            The user's original request was: "$userTask"

            Look ONLY at what is visible in the screenshot. Check:
            1. Is the main subject actually visible and complete (nothing important missing)?
            2. Are elements in the right places, or clustered/overlapping/cut off?
            3. Is text readable, correct language, not garbled?
            4. Does it look polished and beautiful, or broken/empty?

            Reply in Bengali. First line must be exactly "VERDICT: OK" if it looks correct and polished,
            or "VERDICT: FIX" if there are problems. After that, if FIX, list each concrete problem
            as a short bullet with what to change. Do not invent problems that are not visible.
            If the page is blank or broken, that is FIX with the blank/broken state as the first bullet.
        """.trimIndent()

        val content = JSONArray()
            .put(JSONObject().put("type", "text").put("text", prompt))
            .put(
                JSONObject().put("type", "image_url").put(
                    "image_url",
                    JSONObject().put("url", "data:image/png;base64,$base64")
                )
            )
        val body = JSONObject()
            .put("model", visionCombo)
            .put(
                "messages",
                JSONArray().put(JSONObject().put("role", "user").put("content", content))
            )
            .put("max_tokens", 800)

        val key = SecureStore.getApiKey(context).ifBlank { "sk_omniroute" }
        val conn = URL("http://127.0.0.1:20128/v1/chat/completions")
            .openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 15000
        conn.readTimeout = 120000
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("Authorization", "Bearer $key")
        conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }

        val code = conn.responseCode
        val responseText = try {
            (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.readText().orEmpty()
        } catch (e: Exception) {
            ""
        }
        if (code !in 200..299) {
            throw IllegalStateException(
                "Vision কম্বো উত্তর দেয়নি (HTTP $code): ${responseText.take(300)}"
            )
        }
        val text = JSONObject(responseText)
            .optJSONArray("choices")?.optJSONObject(0)
            ?.optJSONObject("message")?.optString("content").orEmpty().trim()
        if (text.isBlank()) {
            throw IllegalStateException("Vision কম্বো খালি উত্তর দিয়েছে")
        }
        val ok = text.lineSequence().firstOrNull()
            ?.contains("VERDICT: OK", ignoreCase = true) == true
        Critique(ok = ok, text = text)
    }
}
