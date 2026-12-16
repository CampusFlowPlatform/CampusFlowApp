package com.campus

import android.net.ConnectivityManager
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

class StartupSmokeTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun launchAndResumePreservesLoginForm() {
        compose.onNodeWithText("欢迎回来").assertExists()
        compose.onNodeWithText("登录").performScrollTo().assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithText("账号").performScrollTo().performTextInput("campus_smoke")
        // 等待输入提交和重组完成，再触发生命周期切换。
        compose.onNodeWithText("campus_smoke").assertExists()
        // 触发真实的 onStop / onResume，检查返回后输入与交互能力。
        val scenario = compose.activityRule.scenario
        scenario.moveToState(Lifecycle.State.CREATED)
        scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText("campus_smoke").fetchSemanticsNodes().size == 1
        }
        compose.onNodeWithText("campus_smoke").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("密码").performScrollTo().performClick().assertIsFocused()
        // 硬件键盘设备可能不显示软键盘，专门的键盘验收显式要求 IME 可见。
        if (InstrumentationRegistry.getArguments().getString("expectIme") == "true") {
            val decor = compose.activity.window.decorView
            compose.waitUntil(8_000) {
                compose.runOnUiThread {
                    ViewCompat.getRootWindowInsets(decor)?.isVisible(WindowInsetsCompat.Type.ime()) == true
                }
            }
        }
        compose.onNodeWithText("登录").performScrollTo().assertIsDisplayed().assertIsEnabled()
    }

    @Test fun disconnectedLoginShowsRetryAndUnlocksForm() {
        // 仅在离线设备运行，不改变真实手机网络设置，也不向在线服务提交测试表单。
        val network = compose.activity.getSystemService(ConnectivityManager::class.java)
        assumeTrue("请在断网的验收设备运行", network.activeNetwork == null)
        compose.onNodeWithText("账号").performScrollTo().performTextInput("campus_smoke")
        compose.onNodeWithText("密码").performScrollTo().performTextInput("offline_only")
        assumeTrue(network.activeNetwork == null)
        compose.onNodeWithText("登录").performScrollTo().performClick()
        compose.waitUntil(20_000) {
            compose.onAllNodesWithText("重试").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("暂时无法连接服务，请检查网络后重试").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("重试").performScrollTo().assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithText("账号").performScrollTo().performTextInput("1")
        compose.onNodeWithText("重试").assertDoesNotExist()
        compose.onNodeWithText("登录").assertIsEnabled()
    }
}
