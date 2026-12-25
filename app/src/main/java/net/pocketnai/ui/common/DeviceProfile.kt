package net.pocketnai.ui.common

import android.content.Context
import android.content.res.Configuration
import android.hardware.input.InputManager
import android.os.Build
import android.view.InputDevice
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp

/**
 * 统一的设备形态分级：同时结合窗口宽度与高度，防止全面屏手机横屏（如 900×390dp）被误判为平板。
 */
enum class WindowFormFactor {
    /** 手机竖屏或横屏（宽 < 600dp，或高 < 480dp）。 */
    PHONE,
    /** 大折叠屏展开 / 小平板竖屏（600..839dp 且高 >= 480dp）。 */
    MEDIUM,
    /** 平板横屏 / 桌面宽屏（>= 840dp 且高 >= 480dp）。 */
    EXPANDED,
}

/**
 * 全应用共用的设备形态与外设能力快照。
 *
 * - 屏幕布局分流统一使用 [useNavigationRail] / [useSplitWorkspace] / [useWideChatSidebar]；
 * - 外接键鼠 UI 显隐统一使用 [showDesktopInputSettings] / [showChatEnterToSend]，
 *   确保纯触屏手机不暴露外接键盘选项，接入蓝牙/磁吸键鼠或切换平板形态时自动浮现。
 */
@Immutable
data class DeviceProfile(
    val widthDp: Int,
    val heightDp: Int,
    val formFactor: WindowFormFactor,
    val hasExternalKeyboard: Boolean,
    val hasExternalPointer: Boolean,
) {
    /** 平板或大折叠屏展开形态（排除横屏手机）。 */
    val isTabletLike: Boolean get() = formFactor != WindowFormFactor.PHONE

    /** 导航栏形态：平板/展开折叠屏使用左侧 NavigationRail，手机（含横屏）使用底栏。 */
    val useNavigationRail: Boolean get() = formFactor != WindowFormFactor.PHONE

    /** 双栏工作台（首页分栏、详情双栏、设置双栏、抽卡实验室双栏）：宽 >= 720dp 且高度足以容纳双栏。 */
    val useSplitWorkspace: Boolean get() = widthDp >= 720 && heightDp >= 480

    /** 对话页左侧常驻历史会话栏：宽 >= 840dp 且非手机横屏。 */
    val useWideChatSidebar: Boolean get() = formFactor == WindowFormFactor.EXPANDED

    /** 是否展示「外接键盘与鼠标」设置区及桌面键鼠速查入口。 */
    val showDesktopInputSettings: Boolean get() = isTabletLike || hasExternalKeyboard || hasExternalPointer

    /** 是否展示「外接键盘 Enter 直接发送」开关：需满足键鼠入口可见且已开启实验性对话。 */
    fun showChatEnterToSend(chatEnabled: Boolean): Boolean = showDesktopInputSettings && chatEnabled

    companion object {
        val PhoneDefault = computeDeviceProfile(
            widthDp = 412,
            heightDp = 915,
            hasExternalKeyboard = false,
            hasExternalPointer = false,
        )
    }
}

/** 纯函数形态计算，便于单元测试与按局部容器尺寸派生。 */
fun computeDeviceProfile(
    widthDp: Int,
    heightDp: Int,
    hasExternalKeyboard: Boolean,
    hasExternalPointer: Boolean,
): DeviceProfile {
    val formFactor = when {
        widthDp < 600 || heightDp < 480 -> WindowFormFactor.PHONE
        widthDp < 840 -> WindowFormFactor.MEDIUM
        else -> WindowFormFactor.EXPANDED
    }
    return DeviceProfile(
        widthDp = widthDp,
        heightDp = heightDp,
        formFactor = formFactor,
        hasExternalKeyboard = hasExternalKeyboard,
        hasExternalPointer = hasExternalPointer,
    )
}

internal data class ExternalPeripherals(
    val hasKeyboard: Boolean,
    val hasPointer: Boolean,
)

/**
 * 实时扫描当前系统接入的外接键鼠，排除系统虚拟键盘与音量/电源键（非字母键盘）。
 */
internal fun detectExternalPeripherals(context: Context, configuration: Configuration): ExternalPeripherals {
    var hasKeyboard = false
    var hasPointer = false
    val inputManager = context.getSystemService(Context.INPUT_SERVICE) as? InputManager
    val deviceIds = runCatching { inputManager?.inputDeviceIds }.getOrNull() ?: IntArray(0)
    val configHardKeyboardActive =
        configuration.keyboard == Configuration.KEYBOARD_QWERTY &&
            configuration.hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_NO

    for (id in deviceIds) {
        val device = runCatching { inputManager?.getInputDevice(id) }.getOrNull() ?: continue
        if (device.isVirtual) continue
        val sources = device.sources
        val external = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) device.isExternal else true

        val isAlphabeticKeyboard =
            (sources and InputDevice.SOURCE_KEYBOARD) == InputDevice.SOURCE_KEYBOARD &&
                device.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC
        if (isAlphabeticKeyboard && (external || configHardKeyboardActive)) {
            hasKeyboard = true
        }

        val isMouseOrTouchpad =
            (sources and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE ||
                (sources and InputDevice.SOURCE_TOUCHPAD) == InputDevice.SOURCE_TOUCHPAD
        if (external && isMouseOrTouchpad) {
            hasPointer = true
        }
    }

    if (!hasKeyboard && configHardKeyboardActive && deviceIds.isEmpty()) {
        hasKeyboard = true
    }

    return ExternalPeripherals(hasKeyboard = hasKeyboard, hasPointer = hasPointer)
}

val LocalDeviceProfile = compositionLocalOf { DeviceProfile.PhoneDefault }

/**
 * 在应用根节点提供实时响应窗口尺寸变化与外设热插拔的 [LocalDeviceProfile]。
 */
@Composable
fun ProvideDeviceProfile(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    var peripheralRevision by remember { mutableIntStateOf(0) }

    DisposableEffect(context) {
        val inputManager = context.getSystemService(Context.INPUT_SERVICE) as? InputManager
        if (inputManager == null) {
            onDispose {}
        } else {
            val listener = object : InputManager.InputDeviceListener {
                override fun onInputDeviceAdded(deviceId: Int) { peripheralRevision++ }
                override fun onInputDeviceRemoved(deviceId: Int) { peripheralRevision++ }
                override fun onInputDeviceChanged(deviceId: Int) { peripheralRevision++ }
            }
            inputManager.registerInputDeviceListener(listener, null)
            onDispose { inputManager.unregisterInputDeviceListener(listener) }
        }
    }

    val peripherals = remember(context, configuration.keyboard, configuration.hardKeyboardHidden, peripheralRevision) {
        detectExternalPeripherals(context, configuration)
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val profile = remember(maxWidth, maxHeight, peripherals) {
            computeDeviceProfile(
                widthDp = maxWidth.value.toInt(),
                heightDp = maxHeight.value.toInt(),
                hasExternalKeyboard = peripherals.hasKeyboard,
                hasExternalPointer = peripherals.hasPointer,
            )
        }
        CompositionLocalProvider(LocalDeviceProfile provides profile) {
            content()
        }
    }
}

/**
 * 按当前容器可用空间派生的 [DeviceProfile]：在独立组件预览/单测未包裹 [ProvideDeviceProfile]
 * 时仍能依据容器宽高准确计算，同时继承全局外设检测状态。
 */
@Composable
fun rememberScopedDeviceProfile(maxWidth: Dp, maxHeight: Dp): DeviceProfile {
    val global = LocalDeviceProfile.current
    return remember(maxWidth, maxHeight, global.hasExternalKeyboard, global.hasExternalPointer) {
        computeDeviceProfile(
            widthDp = maxWidth.value.toInt(),
            heightDp = maxHeight.value.toInt(),
            hasExternalKeyboard = global.hasExternalKeyboard,
            hasExternalPointer = global.hasExternalPointer,
        )
    }
}
