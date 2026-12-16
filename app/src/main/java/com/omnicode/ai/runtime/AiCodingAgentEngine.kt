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
 * Runs the real OpenCode CLI inside the Ubuntu runtime and streams its
 * structured JSON events (`opencode run --format json`) to the UI:
 * live tool calls, assistant text as it arrives, session continuity across
 * messages, Plan/Build modes, per-run model (combo) selection, a git
 * checkpoint before each run, and a changed-files list with one-tap revert.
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

    /** True when a previous OpenCode session exists to continue. */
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
                    "Runtime Error: অনুগ্রহ করে প্রথমে Home বা Runtime স্ক্রিন থেকে Ubuntu + OmniRoute + OpenCode ইনস্টল করুন।",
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

        // ২. OpenCode কনফিগারেশন সর্বশেষ মডেল ও API Key অনুযায়ী সিঙ্ক করা
        runtime.syncOpenCodeConfig()

        // ৩. Checkpoint: git repo হলে রানের আগের অবস্থা commit করে রাখা,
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

        // ৪. প্রম্পট ফাইল দিয়ে পাঠানো — শেল কোটিংয়ের ঝামেলা নেই,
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
        val args = StringBuilder("opencode run --format json")
        if (mode == AgentMode.PLAN) args.append(" --agent plan")
        if (safeModel != null) args.append(" -m 'omniroute/$safeModel'")
        if (sessionId != null) args.append(" --session '$sessionId'")
        args.append(" \"\$(cat $promptPath)\"")

        emit(
            AgentEvent.Status(
                (if (mode == AgentMode.PLAN) "Plan মোডে ভাবছে..." else "OpenCode এজেন্ট কাজ করছে...") +
                    (safeModel?.let { " (কম্বো: $it)" } ?: "")
            )
        )

        val textParts = linkedMapOf<String, String>()
        var sawJson = false
        var errorText: String? = null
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

                        // Session id মনে রাখা, যাতে পরের মেসেজে একই কথোপকথন চলতে থাকে
                        json.optString("sessionID").takeIf { it.isNotBlank() }?.let { id ->
                            if (id != prefs.getString(SESSION_KEY, null)) {
                                prefs.edit().putString(SESSION_KEY, id).apply()
                            }
                        }

                        val part = json.optJSONObject("part")
                        when (json.optString("type")) {
                            "text" -> {
                                val text = part?.optString("text").orEmpty()
                                if (text.isNotBlank()) {
                                    val partId = part?.optString("id")?.takeIf { it.isNotBlank() }
                                        ?: "part-${textParts.size}"
                                    textParts[partId] = text
                                    val joined = textParts.values.joinToString("\n\n")
                                    runBlocking(Dispatchers.Main) {
                                        onEvent(AgentEvent.AssistantText(joined))
                                    }
                                }
                            }
                            "tool_use" -> {
                                val tool = part?.optString("tool")?.takeIf { it.isNotBlank() } ?: "tool"
                                val state = part?.optJSONObject("state")
                                val status = state?.optString("status").orEmpty()
                                runBlocking(Dispatchers.Main) {
                                    onEvent(
                                        AgentEvent.Tool(
                                            name = tool,
                                            detail = toolDetail(state),
                                            finished = status == "completed" || status == "error"
                                        )
                                    )
                                }
                            }
                            "error" -> {
                                errorText = json.optJSONObject("error")?.optString("message")
                                    ?.takeIf { it.isNotBlank() }
                                    ?: json.optString("error").takeIf { it.isNotBlank() }
                            }
                        }
                    }
                }
            }
        )

        // ৫. কোন ফাইল বদলালো তা বের করা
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

        val finalText = textParts.values.joinToString("\n\n").trim()
        val summary = when {
            stoppedByUser -> "⏹️ কাজটি থামানো হয়েছে।"
            errorText != null -> "⚠️ $errorText"
            finalText.isNotBlank() -> finalText
            !sawJson && result.output.isNotBlank() ->
                // Older OpenCode without JSON events: show raw output.
                result.output.trim().takeLast(4000)
            result.isSuccess -> "✅ কাজ সম্পন্ন হয়েছে।"
            else -> "⚠️ OpenCode Exit Code (${result.exitCode}):\n" +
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

    private fun toolDetail(state: JSONObject?): String {
        if (state == null) return ""
        state.optString("title").takeIf { it.isNotBlank() }?.let { return it.take(90) }
        val input = state.optJSONObject("input") ?: return ""
        for (key in listOf("command", "filePath", "path", "pattern", "description", "query", "url")) {
            input.optString(key).takeIf { it.isNotBlank() }?.let { return it.take(90) }
        }
        return ""
    }

    companion object {
        private const val SESSION_KEY = "opencode_session_id"
        private const val GIT = "git -c safe.directory=/workspace"
    }
}
