package com.panl.pui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

/*
 * 桌面侧（Compose Desktop）的 PUI 平台实现。
 *
 * 桌面没有壁纸取色、没有系统触感、没有状态栏，模糊也不走 AGSL，
 * 所以这里全部退化为「安全的最小实现」：界面结构、尺寸、配色与 Android 完全一致，
 * 只有那几项系统能力是空的。用来快速调样式足够。
 */

@Composable
actual fun rememberWallpaperAccent(
    darkTheme: Boolean,
    dynamicAccent: Boolean,
    fallback: Color
): Color = fallback

@Composable
actual fun rememberTickHaptic(): () -> Unit = {}

@Composable
actual fun rememberToggleHaptic(checked: Boolean): () -> Unit = {}

@Composable
actual fun rememberStatusBarHeight(): Dp = 0.dp

@Composable
actual fun rememberNavigationBarHeight(): Dp = 0.dp

@Composable
actual fun Modifier.puiProgressiveTopBlur(
    height: Dp,
    maxRadius: Dp,
    backdrop: NavBackdrop?
): Modifier = this

actual val PuiPlatformSupportsBlur: Boolean = false

/**
 * 桌面侧用 `Modifier.blur` 近似（skiko 的 `ImageFilter.makeBlur`）。
 *
 * 和 Android 版的差别：这里是**组合期**读 progress，每帧会重组一次外层，
 * 只适合当调样式用的预览；真机的流畅度靠 Android 那份 `graphicsLayer` 实现。
 */
@Composable
actual fun Modifier.puiRealtimeBlur(progress: () -> Float, maxRadius: Dp): Modifier {
    val p = progress().coerceIn(0f, 1f)
    return if (p <= 0.002f) this else this.blur(maxRadius * p)
}

@Composable
actual fun PuiSystemBarsAppearance(darkTheme: Boolean) = Unit

/** 桌面侧没有窗口遮罩 / gravity 这一套，Dialog 由 Compose 自己摆。 */
@Composable
actual fun PuiDialogWindowEffect(scrim: Boolean, bottomAligned: Boolean) = Unit

/** 桌面侧交给系统默认浏览器；没有图形环境时静默失败。 */
@Composable
actual fun rememberUrlOpener(): (String) -> Unit = { url: String ->
    runCatching { java.awt.Desktop.getDesktop().browse(java.net.URI(url)) }
}

actual suspend fun fetchLatestRelease(repo: String): PuiRelease? = withContext(Dispatchers.IO) {
    runCatching {
        val conn = (URL("https://api.github.com/repos/$repo/releases/latest")
            .openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000
            readTimeout = 8000
            setRequestProperty("Accept", "application/vnd.github+json")
        }
        try {
            if (conn.responseCode !in 200..299) {
                null
            } else {
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val tag = Regex("\"tag_name\"\\s*:\\s*\"([^\"]+)\"").find(body)?.groupValues?.get(1)
                if (tag == null) {
                    null
                } else {
                    // body 是 JSON 字符串，换行和引号都是转义过的
                    val notes = Regex("\"body\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").find(body)
                        ?.groupValues?.get(1)
                        ?.replace("\\r\\n", "\n")
                        ?.replace("\\n", "\n")
                        ?.replace("\\\"", "\"")
                        ?.replace("\\\\", "\\")
                        .orEmpty()
                    PuiRelease(tag, notes)
                }
            }
        } finally {
            conn.disconnect()
        }
    }.getOrNull()
}

/** 桌面侧没有 RenderEffect 链，只能退化成普通模糊（形状不会真正粘连）。 */
@Composable
actual fun Modifier.puiMetaball(blur: Dp, alphaBoost: Float): Modifier =
    this.blur(blur / 2)

/** 桌面侧没有 AGSL，透镜折射原样跳过。 */
@Composable
actual fun Modifier.puiLensRefraction(spec: () -> LensSpec): Modifier = this
