package com.busnotice.commute.ui

import com.busnotice.commute.UpdateCheck
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * 「关于」页截图，用于与设计稿逐项对照：已是最新版、检查失败、发现新版本三种状态。
 * 输出到 app/build/outputs/roborazzi/，由 CI 作为构建产物上传。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h1240dp-xxhdpi")
class AboutScreenshotTest {
    private val at = LocalDateTime.of(2026, 12, 6, 16, 40).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    private val info = AboutInfo("0.5.1-beta.2", 50122, "3f2a9c1", "2026-12-06", "Invalided/CommuteCapsule")

    private fun shoot(name: String, ui: UpdateUi, checking: Boolean = false) =
        captureRoboImage("build/outputs/roborazzi/$name.png") {
            AppTheme {
                AboutContent(
                    info = info, ui = ui, checking = checking, prerelease = true, mode = UpdateCheck.Mode.AUTO,
                    onBack = {}, onCheck = {}, onPrerelease = {}, onMode = {}, onCopy = {}, onOpen = {}, onExport = {},
                )
            }
        }

    @Test fun latest() = shoot("about_latest", UpdateUi.Latest(at, "GitHub"))

    @Test fun failed() = shoot("about_failed", UpdateUi.Failed(at, listOf("GitHub API：返回 404", "发布页：连接超时", "jsDelivr：连接超时")))

    @Test fun available() = shoot("about_available", UpdateUi.Available(at, "0.5.1", "jsDelivr"))
}
