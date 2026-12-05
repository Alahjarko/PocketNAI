package net.pocketnai.data.settings

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import net.pocketnai.domain.billing.SubscriptionOverride
import net.pocketnai.domain.model.ThemeAccent
import net.pocketnai.domain.model.ThemeMode

/**
 * 本地设置。
 *
 * 这里不保存任何敏感内容：Token 走 [net.pocketnai.data.security.CredentialStore]，
 * 历史与参数走 Room，本类只存行为开关。
 */
class SettingsStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    // Installed updates and restored preferences belong to returning users. Never put a
    // welcome screen in front of their saved work, even if no service is connected.
    init {
        if (!prefs.contains(KEY_WELCOME_COMPLETED)) {
            val returning = prefs.all.isNotEmpty() || runCatching {
                @Suppress("DEPRECATION")
                val info = context.packageManager.getPackageInfo(context.packageName, 0)
                info.firstInstallTime != info.lastUpdateTime
            }.getOrDefault(true)
            prefs.edit().putBoolean(KEY_WELCOME_COMPLETED, returning).apply()
        }
    }

    val welcomeRequired: Boolean get() = !prefs.getBoolean(KEY_WELCOME_COMPLETED, false)

    fun completeWelcome() { prefs.edit().putBoolean(KEY_WELCOME_COMPLETED, true).apply() }

    private val _opusV5PresetEnabled = MutableStateFlow(prefs.getBoolean("opus_v5_preset_enabled", false))
    val opusV5PresetEnabled: StateFlow<Boolean> = _opusV5PresetEnabled.asStateFlow()
    fun setOpusV5PresetEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("opus_v5_preset_enabled", enabled).apply()
        _opusV5PresetEnabled.value = enabled
    }

    private val _sfwMode = MutableStateFlow(prefs.getBoolean("sfw_mode", false))
    val sfwMode: StateFlow<Boolean> = _sfwMode.asStateFlow()
    fun setSfwMode(enabled: Boolean) {
        prefs.edit().putBoolean("sfw_mode", enabled).apply()
        _sfwMode.value = enabled
    }

    private val _stripExportMetadata = MutableStateFlow(prefs.getBoolean(KEY_STRIP_EXPORT_METADATA, false))
    val stripExportMetadata: StateFlow<Boolean> = _stripExportMetadata.asStateFlow()
    fun setStripExportMetadata(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_STRIP_EXPORT_METADATA, enabled).apply()
        _stripExportMetadata.value = enabled
    }

    private val _artistLabEnabled = MutableStateFlow(prefs.getBoolean("experimental_artist_lab_enabled", false))
    val artistLabEnabled: StateFlow<Boolean> = _artistLabEnabled.asStateFlow()
    fun setArtistLabEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("experimental_artist_lab_enabled", enabled).apply()
        _artistLabEnabled.value = enabled
    }

    private val _artistPromptSplitEnabled = MutableStateFlow(prefs.getBoolean("artist_prompt_split_enabled", false))
    val artistPromptSplitEnabled: StateFlow<Boolean> = _artistPromptSplitEnabled.asStateFlow()
    fun setArtistPromptSplitEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("artist_prompt_split_enabled", enabled).apply()
        _artistPromptSplitEnabled.value = enabled
    }

    private val _chatEnabled = MutableStateFlow(prefs.getBoolean("experimental_chat_enabled", false))
    val chatEnabled: StateFlow<Boolean> = _chatEnabled.asStateFlow()
    fun setChatEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("experimental_chat_enabled", enabled).apply()
        _chatEnabled.value = enabled
    }

    private val _chatEnterToSend = MutableStateFlow(prefs.getBoolean(KEY_CHAT_ENTER_TO_SEND, true))
    val chatEnterToSend: StateFlow<Boolean> = _chatEnterToSend.asStateFlow()
    fun setChatEnterToSend(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_CHAT_ENTER_TO_SEND, enabled).apply()
        _chatEnterToSend.value = enabled
    }

    private val _tabletHomeViewMode = MutableStateFlow(
        normalizeTabletHomeViewMode(prefs.getString(KEY_TABLET_HOME_VIEW_MODE, TABLET_HOME_VIEW_MODE_GALLERY)),
    )
    val tabletHomeViewMode: StateFlow<String> = _tabletHomeViewMode.asStateFlow()
    fun setTabletHomeViewMode(mode: String) {
        val normalized = normalizeTabletHomeViewMode(mode)
        prefs.edit().putString(KEY_TABLET_HOME_VIEW_MODE, normalized).apply()
        _tabletHomeViewMode.value = normalized
    }

    private val _tabletGeneratePaneWidthDp = MutableStateFlow(
        prefs.getInt(KEY_TABLET_GENERATE_PANE_WIDTH_DP, DEFAULT_TABLET_GENERATE_PANE_WIDTH_DP)
            .coerceIn(MIN_TABLET_GENERATE_PANE_WIDTH_DP, MAX_TABLET_GENERATE_PANE_WIDTH_DP),
    )
    val tabletGeneratePaneWidthDp: StateFlow<Int> = _tabletGeneratePaneWidthDp.asStateFlow()
    fun setTabletGeneratePaneWidthDp(widthDp: Int) {
        val coerced = widthDp.coerceIn(MIN_TABLET_GENERATE_PANE_WIDTH_DP, MAX_TABLET_GENERATE_PANE_WIDTH_DP)
        prefs.edit().putInt(KEY_TABLET_GENERATE_PANE_WIDTH_DP, coerced).apply()
        _tabletGeneratePaneWidthDp.value = coerced
    }

    private val _tabletWorkbenchSyncFilter = MutableStateFlow(
        prefs.getBoolean(KEY_TABLET_WORKBENCH_SYNC_FILTER, true),
    )
    val tabletWorkbenchSyncFilter: StateFlow<Boolean> = _tabletWorkbenchSyncFilter.asStateFlow()
    fun setTabletWorkbenchSyncFilter(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_TABLET_WORKBENCH_SYNC_FILTER, enabled).apply()
        _tabletWorkbenchSyncFilter.value = enabled
    }

    private val _streamingPreviewEnabled = MutableStateFlow(
        // 默认关闭（2026-09-16）：功能本身已验证可用，但真机观感与官方网页版有明显差距
        // （网页版对中间图做过平滑处理，我们拿到的是原始采样帧，且生成只要几秒时一闪而过），
        // 用户决定默认不启用。想试的人可以在设置页手动打开。
        prefs.getBoolean(KEY_STREAMING_ENABLED, false),
    )

    /** 流式中间预览开关，设置页可直接观察。 */
    val streamingPreviewEnabled: StateFlow<Boolean> = _streamingPreviewEnabled.asStateFlow()

    private val _themeMode = MutableStateFlow(
        ThemeMode.fromNameOrDefault(prefs.getString(KEY_THEME_MODE, null)),
    )

    /** 主题模式，默认跟随系统。 */
    val themeMode: StateFlow<ThemeMode> = _themeMode.asStateFlow()

    fun setThemeMode(mode: ThemeMode) {
        prefs.edit().putString(KEY_THEME_MODE, mode.name).apply()
        _themeMode.value = mode
    }

    private val _themeAccent = MutableStateFlow(
        ThemeAccent.fromNameOrDefault(prefs.getString(KEY_THEME_ACCENT, null)),
    )

    /** 主题配色，默认跟随系统壁纸动态取色（Android 12+）。 */
    val themeAccent: StateFlow<ThemeAccent> = _themeAccent.asStateFlow()

    fun setThemeAccent(accent: ThemeAccent) {
        prefs.edit().putString(KEY_THEME_ACCENT, accent.name).apply()
        _themeAccent.value = accent
    }

    // 2026-11-02：会员等级统一读取服务器，旧的手动等级不能继续影响报价。
    init { prefs.edit().remove(KEY_SUBSCRIPTION_OVERRIDE).apply() }
    private val _subscriptionOverride = MutableStateFlow(SubscriptionOverride.AUTO)
    val subscriptionOverride: StateFlow<SubscriptionOverride> = _subscriptionOverride.asStateFlow()

    /** 只供隔离的历史计费回归夹具注入，不读取或保存手动等级，也没有产品入口。 */
    @androidx.annotation.VisibleForTesting(otherwise = androidx.annotation.VisibleForTesting.NONE)
    internal fun setSubscriptionOverride(override: SubscriptionOverride) {
        _subscriptionOverride.value = override
    }

    fun setStreamingPreviewEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_STREAMING_ENABLED, enabled).apply()
        _streamingPreviewEnabled.value = enabled
        if (enabled) resetStreamingFailures()
    }

    /**
     * 被"稍后"处理过的更新版本（构建号）。
     *
     * 持久化是刻意的：用户在对话框上点了"稍后"，下次启动**不该**为同一个构建
     * 再弹一次；只有出现更新的构建（构建号更大）才会重新提示。
     */
    fun updateDismissedVersionCode(): Int = prefs.getInt(KEY_UPDATE_DISMISSED, 0)

    fun setUpdateDismissedVersionCode(versionCode: Int) {
        prefs.edit().putInt(KEY_UPDATE_DISMISSED, versionCode).apply()
    }

    /**
     * 记录一次流式协议失败。
     *
     * 规划书 6.3：连续失败达到阈值后，只关闭**未来任务**的流式预览，
     * 不重试刚刚失败的付费任务。返回 true 表示本次调用触发了自动关闭。
     */
    fun recordStreamingFailure(): Boolean {
        val failures = prefs.getInt(KEY_STREAMING_FAILURES, 0) + 1
        prefs.edit().putInt(KEY_STREAMING_FAILURES, failures).apply()
        if (failures >= STREAMING_FAILURE_THRESHOLD && _streamingPreviewEnabled.value) {
            setStreamingPreviewEnabled(false)
            return true
        }
        return false
    }

    fun resetStreamingFailures() {
        prefs.edit().putInt(KEY_STREAMING_FAILURES, 0).apply()
    }

    fun streamingFailures(): Int = prefs.getInt(KEY_STREAMING_FAILURES, 0)

    private companion object {
        const val PREFS_NAME = "pocketnai_settings"
        const val KEY_WELCOME_COMPLETED = "welcome_completed"
        const val KEY_STREAMING_ENABLED = "streaming_preview_enabled"
        const val KEY_STREAMING_FAILURES = "streaming_consecutive_failures"
        const val KEY_THEME_MODE = "theme_mode"
        const val KEY_THEME_ACCENT = "theme_accent"
        const val KEY_SUBSCRIPTION_OVERRIDE = "subscription_override"
        const val KEY_UPDATE_DISMISSED = "update_dismissed_version_code"
        const val KEY_CHAT_ENTER_TO_SEND = "chat_enter_to_send"
        const val KEY_STRIP_EXPORT_METADATA = "strip_export_metadata"
        const val KEY_TABLET_HOME_VIEW_MODE = "tablet_home_view_mode"
        const val KEY_TABLET_GENERATE_PANE_WIDTH_DP = "tablet_generate_pane_width_dp"
        const val KEY_TABLET_WORKBENCH_SYNC_FILTER = "tablet_workbench_sync_filter"

        const val TABLET_HOME_VIEW_MODE_GALLERY = "gallery"
        const val TABLET_HOME_VIEW_MODE_STAGE = "stage"
        const val DEFAULT_TABLET_GENERATE_PANE_WIDTH_DP = 400
        const val MIN_TABLET_GENERATE_PANE_WIDTH_DP = 320
        const val MAX_TABLET_GENERATE_PANE_WIDTH_DP = 560

        /** 连续失败阈值，需在协议探针阶段用真实数据确认（规划书 6.3）。 */
        const val STREAMING_FAILURE_THRESHOLD = 3

        fun normalizeTabletHomeViewMode(mode: String?): String = when (mode) {
            TABLET_HOME_VIEW_MODE_STAGE -> TABLET_HOME_VIEW_MODE_STAGE
            else -> TABLET_HOME_VIEW_MODE_GALLERY
        }
    }
}
