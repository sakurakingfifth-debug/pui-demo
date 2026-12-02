package com.panl.pui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.ContextWrapper
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.net.Uri
import android.os.Build
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.WindowManager
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.statusBars
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.core.view.WindowCompat

// ---------------- 壁纸取色 ----------------

@Composable
actual fun rememberWallpaperAccent(
    darkTheme: Boolean,
    dynamicAccent: Boolean,
    fallback: Color
): Color {
    if (!dynamicAccent || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return fallback
    val ctx = LocalContext.current
    return remember(darkTheme, ctx) {
        runCatching {
            if (darkTheme) dynamicDarkColorScheme(ctx).primary
            else dynamicLightColorScheme(ctx).primary
        }.getOrDefault(fallback)
    }
}

// ---------------- 触感 ----------------
//
// CLOCK_TICK 从 API 3 就存在，AOSP 的 NumberPicker / TimePicker 一直用它，
// 各家 OEM 都有真实映射；SEGMENT_TICK 之类 API 34 新常量在部分厂商上会退化成
// 几乎感觉不到的 TEXTURE_TICK 兜底（实测 OPPO ColorOS 17）。

@Composable
actual fun rememberTickHaptic(): () -> Unit {
    val view = LocalView.current
    return remember(view) {
        { view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) }
    }
}

@Composable
actual fun rememberToggleHaptic(checked: Boolean): () -> Unit {
    val view = LocalView.current
    return remember(view, checked) {
        {
            view.performHapticFeedback(
                if (checked) HapticFeedbackConstants.CLOCK_TICK
                else HapticFeedbackConstants.KEYBOARD_TAP
            )
        }
    }
}

// ---------------- 系统栏高度 ----------------

@Composable
actual fun rememberStatusBarHeight(): Dp =
    WindowInsets.statusBars.asPaddingValues().calculateTopPadding()

@Composable
actual fun rememberNavigationBarHeight(): Dp =
    WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

// ---------------- 顶部渐进模糊 + NavBar 毛玻璃 ----------------
//
// 一次 AGSL 同时算两件事：
//   1. 顶部渐进模糊：模糊半径只取决于像素 y，内容怎么滚，顶部那一段始终是糊的；
//   2. NavBar 胶囊内的毛玻璃：胶囊区域内再做一次等半径模糊，边缘用圆角矩形的有符号距离羽化。
//
// 为什么不用 RenderEffect 拼「blur + 蒙版 + blend」那一套：
//   那套要把同一个 RenderEffect 节点（base）用在两个地方（一次进 blur，一次进 blend），
//   而 RenderEffect 图里一个节点只能被消费一次 —— 在部分设备上整条链会静默失效，
//   表现就是「顶部糊了，但 NavBar 底下是清的」。放进同一个 shader 里就没有这个问题。
//
// 采样：跟着半径走 —— 顶部 8+16=24 次，往下线性递减到 8 次；胶囊区域固定 14 次。
// 1.0.72 之前是顶部固定 48、胶囊 32，144Hz 屏上 GPU 要 9.8ms（预算 6.91ms），是卡顿主因。
// 现在这组数 GPU 约 6.3ms，28dp 半径下看不出颗粒感。要加采样先做同构建 A/B，别凭感觉调。

private const val PROGRESSIVE_BLUR_AGSL = """
uniform shader content;
uniform float2 size;
uniform float blurH;
uniform float maxR;

// NavBar 胶囊（图层坐标系）
uniform float2 barCenter;
uniform float2 barHalf;
uniform float barRadius;
uniform float barBlur;
uniform float barOn;

float hash(float2 p) {
    return fract(52.9829189 * fract(dot(p, float2(0.06711056, 0.00583715))));
}

// 圆角矩形的有符号距离：<0 在内部
float sdRoundBox(float2 p, float2 b, float r) {
    float2 q = abs(p) - b + r;
    return length(max(q, float2(0.0, 0.0))) + min(max(q.x, q.y), 0.0) - r;
}

// 超椭圆的有符号距离（近似）：|x/a|^n + |y/b|^n = 1。栏体改形后蒙版要跟着变，
// 否则模糊只在圆角矩形里，超椭圆的角上会露白边。
float sdSquircle(float2 p, float2 b, float n) {
    float2 q = abs(p) / max(b, float2(1.0, 1.0));
    float d = pow(pow(q.x, n) + pow(q.y, n), 1.0 / n) - 1.0;
    return d * min(b.x, b.y);
}

// 黄金角螺旋采样，n 次
half4 spiralBlur(float2 c, float r, float rot, int n) {
    half4 acc = half4(0.0);
    float wsum = 0.0;
    for (int i = 0; i < 24; i++) {
        if (i >= n) break;
        float fi = float(i);
        float a = fi * 2.3999632 + rot;
        float rad = sqrt((fi + 0.5) / float(n)) * r;
        float2 p = clamp(c + float2(cos(a), sin(a)) * rad,
                         float2(0.5, 0.5), size - float2(0.5, 0.5));
        float w = 1.0 - 0.5 * (rad / r);
        acc += half4(content.eval(p)) * half(w);
        wsum += w;
    }
    return acc / half(wsum);
}

half4 main(float2 c) {
    // 顶部渐进模糊
    float t = clamp(1.0 - c.y / blurH, 0.0, 1.0);
    // pow(t, 0.55)：顶端一大段都维持在接近满半径，接近带底才快速衰减。
    // 原来的 t*(2-t) 衰减太快，只有最顶上十几像素是糊的，看起来像「没模糊」。
    float r = maxR * pow(t, 0.55);
    // 采样数跟着半径走：顶端半径最大才用满 32 次，越往下越少。
    // 这条带子占了整屏约 1/8 的像素，144Hz 屏上每帧 26M 次采样是压不住的主因。
    half4 col = (r < 0.75)
        ? half4(content.eval(c))
        : spiralBlur(c, r, hash(c) * 6.2831853,
                     8 + int(clamp(r / max(maxR, 0.001), 0.0, 1.0) * 16.0));

    // NavBar 胶囊内的毛玻璃
    if (barOn > 0.5) {
        // 栏体半径 = 半高 → Impeller 查表得 n = 2，也就是正圆角胶囊，
        // 直接复用圆角矩形 SDF 最省事（超椭圆那一支只在半径更小的形状上用）。
        // 半径必须钳到半尺寸：拉伸时高度会被压（scaleY 略小于 1），
        // 不钳的话圆角半径 > 半高，胶囊端头就会算歪、露出一条缝。
        float rr = min(barRadius, min(barHalf.x, barHalf.y));
        float d = sdRoundBox(c - barCenter, barHalf, rr);
        float k = 1.0 - smoothstep(-1.0, 1.0, d);
        if (k > 0.002) {
            half4 b = spiralBlur(c, barBlur, hash(c + float2(17.0, 31.0)) * 6.2831853, 14);
            col = mix(col, b, half(k));
        }
    }
    return col;
}
"""

@Composable
actual fun Modifier.puiProgressiveTopBlur(
    height: Dp,
    maxRadius: Dp,
    backdrop: NavBackdrop?
): Modifier {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return this
    val shader = remember { RuntimeShader(PROGRESSIVE_BLUR_AGSL) }
    return this.graphicsLayer {
        shader.setFloatUniform("size", size.width, size.height)
        shader.setFloatUniform("blurH", height.toPx())
        shader.setFloatUniform("maxR", maxRadius.toPx())

        // 胶囊几何：跟随 NavBar 的拉伸（pull / press）
        var barOn = 0f
        if (backdrop != null) {
            val px = backdrop.pullX?.value
            val py = backdrop.pullY?.value
            val pr = backdrop.press?.value
            val w = backdrop.barSize.width.toFloat()
            val h = backdrop.barSize.height.toFloat()
            if (px != null && py != null && pr != null && w > 0f && h > 0f) {
                // 用栏体实际生效的缩放/位移（已钳制），不要按 pullX/pullY 重算 ——
                // 重算的是没钳制的值，钳制之后蒙版会错位，模糊从端头漏出去
                val sx = backdrop.effScaleX
                val sy = backdrop.effScaleY
                val cx = backdrop.barOrigin.x - backdrop.origin.x + w / 2f + backdrop.effShiftX
                val cy = backdrop.barOrigin.y - backdrop.origin.y + h / 2f + backdrop.effShiftY
                shader.setFloatUniform("barCenter", cx, cy)
                // 蒙版比栏体收 1.5px：蒙版一旦比方框大一点点，模糊就会在端头外沿
                // 露出一圈「脏边」（深色页面上看是一块发灰的圆角）
                val inset = 1.5f
                shader.setFloatUniform(
                    "barHalf",
                    (w * sx / 2f - inset).coerceAtLeast(0f),
                    (h * sy / 2f - inset).coerceAtLeast(0f)
                )
                // 圆角跟着栏体常量走，不随纵向拉伸放大 —— 真实的圆角矩形被拉高时，
                // 半径是不变的，按 h/2 传会越拉越圆（改形前的胶囊才该那样）。
                shader.setFloatUniform("barRadius", PuiBarMetrics.cornerRadius.toPx())
                shader.setFloatUniform("barBlur", backdrop.blurPx)
                barOn = 1f
            }
        }
        shader.setFloatUniform("barOn", barOn)

        compositingStrategy = CompositingStrategy.Offscreen
        renderEffect = RenderEffect
            .createRuntimeShaderEffect(shader, "content")
            .asComposeRenderEffect()
    }
}

actual val PuiPlatformSupportsBlur: Boolean
    get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

// ---------------- 实时模糊（背景景深） ----------------

@Composable
actual fun Modifier.puiRealtimeBlur(progress: () -> Float, maxRadius: Dp): Modifier {
    // 半径量化到 0.5px，同一个效果对象复用 —— 每帧新建一个 RenderEffect 会一直产生 native 垃圾
    val cache = remember { BlurEffectCache() }
    // createBlurEffect 是 API 31 才有的；低版本直接不加效果，动画本身照常
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return this
    return this.graphicsLayer {
        val p = progress().coerceIn(0f, 1f)
        // 只在「完全不用糊」时摘掉效果。这里**不判断上界**：
        // 调用方传进来的进度通常已经被压过曲线（比如 ×2.2），很快就是 1.0，
        // 要是拿 1.0 当「已经盖住」的信号，模糊会在动画刚过一半时整段消失 —— 背景就漏出来了。
        // 「什么时候可以省掉」由调用方决定（传 0 表示不用糊）。
        val on = p > 0.002f
        compositingStrategy = if (on) CompositingStrategy.Offscreen else CompositingStrategy.Auto
        renderEffect = if (on) cache.get(maxRadius.toPx() * p).asComposeRenderEffect() else null
    }
}

/** 按量化后的半径缓存 `RenderEffect`，避免每帧重新创建。 */
private class BlurEffectCache {
    private var radius = -1f
    private var effect: RenderEffect? = null

    fun get(r: Float): RenderEffect {
        val q = (r * 2f).toInt() / 2f
        val cached = effect
        if (cached != null && q == radius) return cached
        radius = q
        return RenderEffect.createBlurEffect(q, q, android.graphics.Shader.TileMode.CLAMP)
            .also { effect = it }
    }
}

// ---------------- 系统栏图标明暗 ----------------

@Composable
actual fun PuiSystemBarsAppearance(darkTheme: Boolean) {
    val view = LocalView.current
    SideEffect {
        // Compose 的 LocalView.context 常常是 ContextThemeWrapper，不能直接 as Activity
        val window = view.context.findActivity()?.window ?: return@SideEffect
        val controller = WindowCompat.getInsetsController(window, view)
        controller.isAppearanceLightStatusBars = !darkTheme
        controller.isAppearanceLightNavigationBars = !darkTheme
    }
}

private fun Context.findActivity(): Activity? {
    var ctx: Context = this
    while (ctx is ContextWrapper) {
        if (ctx is Activity) return ctx
        ctx = ctx.baseContext
    }
    return null
}

@Composable
actual fun PuiDialogWindowEffect(scrim: Boolean, bottomAligned: Boolean) {
    val view = LocalView.current
    SideEffect {
        runCatching {
            val window = (view.parent as? DialogWindowProvider)?.window ?: return@runCatching
            if (scrim) {
                window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                window.setDimAmount(0.32f)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                window.setDimAmount(0f)
            }
            window.setGravity(
                if (bottomAligned) Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL else Gravity.CENTER
            )
        }
    }
}

@Composable
actual fun rememberUrlOpener(): (String) -> Unit {
    val ctx = LocalContext.current
    return remember(ctx) {
        { url: String ->
            runCatching {
                ctx.startActivity(
                    Intent(Intent.ACTION_VIEW, Uri.parse(url))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }
    }
}

actual suspend fun fetchLatestRelease(repo: String): PuiRelease? = withContext(Dispatchers.IO) {
    runCatching {
        val conn = (URL("https://api.github.com/repos/$repo/releases/latest")
            .openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000
            readTimeout = 8000
            setRequestProperty("Accept", "application/vnd.github+json")
            // GitHub 要求带 UA；部分网络/代理也会拒掉默认的 Dalvik UA
            setRequestProperty("User-Agent", "PUIDemo/${com.panl.puidemo.AppInfo.VERSION}")
        }
        try {
            val code = runCatching { conn.responseCode }.getOrDefault(-1)
            if (code !in 200..299) {
                // 最常见的失败是匿名限流（60 次/小时/IP），把服务端原话留一行，方便分辨
                android.util.Log.w(
                    "PuiUpdate",
                    "HTTP $code: " + runCatching {
                        conn.errorStream?.bufferedReader()?.use { it.readText() }?.take(200)
                    }.getOrNull()
                )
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
    }.onFailure {
        android.util.Log.w("PuiUpdate", "fetchLatestRelease 失败", it)
    }.getOrNull()
}

@Composable
actual fun Modifier.puiMetaball(blur: Dp, alphaBoost: Float): Modifier {
    val r = with(LocalDensity.current) { blur.toPx() / 2f }
    return this.graphicsLayer {
        // 只 boost alpha：颜色通道全 0，形状最后靠 layer 的 alpha 上色
        // 只动 alpha：RGB 原样保留，否则填充色会被抹成黑/白
        val matrix = android.graphics.ColorMatrix(
            floatArrayOf(
                1f, 0f, 0f, 0f, 0f,
                0f, 1f, 0f, 0f, 0f,
                0f, 0f, 1f, 0f, 0f,
                0f, 0f, 0f, alphaBoost, -alphaBoost * 127f
            )
        )
        val filter = android.graphics.ColorMatrixColorFilter(matrix)
        renderEffect = android.graphics.RenderEffect
            .createColorFilterEffect(
                filter,
                android.graphics.RenderEffect.createBlurEffect(r, r, android.graphics.Shader.TileMode.CLAMP)
            )
            .asComposeRenderEffect()
        compositingStrategy = CompositingStrategy.Offscreen
    }
}

private const val LENS_AGSL = """
uniform shader content;
uniform float2 uTextSize;
uniform float2 uCenter;
uniform float2 uHalf;
uniform float uRadius;
uniform float uStrength;

float sdRound(float2 p, float2 b, float r) {
    float2 q = abs(p) - b + r;
    return length(max(q, float2(0.0, 0.0))) + min(max(q.x, q.y), 0.0) - r;
}

half4 main(float2 fc) {
    float4 src = content.eval(fc);
    if (uStrength <= 0.001) return src;

    float2 p = fc - uCenter;
    float d = sdRound(p, uHalf, uRadius);
    float rim = 8.0;                        // 折射带宽度（px）
    if (d > rim) return src;                // 透镜之外原样

    float len = length(p);
    float2 dir = len > 0.001 ? p / len : float2(0.0, -1.0);

    // ① 轻微放大：向内取样（1.03 → 大 3%）。靠近边缘时放大系数渐变回 1.0，
    //    否则边界像素被重采样，曲线边缘会出现锯齿/台阶
    float inside = smoothstep(0.0, 8.0, -d);
    float2 q = p / mix(1.0, 1.03, inside);
    // ② 边缘折射：越靠边，采样越往外推
    float t = clamp(1.0 - max(d, 0.0) / rim, 0.0, 1.0);
    float bend = (1.0 - t) * (1.0 - t) * rim * 0.0;
    // 不再向外采样：外侧是更暗的栏体，会把一圈脏色吸进托盘。
    // 只保留「向内放大」，边缘用高光交代。
    float2 sp = uCenter + q;
    half4 col = content.eval(sp);

    // ③ 不再画缘光带 / 边线：FlClash 的胶囊是纯色平铺，
    //    加一圈高光反而成了「内描边」，缩到 1.5% 也还是看得出来。

    return mix(src, col, half(clamp(uStrength, 0.0, 1.0)));
}
"""

@Composable
actual fun Modifier.puiLensRefraction(spec: () -> LensSpec): Modifier {
    val shader = remember { RuntimeShader(LENS_AGSL) }
    return this.graphicsLayer {
        val s = spec()
        shader.setFloatUniform("uTextSize", size.width, size.height)
        shader.setFloatUniform("uCenter", s.center.x, s.center.y)
        shader.setFloatUniform("uHalf", s.halfSize.width, s.halfSize.height)
        shader.setFloatUniform("uRadius", s.radiusPx)
        shader.setFloatUniform("uStrength", s.strength)
        renderEffect = RenderEffect
            .createRuntimeShaderEffect(shader, "content")
            .asComposeRenderEffect()
        compositingStrategy = CompositingStrategy.Offscreen
    }
}
