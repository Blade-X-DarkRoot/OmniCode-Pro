package com.omnicode.ai.runtime

/**
 * Ready-made model/combo choices shown in the Agent and OmniRoute screens.
 *
 * Only the user's own task combos are listed here. Any other combo name
 * (for example "My-Agent-copy") can be typed by hand in the OmniRoute
 * screen's Model ID field; it is then registered in the OpenCode config
 * exactly like the Termux opencode.json setup.
 */
object ComboPresets {

    data class Preset(val label: String, val modelId: String, val hint: String)

    /** Task combos the user created in the OmniRoute dashboard. */
    val taskCombos: List<String> = listOf("plan", "code", "fast", "vision")

    /** Special model id: the engine picks a task combo per prompt. */
    const val AUTO_TASK = "auto-task"

    val presets: List<Preset> = listOf(
        Preset("Auto Task Routing", AUTO_TASK, "plan/code/fast/vision কম্বো কাজ বুঝে অটো বেছে নেয়"),
        Preset("Plan কম্বো", "plan", "পরিকল্পনা ও কঠিন চিন্তা"),
        Preset("Code কম্বো", "code", "মূল কোড লেখা"),
        Preset("Fast কম্বো", "fast", "ছোট কাজ: ছোট এডিট, নাম, সারাংশ"),
        Preset("Vision কম্বো", "vision", "স্ক্রিনশট/ছবি দেখে UI কাজ")
    )

    /** Every model id that must exist in the generated OpenCode config. */
    fun allModelIds(current: String): List<String> =
        (presets.map { it.modelId } + taskCombos + current).distinct()
            .filter { it.isNotBlank() && it != AUTO_TASK }
}
