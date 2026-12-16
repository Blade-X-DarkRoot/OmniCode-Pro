package com.omnicode.ai.ui.screens

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import com.omnicode.ai.runtime.BackupManager
import com.omnicode.ai.runtime.ComboPresets
import com.omnicode.ai.runtime.LinuxRuntimeManager
import com.omnicode.ai.runtime.SecureStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState as rememberHScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun AiProvidersScreen(runtime: LinuxRuntimeManager) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("omnicode_keys", Context.MODE_PRIVATE) }
    val omniRunning by runtime.isOmniRouteRunning.collectAsState()
    val scope = rememberCoroutineScope()

    var showWebDashboard by remember { mutableStateOf(false) }
    var useLocalOmniRoute by remember { mutableStateOf(prefs.getBoolean("use_omniroute", true)) }
    var customEndpoint by remember { mutableStateOf(prefs.getString("custom_endpoint", "https://openrouter.ai/api/v1") ?: "") }
    var apiKey by remember { mutableStateOf(SecureStore.getApiKey(context)) }
    var showApiKey by remember { mutableStateOf(false) }
    var model by remember { mutableStateOf(prefs.getString("model", "code") ?: "") }
    var statusMsg by remember { mutableStateOf("") }
    var backupPassword by remember { mutableStateOf("") }
    var backupBusy by remember { mutableStateOf(false) }
    var newComboName by remember { mutableStateOf("") }
    var newComboModels by remember { mutableStateOf("") }
    var comboBusy by remember { mutableStateOf(false) }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        if (uri != null) {
            backupBusy = true
            scope.launch {
                val out = context.contentResolver.openOutputStream(uri)
                statusMsg = if (out == null) "ফাইলটা তৈরি করা যায়নি।"
                else BackupManager.export(context, runtime, out, backupPassword).message
                backupBusy = false
            }
        }
    }
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            backupBusy = true
            scope.launch {
                val input = context.contentResolver.openInputStream(uri)
                val result = if (input == null) null
                else BackupManager.import(context, runtime, input, backupPassword)
                statusMsg = result?.message ?: "ফাইলটা খোলা যায়নি।"
                if (result?.ok == true) {
                    // Refresh the fields above from the restored settings.
                    useLocalOmniRoute = prefs.getBoolean("use_omniroute", true)
                    customEndpoint = prefs.getString("custom_endpoint", "") ?: ""
                    model = prefs.getString("model", "code") ?: ""
                    apiKey = SecureStore.getApiKey(context)
                }
                backupBusy = false
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize().padding(12.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("OmniRoute API সেটআপ", style = MaterialTheme.typography.titleLarge)
            Button(onClick = { showWebDashboard = !showWebDashboard }) {
                Text(if (showWebDashboard) "Model Config" else "OmniRoute UI")
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        if (showWebDashboard) {
            if (!omniRunning) {
                Button(onClick = { scope.launch { runtime.startOmniRoute() } }) {
                    Text("Start OmniRoute Server (:20128)")
                }
            }
            Button(onClick = {
                context.startActivity(
                    Intent(Intent.ACTION_VIEW, Uri.parse("http://127.0.0.1:20128/dashboard"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }) {
                Text("Open in Browser")
            }
            AndroidView(
                factory = { ctx ->
                    WebView(ctx).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.databaseEnabled = true
                        settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                        // Look like normal mobile Chrome instead of an embedded WebView.
                        settings.userAgentString = settings.userAgentString
                            .replace("; wv", "")
                            .replace(" Version/4.0", "")
                        runtime.appendServiceLog("[Dashboard] WebView: ${WebView.getCurrentWebViewPackage()?.versionName}")
                        CookieManager.getInstance().setAcceptCookie(true)
                        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                        // Show JavaScript and network errors in the app's Terminal logs.
                        webChromeClient = object : WebChromeClient() {
                            override fun onConsoleMessage(m: ConsoleMessage?): Boolean {
                                if (m != null && m.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                                    runtime.appendServiceLog("[Dashboard JS] ${m.message()} (${m.sourceId()}:${m.lineNumber()})")
                                }
                                return true
                            }
                        }
                        webViewClient = object : WebViewClient() {
                            override fun onPageFinished(view: WebView?, url: String?) {
                                CookieManager.getInstance().flush()
                                runtime.appendServiceLog("[Dashboard] Loaded: $url")
                            }
                            override fun onRenderProcessGone(view: WebView?, detail: android.webkit.RenderProcessGoneDetail?): Boolean {
                                runtime.appendServiceLog("[Dashboard] WebView crashed (crash=${detail?.didCrash()})")
                                return true
                            }
                            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                                runtime.appendServiceLog("[Dashboard Load Error] ${request?.url} -> ${error?.description}")
                            }
                            override fun onReceivedHttpError(view: WebView?, request: WebResourceRequest?, errorResponse: WebResourceResponse?) {
                                runtime.appendServiceLog("[Dashboard HTTP ${errorResponse?.statusCode}] ${request?.url}")
                            }
                        }
                        loadUrl("http://localhost:20128/dashboard")
                    }
                },
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Column(
                modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Switch(checked = useLocalOmniRoute, onCheckedChange = { useLocalOmniRoute = it })
                    Text("অ্যাপের ভেতরের OmniRoute ব্যবহার করো (127.0.0.1:20128)")
                }

                if (!useLocalOmniRoute) {
                    OutlinedTextField(
                        value = customEndpoint,
                        onValueChange = { customEndpoint = it },
                        label = { Text("OpenAI-Compatible Base URL (e.g. https://openrouter.ai/api/v1)") },
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                OutlinedTextField(
                    value = apiKey,
                    onValueChange = { apiKey = it },
                    label = { Text("OmniRoute API Key") },
                    visualTransformation = if (showApiKey) VisualTransformation.None
                        else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { showApiKey = !showApiKey }) {
                            Icon(
                                if (showApiKey) Icons.Default.VisibilityOff
                                else Icons.Default.Visibility,
                                contentDescription = "Show or hide API key"
                            )
                        }
                    },
                    supportingText = { Text("ড্যাশবোর্ডের API Keys থেকে তৈরি করা key বসাও। ফাঁকা রাখলে sk_omniroute ব্যবহার হবে। Key এনক্রিপ্ট করে রাখা হয়।") },
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = model,
                    onValueChange = { model = it },
                    label = { Text("কম্বোর নাম (যেমন My-Agent-copy, Code, plan)") },
                    modifier = Modifier.fillMaxWidth()
                )

                Text(
                    "সেভ করলেই অ্যাপ নিজে opencode.json বানিয়ে দেবে:\n" +
                        "{ \"provider\": { \"omniroute\": { \"options\": " +
                        "{ \"baseURL\": \"http://127.0.0.1:20128/v1\", \"apiKey\": \"...\" }, " +
                        "\"models\": { \"" + model.ifBlank { "code" } + "\": {} } } }, " +
                        "\"model\": \"omniroute/" + model.ifBlank { "code" } + "\" }",
                    style = MaterialTheme.typography.bodySmall
                )

                Button(
                    onClick = {
                        prefs.edit()
                            .putBoolean("use_omniroute", useLocalOmniRoute)
                            .putString("custom_endpoint", customEndpoint)
                            .putString("model", model)
                            .apply()
                        SecureStore.setApiKey(context, apiKey)
                        runtime.syncOpenCodeConfig()
                        statusMsg = "সেভ হয়ে গেছে! opencode.json তৈরি হয়েছে — model: omniroute/" + model
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("সেভ করো") }

                HorizontalDivider()

                Text("অ্যাপ থেকেই নতুন কম্বো যোগ করো", style = MaterialTheme.typography.titleMedium)
                Text(
                    "কম্বোর নাম আর মডেল ID গুলো দিলেই কম্বো তৈরি হয়ে যাবে—ড্যাশবোর্ডে যেতে হবে না। " +
                        "মডেলগুলো উপরেরটা আগে, fail করলে পরেরটা (Priority)।",
                    style = MaterialTheme.typography.bodyMedium
                )
                OutlinedTextField(
                    value = newComboName,
                    onValueChange = { newComboName = it },
                    label = { Text("কম্বোর নাম (যেমন Code, My-Agent-copy)") },
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = newComboModels,
                    onValueChange = { newComboModels = it },
                    label = { Text("মডেল ID গুলো, প্রতি লাইনে একটা") },
                    placeholder = {
                        Text("gemini/gemini-3-flash-preview\ngroq/openai/gpt-oss-120b\nnvidia/nvidia/nemotron-3-ultra-550b-a55b")
                    },
                    minLines = 3,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = {
                            comboBusy = true
                            scope.launch {
                                statusMsg = createComboInOmniRoute(
                                    runtime, apiKey, newComboName, newComboModels
                                ) { created ->
                                    model = created
                                    val known = prefs.getString("known_combos", "").orEmpty()
                                        .split("\n").map { it.trim() }.filter { it.isNotEmpty() }
                                    prefs.edit().putString("model", created)
                                        .putString("last_combo", created)
                                        .putString(
                                            "known_combos",
                                            (known + created).distinct().joinToString("\n")
                                        ).apply()
                                    SecureStore.setApiKey(context, apiKey)
                                    runtime.syncOpenCodeConfig()
                                }
                                comboBusy = false
                            }
                        },
                        enabled = !comboBusy && newComboName.isNotBlank() && newComboModels.isNotBlank(),
                        modifier = Modifier.weight(1f)
                    ) { Text(if (comboBusy) "যোগ হচ্ছে…" else "কম্বো যোগ করো") }
                    OutlinedButton(
                        onClick = {
                            comboBusy = true
                            scope.launch {
                                statusMsg = listOmniRouteCombos(runtime, apiKey)
                                comboBusy = false
                            }
                        },
                        enabled = !comboBusy,
                        modifier = Modifier.weight(1f)
                    ) { Text("আমার কম্বোগুলো দেখাও") }
                }

                HorizontalDivider()

                Text("সেটআপ ব্যাকআপ ও রিস্টোর", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Provider connection, combo আর API key এক ফাইলে ব্যাকআপ রাখো। " +
                        "অ্যাপ নতুন করে ইনস্টল/বিল্ড করলে রিস্টোর করলেই আগের সেটআপ ফিরে আসবে, " +
                        "আবার provider connect করতে হবে না।",
                    style = MaterialTheme.typography.bodyMedium
                )
                OutlinedTextField(
                    value = backupPassword,
                    onValueChange = { backupPassword = it },
                    label = { Text("ব্যাকআপ পাসওয়ার্ড (ঐচ্ছিক)") },
                    visualTransformation = PasswordVisualTransformation(),
                    supportingText = {
                        Text("পাসওয়ার্ড দিলে ফাইল এনক্রিপ্ট হবে—ভুলে গেলে রিস্টোর করা যাবে না। পাসওয়ার্ড ছাড়া ফাইলের ভেতরে API key থাকে, তাই ফাইলটা কারো সঙ্গে শেয়ার করো না।")
                    },
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = {
                            val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
                            val ext = if (backupPassword.isEmpty()) "zip" else "omcbak"
                            exportLauncher.launch("omnicode-backup-$stamp.$ext")
                        },
                        enabled = !backupBusy,
                        modifier = Modifier.weight(1f)
                    ) { Text("ব্যাকআপ নাও") }
                    OutlinedButton(
                        onClick = { importLauncher.launch(arrayOf("*/*")) },
                        enabled = !backupBusy,
                        modifier = Modifier.weight(1f)
                    ) { Text("রিস্টোর করো") }
                }
                if (backupBusy) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp))
                        Text("কাজ চলছে… OmniRoute বন্ধ/চালু হতে একটু সময় লাগতে পারে।")
                    }
                }

                if (statusMsg.isNotEmpty()) {
                    Text(statusMsg, color = MaterialTheme.colorScheme.secondary)
                }
            }
        }
    }
}


/** Calls the local OmniRoute management API (same API the dashboard uses). */
private suspend fun omniRouteApi(
    runtime: LinuxRuntimeManager,
    apiKey: String,
    method: String,
    path: String,
    body: JSONObject?
): Pair<Int, String> = withContext(Dispatchers.IO) {
    if (!runtime.isOmniRouteRunning.value) runtime.startOmniRoute()
    val conn = URL("http://127.0.0.1:20128$path").openConnection() as HttpURLConnection
    conn.requestMethod = method
    conn.connectTimeout = 15000
    conn.readTimeout = 30000
    conn.setRequestProperty("Authorization", "Bearer " + apiKey.ifBlank { "sk_omniroute" })
    if (body != null) {
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
    }
    val code = conn.responseCode
    val text = try {
        (if (code in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader()?.readText().orEmpty()
    } catch (e: Exception) {
        ""
    }
    code to text
}

private suspend fun createComboInOmniRoute(
    runtime: LinuxRuntimeManager,
    apiKey: String,
    name: String,
    modelsText: String,
    onCreated: (String) -> Unit
): String {
    val comboName = name.trim()
    val modelIds = modelsText.split("\n", ",").map { it.trim() }.filter { it.isNotEmpty() }
    if (comboName.isEmpty() || modelIds.isEmpty()) return "কম্বোর নাম আর অন্তত একটা মডেল ID দাও।"
    val targets = JSONArray()
    modelIds.forEach { id ->
        val provider = id.substringBefore("/", "")
        val modelId = id.substringAfter("/", id)
        targets.put(
            JSONObject()
                .put("provider", provider)
                .put("model", modelId)
                .put("weight", 1)
        )
    }
    val payload = JSONObject()
        .put("name", comboName)
        .put("strategy", "priority")
        .put("targets", targets)
        .put("isActive", true)
    return try {
        val (code, text) = omniRouteApi(runtime, apiKey, "POST", "/api/combos", payload)
        if (code in 200..299) {
            onCreated(comboName)
            "কম্বো \"$comboName\" যোগ হয়ে গেছে (${modelIds.size}টি মডেল, Priority) আর সেটাই এখন সক্রিয় মডেল। Agent ট্যাবে গিয়ে কাজ দাও।"
        } else {
            "কম্বো যোগ করা যায়নি (HTTP $code): " + text.take(300)
        }
    } catch (e: Exception) {
        "কম্বো যোগ করা যায়নি: ${e.message} — OmniRoute চালু আছে কিনা দেখো।"
    }
}

private suspend fun listOmniRouteCombos(
    runtime: LinuxRuntimeManager,
    apiKey: String
): String {
    return try {
        val (code, text) = omniRouteApi(runtime, apiKey, "GET", "/api/combos", null)
        if (code !in 200..299) return "কম্বোর তালিকা আনা যায়নি (HTTP $code): " + text.take(300)
        val names = mutableListOf<String>()
        val trimmed = text.trim()
        val array = when {
            trimmed.startsWith("[") -> JSONArray(trimmed)
            else -> JSONObject(trimmed).optJSONArray("combos") ?: JSONArray()
        }
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val n = obj.optString("name")
            if (n.isNotBlank()) names.add(n)
        }
        if (names.isEmpty()) "এখনো কোনো কম্বো নেই। উপরে নাম আর মডেল ID দিয়ে যোগ করো।"
        else "তোমার কম্বোগুলো: " + names.joinToString(", ")
    } catch (e: Exception) {
        "কম্বোর তালিকা আনা যায়নি: ${e.message} — OmniRoute চালু আছে কিনা দেখো।"
    }
}
