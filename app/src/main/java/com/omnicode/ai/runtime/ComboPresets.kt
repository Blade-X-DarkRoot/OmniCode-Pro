package com.omnicode.ai.runtime

/**
 * Ready-made model/combo choices shown in the Agent and OmniRoute screens.
 *
 * The `auto/...` entries are OmniRoute built-in combos. The direct model ids
 * match the providers the user connected in OmniRoute (Gemini, NVIDIA,
 * OpenRouter, Groq); if a provider is not connected, OmniRoute simply falls
 * through to the next model in the combo. Users can always type any other
 * combo or model id by hand in the OmniRoute screen.
 */
object ComboPresets {

    data class Preset(val label: String, val modelId: String, val hint: String)

    val presets: List<Preset> = listOf(
        Preset("Best Coding", "auto/best-coding", "OmniRoute combo: strongest coding models first"),
        Preset("Best Free", "auto/best-free", "OmniRoute combo: free models only"),
        Preset("Gemini Pro Tools", "gemini/gemini-3.1-pro-preview-customtools", "Tool-use tuned, great for agents"),
        Preset("Kimi K3.1 Pro", "nvidia/moonshotai/kimi-k3.1-pro", "Strong coding + agentic work"),
        Preset("Gemini 3.1 Pro", "gemini/gemini-3.1-pro-preview", "Hard refactors and architecture"),
        Preset("Nemotron Ultra", "nvidia/nvidia/nemotron-3-ultra-550b-a55b", "Big reasoning model for tough bugs"),
        Preset("GPT-OSS 120B", "groq/openai/gpt-oss-120b", "Very fast answers via Groq"),
        Preset("OpenRouter Free", "openrouter/openrouter/free", "Free fallback router")
    )

    /** Every model id that must exist in the generated OpenCode config. */
    fun allModelIds(current: String): List<String> =
        (presets.map { it.modelId } + current).distinct().filter { it.isNotBlank() }
}
