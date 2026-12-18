package com.omnicode.ai.ui.screens

import android.content.Context
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import android.widget.Toast
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.draw.clip
import android.graphics.BitmapFactory
import androidx.compose.ui.unit.dp
import com.omnicode.ai.runtime.AgentEvent
import com.omnicode.ai.runtime.AgentMode
import com.omnicode.ai.runtime.AiCodingAgentEngine
import com.omnicode.ai.runtime.ComboPresets
import com.omnicode.ai.runtime.SecureStore
import com.omnicode.ai.runtime.SelfCheck
import com.omnicode.ai.ui.components.MarkdownText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

data class AgentMsg(
    val role: String,
    val content: String,
    val combo: String = "",
    val time: String = "",
    val image: String = ""
)

private data class ToolLine(val name: String, val detail: String, val finished: Boolean)

/**
 * Agent run state that lives outside the screen. Leaving the Agent tab
 * (or the app UI) must not cancel a running task or lose the chat:
 * the run continues in this scope and the screen rebinds to the same
 * state when the user comes back.
 */
private object AgentSession {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    var loaded = false
    var appContext: Context? = null
    val messages = mutableStateListOf<AgentMsg>()
    val toolLines = mutableStateListOf<ToolLine>()
    val input = mutableStateOf("")
    val isWorking = mutableStateOf(false)
    val mode = mutableStateOf(AgentMode.BUILD)
    val checkpoint = mutableStateOf(true)
    val selectedModel = mutableStateOf("auto-task")
    val statusLine = mutableStateOf("")
    val streamingText = mutableStateOf("")
    val elapsedSec = mutableStateOf(0)
    val lastChangedFiles = mutableStateOf<List<String>>(emptyList())
    val canRevert = mutableStateOf(false)
    val dashboardCombos = mutableStateListOf<String>()
    val comboLoadError = mutableStateOf("")
    val chatId = mutableStateOf("")
    val selfCheck = mutableStateOf(true)
    @Volatile var stopRequested = false
}

private const val WELCOME =
    "আমি আপনার /workspace প্রজেক্টে সরাসরি Claude Code CLI এবং OmniRoute কম্বো ব্যবহার করে কাজ করার জন্য প্রস্তুত।\n\n" +
        "কী প্রজেক্ট তৈরি বা এডিট করতে হবে লিখুন। Plan মোডে আগে পরিকল্পনা দেখাব, Build মোডে সরাসরি কোড লিখব।"

@Composable
fun AiAgentScreen(agentEngine: AiCodingAgentEngine) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("omnicode_keys", Context.MODE_PRIVATE) }
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()

    // Bind to the session that survives leaving this screen.
    if (!AgentSession.loaded) {
        AgentSession.loaded = true
        AgentSession.appContext = context.applicationContext
        AgentSession.chatId.value = prefs.getString("current_chat_id", "") ?: ""
        if (AgentSession.chatId.value.isBlank()) {
            AgentSession.chatId.value = System.currentTimeMillis().toString()
            prefs.edit().putString("current_chat_id", AgentSession.chatId.value).apply()
            // migrate old single-chat file into this chat
            val old = File(context.filesDir, "agent_chat.json")
            if (old.exists()) old.copyTo(chatFile(context, AgentSession.chatId.value), overwrite = true)
        }
        AgentSession.messages.addAll(loadChat(context, AgentSession.chatId.value))
        AgentSession.selectedModel.value =
            prefs.getString("model", "auto-task") ?: "auto-task"
        AgentSession.selfCheck.value = prefs.getBoolean("self_check", true)
    }
    var input by AgentSession.input
    var isWorking by AgentSession.isWorking
    var mode by AgentSession.mode
    var checkpoint by AgentSession.checkpoint
    var selectedModel by AgentSession.selectedModel
    var modelMenuOpen by remember { mutableStateOf(false) }
    var statusLine by AgentSession.statusLine
    var streamingText by AgentSession.streamingText
    var elapsedSec by AgentSession.elapsedSec
    var lastChangedFiles by AgentSession.lastChangedFiles
    var canRevert by AgentSession.canRevert
    var showRevertConfirm by remember { mutableStateOf(false) }
    var selfCheck by AgentSession.selfCheck
    var showChatList by remember { mutableStateOf(false) }
    var editIndex by remember { mutableStateOf(-1) }
    var editText by remember { mutableStateOf("") }

    val messages = AgentSession.messages
    val toolLines = AgentSession.toolLines

    fun persist() = saveChat(AgentSession.appContext ?: context, AgentSession.chatId.value, messages)

    // Load the user's real combos from OmniRoute so the picker shows
    // exactly what exists in the dashboard. Tries the saved API key
    // first, then no auth (local setups often allow it).
    fun loadCombos() {
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                val key = SecureStore.getApiKey(context).ifBlank { "sk_omniroute" }
                var lastError = ""
                for (auth in listOf("Bearer $key", null)) {
                    try {
                        val conn = URL("http://127.0.0.1:20128/api/combos")
                            .openConnection() as HttpURLConnection
                        conn.connectTimeout = 8000
                        conn.readTimeout = 15000
                        if (auth != null) conn.setRequestProperty("Authorization", auth)
                        val code = conn.responseCode
                        if (code !in 200..299) {
                            lastError = "HTTP $code"
                            continue
                        }
                        val text = conn.inputStream.bufferedReader().readText().trim()
                        val array = when {
                            text.startsWith("[") -> JSONArray(text)
                            else -> JSONObject(text).optJSONArray("combos") ?: JSONArray()
                        }
                        val names = buildList {
                            for (i in 0 until array.length()) {
                                val n = array.optJSONObject(i)?.optString("name").orEmpty()
                                if (n.isNotBlank()) add(n)
                            }
                        }
                        return@withContext names to ""
                    } catch (e: Exception) {
                        lastError = e.message ?: "সংযোগ হয়নি"
                    }
                }
                emptyList<String>() to lastError
            }
            val (names, error) = result
            if (names.isNotEmpty()) {
                AgentSession.dashboardCombos.clear()
                AgentSession.dashboardCombos.addAll(names)
                AgentSession.comboLoadError.value = ""
                prefs.edit().putString("known_combos", names.joinToString("\n")).apply()
            } else {
                AgentSession.comboLoadError.value = error
            }
        }
    }
    LaunchedEffect(Unit) { loadCombos() }

    val extraItems = (if (isWorking) 1 else 0) +
        (if (streamingText.isNotBlank()) 1 else 0) +
        (if (lastChangedFiles.isNotEmpty()) 1 else 0)
    LaunchedEffect(messages.size, streamingText, toolLines.size, extraItems) {
        val total = messages.size + extraItems
        if (total > 0) listState.animateScrollToItem(total - 1)
    }

    // One agent run; returns (success, changedFiles) from its Finished event.
    suspend fun runOnce(prompt: String, model: String, useCheckpoint: Boolean): Pair<Boolean, List<String>> {
        var success = false
        var changed: List<String> = emptyList()
        streamingText = ""
        toolLines.clear()
        agentEngine.runAgentTask(
            userPrompt = prompt,
            mode = mode,
            modelOverride = model,
            availableCombos = AgentSession.dashboardCombos.toList(),
            checkpoint = useCheckpoint
        ) { event ->
            when (event) {
                is AgentEvent.Status -> statusLine = event.text
                is AgentEvent.Tool -> {
                    val line = ToolLine(event.name, event.detail, event.finished)
                    val existing = toolLines.indexOfLast {
                        it.name == event.name && it.detail == event.detail && !it.finished
                    }
                    if (existing >= 0) toolLines[existing] = line else toolLines.add(line)
                }
                is AgentEvent.AssistantText -> streamingText = event.text
                is AgentEvent.Finished -> {
                    streamingText = ""
                    success = event.success
                    changed = event.changedFiles
                    messages.add(AgentMsg("Agent", event.summary, combo = model, time = nowTime()))
                    lastChangedFiles = event.changedFiles
                    canRevert = event.canRevert
                    persist()
                }
            }
        }
        return success to changed
    }

    fun resolveCombo(role: String): String? =
        AgentSession.dashboardCombos.firstOrNull { it.equals(role, ignoreCase = true) }

    fun send(prompt: String) {
        if (prompt.isBlank() || isWorking) return
        messages.add(AgentMsg("You", prompt, combo = selectedModel, time = nowTime()))
        persist()
        input = ""
        isWorking = true
        AgentSession.stopRequested = false
        statusLine = "শুরু হচ্ছে..."
        lastChangedFiles = emptyList()
        canRevert = false
        AgentSession.scope.launch {
            elapsedSec = 0
            val timer = launch {
                while (isWorking) {
                    delay(1000)
                    if (isWorking) elapsedSec++
                }
            }
            try {
                val (success, changed) = runOnce(prompt, selectedModel, checkpoint)

                // ---- ধাপ ১: সেলফ-চেক লুপ (এজেন্টের চোখ) ----
                if (selfCheck && success && mode == AgentMode.BUILD &&
                    !AgentSession.stopRequested
                ) {
                    val workspace = File(agentEngine.workspaceDisplayPath())
                    val html = SelfCheck.findHtmlFile(workspace, changed)
                    val visionCombo = resolveCombo("vision")
                    if (html != null && visionCombo == null) {
                        messages.add(AgentMsg("Agent",
                            "👁️ সেলফ-চেক করা গেল না: তোমার কম্বোর তালিকায় vision নামে কোনো কম্বো পাইনি। " +
                                "ড্যাশবোর্ডে vision কম্বো থাকলে Agent ট্যাবে এসে পিকারটা একবার খুলে লিস্টটা লোড করো।",
                            time = nowTime()))
                        persist()
                    } else if (html != null && visionCombo != null) {
                        val codeCombo = resolveCombo("code") ?: selectedModel
                        var round = 1
                        while (round <= 3 && !AgentSession.stopRequested) {
                            statusLine = "👁️ সেলফ-চেক রাউন্ড $round: পেজের স্ক্রিনশট নিচ্ছে..."
                            val shot = SelfCheck.captureScreenshot(
                                AgentSession.appContext ?: context, html
                            )
                            if (shot == null) {
                                messages.add(AgentMsg("Agent",
                                    "👁️ সেলফ-চেক: ${html.name} রেন্ডার করে স্ক্রিনশট নেওয়া গেল না, তাই যাচাই বাদ দেওয়া হলো।",
                                    time = nowTime()))
                                persist()
                                break
                            }
                            statusLine = "👁️ সেলফ-চেক রাউন্ড $round: Vision কম্বো ($visionCombo) দেখছে..."
                            val critique = try {
                                SelfCheck.critique(
                                    AgentSession.appContext ?: context, shot, prompt, visionCombo
                                )
                            } catch (e: Exception) {
                                messages.add(AgentMsg("Agent",
                                    "👁️ সেলফ-চেক ব্যর্থ: ${e.message}",
                                    combo = visionCombo, time = nowTime(), image = shot.absolutePath))
                                persist()
                                break
                            }
                            messages.add(AgentMsg("Agent",
                                "👁️ সেলফ-চেক রাউন্ড $round — Vision কম্বো যা দেখলো:\n\n${critique.text}",
                                combo = visionCombo, time = nowTime(), image = shot.absolutePath))
                            persist()
                            if (critique.ok) {
                                messages.add(AgentMsg("Agent",
                                    "✅ সেলফ-চেক পাস: নিজে দেখে যাচাই করে ফাইনাল করা হলো (${html.name})।",
                                    time = nowTime()))
                                persist()
                                break
                            }
                            if (round == 3) {
                                messages.add(AgentMsg("Agent",
                                    "👁️ ৩ রাউন্ড সেলফ-চেক শেষ। উপরের সমস্যাগুলো এখনো থাকলে আমাকে বলো, আবার চেষ্টা করবো।",
                                    time = nowTime()))
                                persist()
                                break
                            }
                            statusLine = "🔧 সেলফ-চেক রাউন্ড $round: সমস্যাগুলো ঠিক করছে..."
                            val fixPrompt = "তুমি যে ${html.name} ফাইলটা বানিয়েছো, সেটা রেন্ডার করে দেখা হয়েছে। " +
                                "দৃশ্যমান সমস্যাগুলো হলো:\n\n${critique.text}\n\n" +
                                "এই সমস্যাগুলো ঠিক করো। শুধু ${html.name} ফাইলটাই বদলাও, " +
                                "বাকি সব ঠিকঠাক অংশ আগের মতোই রাখো। ঠিক করা শেষ হলে সংক্ষেপে বলো কী বদলালে।"
                            val (fixSuccess, _) = runOnce(fixPrompt, codeCombo, false)
                            if (!fixSuccess) break
                            round++
                        }
                    }
                }
            } catch (e: Exception) {
                messages.add(AgentMsg("Error", "${e.message}"))
                persist()
            } finally {
                isWorking = false
                statusLine = ""
                timer.cancel()
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 8.dp)) {
        // ---- Header ----
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.SmartToy, contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(8.dp))
                Text("OmniCode Agent", style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold)
            }
            Row {
                IconButton(enabled = !isWorking, onClick = { showChatList = true }) {
                    Icon(Icons.Default.History, contentDescription = "পুরনো চ্যাট")
                }
                IconButton(
                    enabled = !isWorking,
                    onClick = {
                        persist()
                        agentEngine.newSession()
                        AgentSession.chatId.value = System.currentTimeMillis().toString()
                        prefs.edit().putString("current_chat_id", AgentSession.chatId.value).apply()
                        messages.clear()
                        messages.add(AgentMsg("Agent", WELCOME))
                        lastChangedFiles = emptyList()
                        canRevert = false
                        persist()
                    }
                ) {
                    Icon(Icons.Default.Add, contentDescription = "New chat")
                }
            }
        }

        // ---- Info: which folder + which combo ----
        Card(
            modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant
            )
        ) {
            Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                Text(
                    "📁 ফোল্ডার: ${agentEngine.workspaceDisplayPath()}",
                    style = MaterialTheme.typography.bodySmall, maxLines = 2
                )
                Text(
                    "🤖 কম্বো: " + (ComboPresets.presets.firstOrNull { it.modelId == selectedModel }?.label
                        ?: selectedModel) +
                        if (isWorking) " (চলছে...)" else "",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }

        // ---- Controls: mode, model combo, checkpoint ----
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            FilterChip(
                selected = mode == AgentMode.BUILD,
                onClick = { mode = AgentMode.BUILD },
                label = { Text("Build") },
                leadingIcon = { Icon(Icons.Default.Build, null, Modifier.size(16.dp)) }
            )
            FilterChip(
                selected = mode == AgentMode.PLAN,
                onClick = { mode = AgentMode.PLAN },
                label = { Text("Plan") },
                leadingIcon = { Icon(Icons.Default.Lightbulb, null, Modifier.size(16.dp)) }
            )
            Box {
                AssistChip(
                    onClick = { modelMenuOpen = true; loadCombos() },
                    label = {
                        Text(
                            ComboPresets.presets.firstOrNull { it.modelId == selectedModel }?.label
                                ?: selectedModel,
                            maxLines = 1
                        )
                    },
                    trailingIcon = { Icon(Icons.Default.ArrowDropDown, null, Modifier.size(16.dp)) }
                )
                DropdownMenu(expanded = modelMenuOpen, onDismissRequest = { modelMenuOpen = false }) {
                    val pickerItems = if (AgentSession.dashboardCombos.isNotEmpty()) {
                        listOf(ComboPresets.presets.first()) +
                            AgentSession.dashboardCombos.map { name ->
                                ComboPresets.Preset(name, name, "তোমার OmniRoute কম্বো")
                            }
                    } else ComboPresets.presets
                    if (AgentSession.dashboardCombos.isEmpty() &&
                        AgentSession.comboLoadError.value.isNotBlank()
                    ) {
                        DropdownMenuItem(
                            text = {
                                Column {
                                    Text("কম্বো লোড হয়নি (${AgentSession.comboLoadError.value})")
                                    Text(
                                        "OmniRoute চালু আছে কিনা দেখো, আর ড্যাশবোর্ডের API Keys থেকে key বানিয়ে OmniRoute ট্যাবে বসাও",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            },
                            onClick = { loadCombos() }
                        )
                    }
                    pickerItems.forEach { preset ->
                        DropdownMenuItem(
                            text = {
                                Column {
                                    Text(preset.label)
                                    Text(preset.hint, style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            },
                            onClick = {
                                selectedModel = preset.modelId
                                prefs.edit().putString("model", preset.modelId)
                                    .apply {
                                        if (preset.modelId != ComboPresets.AUTO_TASK) {
                                            putString("last_combo", preset.modelId)
                                        }
                                    }.apply()
                                modelMenuOpen = false
                            }
                        )
                    }
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(checked = checkpoint, onCheckedChange = { checkpoint = it },
                modifier = Modifier.height(32.dp))
            Spacer(Modifier.width(6.dp))
            Text("Checkpoint (git) — রানের আগে সেভ, পরে Revert করা যাবে",
                style = MaterialTheme.typography.bodySmall)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(checked = selfCheck, onCheckedChange = {
                selfCheck = it
                prefs.edit().putBoolean("self_check", it).apply()
            }, modifier = Modifier.height(32.dp))
            Spacer(Modifier.width(6.dp))
            Text("👁️ নিজে দেখে ঠিক করো (সেলফ-চেক) — HTML বানালে স্ক্রিনশট নিয়ে Vision কম্বো দিয়ে যাচাই করে",
                style = MaterialTheme.typography.bodySmall)
        }

        // ---- Chat ----
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(vertical = 8.dp)
        ) {
            items(messages.withIndex().toList()) { (index, msg) ->
                MessageBubble(msg, onEdit = if (msg.role == "You" && !isWorking) {
                    { editIndex = index; editText = msg.content }
                } else null)
            }

            if (streamingText.isNotBlank()) {
                item {
                    MessageBubble(AgentMsg("Agent", streamingText))
                }
            }

            if (isWorking) {
                item {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant
                        )
                    ) {
                        Column(Modifier.padding(12.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                                Spacer(Modifier.width(10.dp))
                                Text(
                                    statusLine.ifBlank { "কাজ করছে..." } + "  (${elapsedSec}s)",
                                    style = MaterialTheme.typography.bodyMedium
                                )
                            }
                            toolLines.takeLast(6).forEach { tool ->
                                Spacer(Modifier.height(6.dp))
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(
                                        if (tool.finished) Icons.Default.CheckCircle
                                        else Icons.Default.HourglassEmpty,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                        tint = if (tool.finished)
                                            MaterialTheme.colorScheme.secondary
                                        else MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        tool.name + if (tool.detail.isNotBlank()) " — ${tool.detail}" else "",
                                        style = MaterialTheme.typography.bodySmall,
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (lastChangedFiles.isNotEmpty()) {
                item {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant
                        )
                    ) {
                        Column(Modifier.padding(12.dp)) {
                            Text(
                                "বদলানো ফাইল (${lastChangedFiles.size})",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold
                            )
                            lastChangedFiles.take(12).forEach { file ->
                                Text("• $file", style = MaterialTheme.typography.bodySmall)
                            }
                            if (lastChangedFiles.size > 12) {
                                Text("…আরও ${lastChangedFiles.size - 12}টি",
                                    style = MaterialTheme.typography.bodySmall)
                            }
                            if (canRevert) {
                                Spacer(Modifier.height(8.dp))
                                OutlinedButton(onClick = { showRevertConfirm = true }) {
                                    Icon(Icons.Default.Undo, null, Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("সব বদল ফিরিয়ে নাও (Revert)")
                                }
                            }
                        }
                    }
                }
            }
        }

        // ---- Quick prompts for a fresh chat ----
        if (messages.size <= 1 && !isWorking) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AssistChip(onClick = { send("আমার প্রজেক্টটা দেখে বলো এটা কী এবং কোথায় উন্নতি করা যায়") },
                    label = { Text("প্রজেক্ট বিশ্লেষণ") })
                AssistChip(onClick = { send("একটা নতুন Python প্রজেক্ট বানাও যেটা একটা টু-ডু লিস্ট অ্যাপ") },
                    label = { Text("নতুন প্রজেক্ট") })
                AssistChip(onClick = { send("প্রজেক্টে কোনো বাগ আছে কিনা খুঁজে ঠিক করো") },
                    label = { Text("বাগ ঠিক করো") })
            }
            Spacer(Modifier.height(8.dp))
        }

        // ---- Input ----
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Bottom
        ) {
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                modifier = Modifier.weight(1f),
                placeholder = { Text("কী বানাতে বা ঠিক করতে হবে লিখুন...") },
                maxLines = 4,
                shape = RoundedCornerShape(20.dp)
            )
            Spacer(Modifier.width(8.dp))
            if (isWorking) {
                FilledIconButton(
                    onClick = { AgentSession.stopRequested = true; agentEngine.stopCurrentTask() },
                    colors = IconButtonDefaults.filledIconButtonColors(
                        containerColor = MaterialTheme.colorScheme.error
                    )
                ) {
                    Icon(Icons.Default.Stop, contentDescription = "Stop agent")
                }
            } else {
                FilledIconButton(
                    onClick = { send(input) },
                    enabled = input.isNotBlank()
                ) {
                    Icon(Icons.Default.Send, contentDescription = "Run agent")
                }
            }
        }
    }

    if (showChatList) {
        val chats = remember(showChatList) { listChats(context) }
        AlertDialog(
            onDismissRequest = { showChatList = false },
            title = { Text("পুরনো চ্যাট") },
            text = {
                Column(Modifier.fillMaxWidth()) {
                    if (chats.isEmpty()) Text("কোনো পুরনো চ্যাট নেই")
                    chats.forEach { (id, title) ->
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            TextButton(
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    persist()
                                    AgentSession.chatId.value = id
                                    prefs.edit().putString("current_chat_id", id).apply()
                                    messages.clear()
                                    messages.addAll(loadChat(context, id))
                                    agentEngine.newSession()
                                    showChatList = false
                                }
                            ) {
                                Text(
                                    (if (id == AgentSession.chatId.value) "● " else "") + title,
                                    maxLines = 2
                                )
                            }
                            if (id != AgentSession.chatId.value) {
                                IconButton(onClick = {
                                    chatFile(context, id).delete()
                                    showChatList = false
                                    showChatList = true
                                }) {
                                    Icon(Icons.Default.Delete, contentDescription = "চ্যাট মুছো")
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showChatList = false }) { Text("বন্ধ করো") }
            }
        )
    }

    if (editIndex >= 0) {
        AlertDialog(
            onDismissRequest = { editIndex = -1 },
            title = { Text("বার্তা এডিট করো") },
            text = {
                OutlinedTextField(
                    value = editText,
                    onValueChange = { editText = it },
                    modifier = Modifier.fillMaxWidth(),
                    maxLines = 6
                )
            },
            confirmButton = {
                TextButton(
                    enabled = editText.isNotBlank(),
                    onClick = {
                        val idx = editIndex
                        val text = editText.trim()
                        editIndex = -1
                        // drop this message and everything after it, then resend
                        while (messages.size > idx) messages.removeAt(messages.lastIndex)
                        agentEngine.newSession()
                        persist()
                        send(text)
                    }
                ) { Text("এডিট করে আবার পাঠাও") }
            },
            dismissButton = {
                TextButton(onClick = { editIndex = -1 }) { Text("বাতিল") }
            }
        )
    }

    if (showRevertConfirm) {
        AlertDialog(
            onDismissRequest = { showRevertConfirm = false },
            title = { Text("সব বদল ফিরিয়ে নেবেন?") },
            text = { Text("Checkpoint-এর পর এজেন্ট যা যা বদলেছে বা নতুন বানিয়েছে, সব মুছে আগের অবস্থায় ফিরে যাবে।") },
            confirmButton = {
                TextButton(onClick = {
                    showRevertConfirm = false
                    scope.launch {
                        val msg = agentEngine.revertLastRun()
                        messages.add(AgentMsg("Agent", msg))
                        lastChangedFiles = emptyList()
                        canRevert = false
                        persist()
                    }
                }) { Text("হ্যাঁ, Revert করো") }
            },
            dismissButton = {
                TextButton(onClick = { showRevertConfirm = false }) { Text("না") }
            }
        )
    }
}

@Composable
private fun MessageBubble(msg: AgentMsg, onEdit: (() -> Unit)? = null) {
    val clipboard = LocalClipboardManager.current
    val ctx = LocalContext.current
    val isUser = msg.role == "You"
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start
    ) {
        Card(
            modifier = Modifier.fillMaxWidth(if (isUser) 0.85f else 1f),
            shape = RoundedCornerShape(
                topStart = 16.dp, topEnd = 16.dp,
                bottomStart = if (isUser) 16.dp else 4.dp,
                bottomEnd = if (isUser) 4.dp else 16.dp
            ),
            colors = CardDefaults.cardColors(
                containerColor = if (isUser)
                    MaterialTheme.colorScheme.primary.copy(alpha = 0.22f)
                else MaterialTheme.colorScheme.surface
            )
        ) {
            Column(Modifier.padding(12.dp)) {
                Text(
                    if (isUser) "আপনি" else msg.role,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Bold
                )
                if (msg.combo.isNotBlank() || msg.time.isNotBlank()) {
                    Text(
                        listOf(
                            if (msg.combo.isNotBlank()) "কম্বো: ${msg.combo}" else "",
                            msg.time
                        ).filter { it.isNotBlank() }.joinToString("  •  "),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (msg.image.isNotBlank()) {
                    val bmp = remember(msg.image) {
                        try { BitmapFactory.decodeFile(msg.image) } catch (_: Exception) { null }
                    }
                    if (bmp != null) {
                        Spacer(Modifier.height(6.dp))
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = "সেলফ-চেক স্ক্রিনশট",
                            modifier = Modifier.fillMaxWidth()
                                .heightIn(max = 420.dp)
                                .clip(RoundedCornerShape(12.dp)),
                            contentScale = ContentScale.Fit
                        )
                    }
                }
                Spacer(Modifier.height(4.dp))
                if (isUser) {
                    Text(msg.content, style = MaterialTheme.typography.bodyMedium)
                } else {
                    MarkdownText(msg.content)
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    if (onEdit != null) {
                        IconButton(onClick = onEdit, modifier = Modifier.size(36.dp)) {
                            Icon(Icons.Default.Edit, contentDescription = "এডিট করো",
                                modifier = Modifier.size(18.dp))
                        }
                    }
                    IconButton(
                        onClick = {
                            clipboard.setText(AnnotatedString(msg.content))
                            Toast.makeText(ctx, "কপি হয়েছে", Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier.size(36.dp)
                    ) {
                        Icon(Icons.Default.ContentCopy, contentDescription = "কপি করো",
                            modifier = Modifier.size(18.dp))
                    }
                }
            }
        }
    }
}

// ---- Chat persistence (survives app restarts) ----

private fun chatsDir(context: Context): File =
    File(context.filesDir, "agent_chats").apply { mkdirs() }

private fun chatFile(context: Context, id: String) =
    File(chatsDir(context), "chat_$id.json")

private fun listChats(context: Context): List<Pair<String, String>> {
    val files = chatsDir(context).listFiles { f -> f.name.startsWith("chat_") }
        ?.sortedByDescending { it.lastModified() } ?: return emptyList()
    return files.map { file ->
        val id = file.name.removePrefix("chat_").removeSuffix(".json")
        var title = "নতুন চ্যাট"
        try {
            val array = JSONArray(file.readText())
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                if (obj.optString("role") == "You") {
                    title = obj.optString("content").take(60)
                    break
                }
            }
        } catch (_: Exception) {
        }
        id to title
    }
}

private fun nowTime(): String =
    java.text.SimpleDateFormat("dd MMM, hh:mm a", java.util.Locale.ENGLISH)
        .format(java.util.Date())

private fun loadChat(context: Context, id: String): List<AgentMsg> {
    return try {
        val file = chatFile(context, id)
        if (!file.exists()) return listOf(AgentMsg("Agent", WELCOME))
        val array = JSONArray(file.readText())
        val list = mutableListOf<AgentMsg>()
        for (i in 0 until array.length()) {
            val obj = array.getJSONObject(i)
            list.add(
                AgentMsg(
                    obj.optString("role"), obj.optString("content"),
                    obj.optString("combo"), obj.optString("time"),
                    obj.optString("image")
                )
            )
        }
        if (list.isEmpty()) listOf(AgentMsg("Agent", WELCOME)) else list
    } catch (e: Exception) {
        listOf(AgentMsg("Agent", WELCOME))
    }
}

private fun saveChat(context: Context, id: String, messages: List<AgentMsg>) {
    try {
        val array = JSONArray()
        messages.takeLast(200).forEach { msg ->
            array.put(
                JSONObject().put("role", msg.role).put("content", msg.content)
                    .put("combo", msg.combo).put("time", msg.time)
                    .put("image", msg.image)
            )
        }
        chatFile(context, id).writeText(array.toString())
    } catch (_: Exception) {
    }
}
