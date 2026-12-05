package net.pocketnai.domain.chat

import kotlinx.serialization.Serializable

/** Provider/model configuration never contains authentication material. */
@Serializable
data class LlmModel(
    val id: String,
    val dialect: LlmDialect = LlmDialect.AUTO,
    val thinking: Boolean = true,
    val maxTokens: Int = LlmConfig.AUTO_MAX_TOKENS,
    val thinkingEffort: ThinkingEffort? = null,
    val contextTokens: Int = 0,
) {
    val effectiveThinkingEffort: ThinkingEffort
        get() = thinkingEffort ?: if (thinking) ThinkingEffort.HIGH else ThinkingEffort.OFF

    val effectiveContextTokens: Int
        get() = if (contextTokens > 0) contextTokens else KnownModelCatalog.inferContextTokens(id)
}

@Serializable
data class LlmProvider(
    val id: String,
    val name: String,
    val baseUrl: String = "https://api.openai.com/v1",
    val models: List<LlmModel> = emptyList(),
)

@Serializable
data class LlmProviderCatalog(
    val providers: List<LlmProvider> = emptyList(),
    val activeProviderId: String? = null,
    val activeModelId: String? = null,
    val schemaVersion: Int = 1,
) {
    companion object {
        const val CURRENT_SCHEMA_VERSION = 2
    }
}
