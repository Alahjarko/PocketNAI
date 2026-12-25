package net.pocketnai.ui.common

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class DeviceProfileTest {

    @Test fun portraitPhoneHidesDesktopInputSettingsWithoutPeripherals() {
        val profile = computeDeviceProfile(
            widthDp = 412,
            heightDp = 915,
            hasExternalKeyboard = false,
            hasExternalPointer = false,
        )
        assertThat(profile.formFactor).isEqualTo(WindowFormFactor.PHONE)
        assertThat(profile.isTabletLike).isFalse()
        assertThat(profile.useNavigationRail).isFalse()
        assertThat(profile.useSplitWorkspace).isFalse()
        assertThat(profile.useWideChatSidebar).isFalse()
        assertThat(profile.showDesktopInputSettings).isFalse()
        assertThat(profile.showChatEnterToSend(chatEnabled = true)).isFalse()
    }

    @Test fun landscapePhoneDoesNotMisclassifyAsTablet() {
        val profile = computeDeviceProfile(
            widthDp = 915,
            heightDp = 412,
            hasExternalKeyboard = false,
            hasExternalPointer = false,
        )
        assertThat(profile.formFactor).isEqualTo(WindowFormFactor.PHONE)
        assertThat(profile.useNavigationRail).isFalse()
        assertThat(profile.useSplitWorkspace).isFalse()
        assertThat(profile.useWideChatSidebar).isFalse()
        assertThat(profile.showDesktopInputSettings).isFalse()
    }

    @Test fun phoneWithExternalKeyboardRevealsDesktopInputSettings() {
        val profile = computeDeviceProfile(
            widthDp = 412,
            heightDp = 915,
            hasExternalKeyboard = true,
            hasExternalPointer = false,
        )
        assertThat(profile.formFactor).isEqualTo(WindowFormFactor.PHONE)
        assertThat(profile.useSplitWorkspace).isFalse()
        assertThat(profile.showDesktopInputSettings).isTrue()
        assertThat(profile.showChatEnterToSend(chatEnabled = false)).isFalse()
        assertThat(profile.showChatEnterToSend(chatEnabled = true)).isTrue()
    }

    @Test fun unfoldedFoldableUsesRailWithoutWideChatSidebar() {
        val profile = computeDeviceProfile(
            widthDp = 690,
            heightDp = 840,
            hasExternalKeyboard = false,
            hasExternalPointer = false,
        )
        assertThat(profile.formFactor).isEqualTo(WindowFormFactor.MEDIUM)
        assertThat(profile.useNavigationRail).isTrue()
        assertThat(profile.useSplitWorkspace).isFalse()
        assertThat(profile.useWideChatSidebar).isFalse()
        assertThat(profile.showDesktopInputSettings).isTrue()
    }

    @Test fun portraitTablet768EnablesSplitWorkspace() {
        val profile = computeDeviceProfile(
            widthDp = 768,
            heightDp = 1024,
            hasExternalKeyboard = false,
            hasExternalPointer = false,
        )
        assertThat(profile.formFactor).isEqualTo(WindowFormFactor.MEDIUM)
        assertThat(profile.useNavigationRail).isTrue()
        assertThat(profile.useSplitWorkspace).isTrue()
        assertThat(profile.useWideChatSidebar).isFalse()
    }

    @Test fun landscapeTabletEnablesFullExpandedWorkspace() {
        val profile = computeDeviceProfile(
            widthDp = 1280,
            heightDp = 800,
            hasExternalKeyboard = false,
            hasExternalPointer = false,
        )
        assertThat(profile.formFactor).isEqualTo(WindowFormFactor.EXPANDED)
        assertThat(profile.useNavigationRail).isTrue()
        assertThat(profile.useSplitWorkspace).isTrue()
        assertThat(profile.useWideChatSidebar).isTrue()
        assertThat(profile.showDesktopInputSettings).isTrue()
        assertThat(profile.showChatEnterToSend(chatEnabled = true)).isTrue()
        assertThat(profile.showChatEnterToSend(chatEnabled = false)).isFalse()
    }
}
