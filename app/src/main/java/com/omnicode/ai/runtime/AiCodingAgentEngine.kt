package com.omnicode.ai.runtime

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/** Live events emitted while the agent works, so the UI can stream progress. */
sealed interface AgentEvent {
    data class Status(val text: String) : AgentEvent
    data class Tool(val name: String, val detail: String, val finished: Boolean) : AgentEvent
    data class AssistantText(val text: String) : AgentEvent
    data class Finished(
        val success: Boolean,
        val summary: String,
        val changedFiles: List<String>,
        val canRevert: Boolean
    ) : AgentEvent
}

enum class AgentMode { BUILD, PLAN }

/**
 * Runs the Claude Code CLI inside the Ubuntu runtime, pointed at the
 * local OmniRoute gateway (ANTHROPIC_BASE_URL) so the user's own free
 * combos answer — no Claude API is used. Streams stream-json events
 * (`claude -p --output-format stream-json --verbose`) to the UI: live
 * tool calls, assistant text, session continuity via --resume,
 * Plan/Build permission modes, per-run combo selection, a git
 * checkpoint before each run, and a changed-files list with revert.
 */
class AiCodingAgentEngine(
    private val context: Context,
    private val runtime: LinuxRuntimeManager
) {
    private val prefs = context.getSharedPreferences("omnicode_keys", Context.MODE_PRIVATE)

    @Volatile
    private var stoppedByUser = false

    @Volatile
    private var lastRunCanRevert = false

    /**
     * Sandboxed File Helper: কেবল /workspace এর ভেতরের ফাইলেই অ্যাক্সেস অনুমোদিত
     */
    fun resolveSafeWorkspaceFile(relativePath: String): File {
        val workspaceRoot = runtime.workspaceDir.canonicalFile
        val targetFile = File(workspaceRoot, relativePath.removePrefix("/")).canonicalFile
        if (!targetFile.path.startsWith(workspaceRoot.path + File.separator) && targetFile != workspaceRoot) {
            throw SecurityException("Access Denied: Path traversal outside /workspace is blocked ($relativePath)")
        }
        return targetFile
    }

    /** Real phone folder the agent works in (mounted as /workspace in Ubuntu). */
    fun workspaceDisplayPath(): String = runtime.workspaceDir.absolutePath

    /** True when a previous Claude Code session exists to continue. */
    fun hasSession(): Boolean = !prefs.getString(SESSION_KEY, null).isNullOrBlank()

    /** Starts a fresh conversation; the next run will not reuse the old session. */
    fun newSession() {
        prefs.edit().remove(SESSION_KEY).apply()
    }

    /** Stops the agent run that is currently executing. */
    fun stopCurrentTask() {
        stoppedByUser = true
        runtime.stopCurrentCommand()
    }

    suspend fun runAgentTask(
        userPrompt: String,
        mode: AgentMode = AgentMode.BUILD,
        modelOverride: String? = null,
        availableCombos: List<String> = emptyList(),
        checkpoint: Boolean = true,
        onEvent: (AgentEvent) -> Unit
    ) {
        stoppedByUser = false
        lastRunCanRevert = false

        suspend fun emit(event: AgentEvent) = withContext(Dispatchers.Main) { onEvent(event) }

        if (!runtime.isUbuntuReady.value) {
            emit(
                AgentEvent.Finished(
                    false,
                    "Runtime Error: অনুগ্রহ করে প্রথমে Home বা Runtime স্ক্রিন থেকে Ubuntu + OmniRoute + Claude Code ইনস্টল করুন।",
                    emptyList(), false
                )
            )
            return
        }

        // ১. OmniRoute সার্ভার চালু না থাকলে অটো-স্টার্ট করা
        if (prefs.getBoolean("use_omniroute", true) && !runtime.isOmniRouteRunning.value) {
            emit(AgentEvent.Status("Starting local OmniRoute Gateway (:20128)..."))
            runtime.startOmniRoute()
        }


        // ২. Checkpoint: git repo হলে রানের আগের অবস্থা commit করে রাখা,
        //    যাতে পরে এক ট্যাপে সব বদল ফিরিয়ে নেওয়া যায়।
        var isGitRepo = false
        if (checkpoint && mode == AgentMode.BUILD) {
            val probe = runtime.executeInUbuntu("$GIT rev-parse --is-inside-work-tree 2>/dev/null")
            isGitRepo = probe.isSuccess && probe.output.contains("true")
            if (isGitRepo) {
                emit(AgentEvent.Status("Checkpoint তৈরি হচ্ছে..."))
                runtime.executeInUbuntu(
                    "$GIT add -A >/dev/null 2>&1; " +
                        "$GIT -c user.email=omnicode@local -c user.name=OmniCode " +
                        "commit -q -m 'OmniCode checkpoint' >/dev/null 2>&1; echo checkpoint-done"
                )
                lastRunCanRevert = true
            } else {
                emit(AgentEvent.Status("Checkpoint বাদ দেওয়া হলো (এটি git repo নয়)"))
            }
        }

        // ৩. প্রম্পট ফাইল দিয়ে পাঠানো — শেল কোটিংয়ের ঝামেলা নেই,
        //    বড় প্রম্পট, বাংলা, কোড, কোটেশন সব নিরাপদ।
        val promptPath = runtime.writeGuestTmpFile("omnicode_prompt.txt", userPrompt)

        val sessionId = prefs.getString(SESSION_KEY, null)?.takeIf { it.isNotBlank() }
        // Auto task routing: pick the user's plan/code/fast/vision combo
        // by mode and prompt, instead of one model doing everything.
        val routedModel = if (modelOverride == ComboPresets.AUTO_TASK) {
            routeTaskCombo(userPrompt, mode, availableCombos)
        } else modelOverride
        val safeModel = routedModel?.filter { it.isLetterOrDigit() || it in "/._-:" }
            ?.takeIf { it.isNotBlank() }
        val safeSession = sessionId?.filter { it.isLetterOrDigit() || it in "-_" }
            ?.takeIf { it.isNotBlank() }
        // Claude Code talks to OmniRoute as if it were the Anthropic API:
        // base URL without /v1 (Claude appends /v1/messages), the saved
        // OmniRoute key as auth token, and the routed combo as the model.
        val baseUrl = if (prefs.getBoolean("use_omniroute", true)) {
            "http://127.0.0.1:20128"
        } else {
            prefs.getString("custom_endpoint", "http://127.0.0.1:20128").orEmpty()
                .removeSuffix("/v1").removeSuffix("/")
        }
        val authToken = SecureStore.getApiKey(context).ifBlank { "sk_omniroute" }
            .replace("'", "")
        val env = StringBuilder()
        env.append("ANTHROPIC_BASE_URL='$baseUrl' ")
        env.append("ANTHROPIC_AUTH_TOKEN='$authToken' ")
        if (safeModel != null) {
            env.append("ANTHROPIC_MODEL='$safeModel' ")
            env.append("ANTHROPIC_SMALL_FAST_MODEL='$safeModel' ")
        }
        // Guest runs as root: bypassPermissions needs IS_SANDBOX=1.
        // No telemetry/update phone-home from inside the bundle.
        env.append("IS_SANDBOX=1 CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC=1 DISABLE_AUTOUPDATER=1 ")
        val args = StringBuilder(env.toString())
        args.append("claude -p --output-format stream-json --verbose")
        args.append(
            if (mode == AgentMode.PLAN) " --permission-mode plan"
            else " --permission-mode bypassPermissions"
        )
        if (safeModel != null) args.append(" --model '$safeModel'")
        if (safeSession != null) args.append(" --resume '$safeSession'")
        args.append(" < $promptPath")

        emit(
            AgentEvent.Status(
                (if (mode == AgentMode.PLAN) "Plan মোডে ভাবছে..." else "Claude Code এজেন্ট কাজ করছে...") +
                    (safeModel?.let { " (কম্বো: $it)" } ?: "")
            )
        )

        val textBlocks = mutableListOf<String>()
        var resultText = ""
        var sawJson = false
        var errorText: String? = null
        var lastToolName = ""
        var lastToolDetail = ""
        val rawTail = StringBuilder()

        val result = runtime.executeInUbuntu(
            args.toString(),
            cancellable = true,
            onLine = { line ->
                rawTail.append(line).append('\n')
                if (rawTail.length > 6000) rawTail.delete(0, rawTail.length - 6000)
                val trimmed = line.trim()
                if (trimmed.startsWith("{")) {
                    val json = try {
                        JSONObject(trimmed)
                    } catch (e: Exception) {
                        null
                    }
                    if (json != null) {
                        sawJson = true

                        // Session id মনে রাখা, যাতে পরের মেসেজে --resume দিয়ে
                        // একই কথোপকথন চলতে থাকে
                        json.optString("session_id").takeIf { it.isNotBlank() }?.let { id ->
                            if (id != prefs.getString(SESSION_KEY, null)) {
                                prefs.edit().putString(SESSION_KEY, id).apply()
                            }
                        }

                        when (json.optString("type")) {
                            "assistant" -> {
                                val content = json.optJSONObject("message")
                                    ?.optJSONArray("content")
                                if (content != null) {
                                    for (i in 0 until content.length()) {
                                        val block = content.optJSONObject(i) ?: continue
                                        when (block.optString("type")) {
                                            "text" -> {
                                                val text = block.optString("text")
                                                if (text.isNotBlank()) {
                                                    textBlocks.add(text)
                                                    val joined = textBlocks.joinToString("\n\n")
                                                    runBlocking(Dispatchers.Main) {
                                                        onEvent(AgentEvent.AssistantText(joined))
                                                    }
                                                }
                                            }
                                            "tool_use" -> {
                                                lastToolName = block.optString("name")
                                                    .ifBlank { "tool" }
                                                lastToolDetail = toolDetail(
                                                    block.optJSONObject("input")
                                                )
                                                val name = lastToolName
                                                val detail = lastToolDetail
                                                runBlocking(Dispatchers.Main) {
                                                    onEvent(AgentEvent.Tool(name, detail, false))
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            "user" -> {
                                // tool_result: the last tool call finished.
                                val content = json.optJSONObject("message")
                                    ?.optJSONArray("content")
                                var hasToolResult = false
                                if (content != null) {
                                    for (i in 0 until content.length()) {
                                        if (content.optJSONObject(i)
                                                ?.optString("type") == "tool_result"
                                        ) hasToolResult = true
                                    }
                                }
                                if (hasToolResult && lastToolName.isNotBlank()) {
                                    val name = lastToolName
                                    val detail = lastToolDetail
                                    runBlocking(Dispatchers.Main) {
                                        onEvent(AgentEvent.Tool(name, detail, true))
                                    }
                                }
                            }
                            "result" -> {
                                resultText = json.optString("result")
                                val subtype = json.optString("subtype")
                                if (json.optBoolean("is_error") ||
                                    subtype.startsWith("error")
                                ) {
                                    errorText = resultText.ifBlank { subtype }
                                }
                            }
                        }
                    }
                }
            }
        )

        // ৪. কোন ফাইল বদলালো তা বের করা
        var changedFiles: List<String> = emptyList()
        if (isGitRepo) {
            val status = runtime.executeInUbuntu("$GIT status --porcelain 2>/dev/null")
            if (status.isSuccess) {
                changedFiles = status.output.lines()
                    .map { it.trim() }
                    .filter { it.length > 3 }
                    .map { it.substring(3).trim().trim('"') }
                    .distinct()
            }
        }

        val finalText = resultText.ifBlank { textBlocks.joinToString("\n\n") }.trim()
        val summary = when {
            stoppedByUser -> "⏹️ কাজটি থামানো হয়েছে।"
            errorText != null -> "⚠️ $errorText"
            finalText.isNotBlank() -> finalText
            !sawJson && result.output.isNotBlank() ->
                // No JSON events (CLI failed before streaming): raw output.
                result.output.trim().takeLast(4000)
            result.isSuccess -> "✅ কাজ সম্পন্ন হয়েছে।"
            else -> "⚠️ Claude Code Exit Code (${result.exitCode}):\n" +
                rawTail.toString().trim().takeLast(2000)
        }

        emit(
            AgentEvent.Finished(
                success = result.isSuccess && !stoppedByUser && errorText == null,
                summary = summary,
                changedFiles = changedFiles,
                canRevert = lastRunCanRevert && changedFiles.isNotEmpty()
            )
        )
    }

    /**
     * Undoes everything the last agent run changed, back to the checkpoint.
     * Only works when the workspace is a git repo and a checkpoint was made.
     */
    suspend fun revertLastRun(): String {
        if (!lastRunCanRevert) return "Revert করার মতো checkpoint নেই।"
        val result = runtime.executeInUbuntu(
            "$GIT checkout -- . >/dev/null 2>&1; $GIT clean -fd >/dev/null 2>&1; echo reverted"
        )
        lastRunCanRevert = false
        return if (result.isSuccess) "↩️ Checkpoint-এ ফিরিয়ে নেওয়া হয়েছে। সব বদল মুছে গেছে।"
        else "⚠️ Revert করা যায়নি (Exit ${result.exitCode})"
    }

    /**
     * Chooses one of the user's task combos:
     * Plan mode -> plan, image/screenshot prompts -> vision,
     * short naming/summary/translate prompts -> fast, everything else -> code.
     */
    /**
     * Picks a routing role (plan/code/fast/vision) and resolves it against
     * the user's own combos (case-insensitive). If the user has no combo
     * with that role name, their first combo is used. Nothing about a
     * specific user's combos is hardcoded.
     */
    private fun routeTaskCombo(
        prompt: String,
        mode: AgentMode,
        availableCombos: List<String>
    ): String {
        fun resolve(role: String): String =
            availableCombos.firstOrNull { it.equals(role, ignoreCase = true) }
                ?: availableCombos.firstOrNull()
                ?: role
        val p = prompt.lowercase()
        val visionWords = listOf("screenshot", "স্ক্রিনশট", "ছবি", "image", "photo", "ফটো", "ui দেখে")
        if (visionWords.any { p.contains(it) }) return resolve("vision")
        if (mode == AgentMode.PLAN) return resolve("plan")
        val fastWords = listOf(
            "নাম দাও", "rename", "সারাংশ", "summary", "summarize",
            "ছোট করে", "translate", "অনুবাদ", "টাইটেল", "title"
        )
        if (prompt.length <= 80 && fastWords.any { p.contains(it) }) return resolve("fast")
        return resolve("code")
    }

    private fun toolDetail(input: JSONObject?): String {
        if (input == null) return ""
        for (key in listOf(
            "command", "file_path", "path", "pattern", "description",
            "query", "url", "prompt"
        )) {
            input.optString(key).takeIf { it.isNotBlank() }?.let { return it.take(90) }
        }
        return ""
    }

    companion object {
        private const val SESSION_KEY = "claude_session_id"
        private const val GIT = "git -c safe.directory=/workspace"
    }
}
