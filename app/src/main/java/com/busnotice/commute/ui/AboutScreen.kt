package com.busnotice.commute.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.busnotice.commute.BuildConfig
import com.busnotice.commute.R
import com.busnotice.commute.UpdateCheck
import com.busnotice.commute.Updater
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 「关于」页的静态信息 */
data class AboutInfo(
    val versionName: String,
    val versionCode: Long,
    val gitSha: String,
    val buildDate: String,
    val repo: String,
)

/** 更新卡片的状态 */
sealed interface UpdateUi {
    /** 本地构建：未配置仓库，不检查 */
    data object Disabled : UpdateUi
    data object Never : UpdateUi
    data class Latest(val at: Long, val source: String) : UpdateUi
    data class Available(val at: Long, val name: String, val source: String) : UpdateUi
    data class Failed(val at: Long, val attempts: List<String>) : UpdateUi
}

private val BrandBlue = Color(0xFF2B64E0)

internal fun channelOf(versionName: String): String = when {
    versionName.contains("-local") || versionName == "?" -> "本地构建"
    versionName.contains("-dev.") -> "开发版"
    versionName.contains('-') -> "测试版"
    else -> "正式版"
}

private fun fmt(at: Long) = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(at))

/** 关于：版本与构建信息、检查更新、地址、版本说明、更新日志与诊断记录 */
@Composable
fun AboutScreen(onBack: () -> Unit, autoCheck: Boolean = false) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val info = remember {
        AboutInfo(Updater.currentName(ctx), Updater.currentBuild(ctx), BuildConfig.GIT_SHA, BuildConfig.BUILD_DATE, Updater.repo)
    }
    LaunchedEffect(Unit) { Updater.restore(ctx) }
    val saved = Updater.last.value
    val ui: UpdateUi = when {
        info.repo.isBlank() -> UpdateUi.Disabled
        saved == null -> UpdateUi.Never
        saved.kind == "available" -> UpdateUi.Available(saved.at, saved.name ?: "", saved.source ?: "")
        saved.kind == "latest" -> UpdateUi.Latest(saved.at, saved.source ?: "")
        else -> UpdateUi.Failed(saved.at, saved.attempts)
    }
    var pre by remember { mutableStateOf(Updater.includePrerelease(ctx)) }
    var mode by remember { mutableStateOf(Updater.mode(ctx)) }
    var modeOpen by remember { mutableStateOf(false) }
    // 检查通常在 1 秒内完成：按钮至少保持「正在检查…」0.6 秒，结束后以提示告知结果（有新版本时由更新对话框提示）
    var busy by remember { mutableStateOf(false) }
    val check: () -> Unit = {
        if (!busy) scope.launch {
            busy = true
            val started = System.currentTimeMillis()
            val r = Updater.check(ctx, force = true)
            val rest = 600 - (System.currentTimeMillis() - started)
            if (rest > 0) kotlinx.coroutines.delay(rest)
            busy = false
            val msg = when (r) {
                is UpdateCheck.Result.UpToDate -> "已是最新版 v${info.versionName}"
                is UpdateCheck.Result.Failed -> "检查失败，原因见更新卡片"
                is UpdateCheck.Result.Available, null -> null
            }
            if (msg != null) Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
        }
    }
    LaunchedEffect(Unit) { if (autoCheck) check() }

    AboutContent(
        info = info, ui = ui, checking = busy || Updater.checking.value, prerelease = pre, mode = mode,
        onBack = onBack,
        onCheck = check,
        onPrerelease = { pre = it; Updater.setIncludePrerelease(ctx, it) },
        onMode = { modeOpen = true },
        onCopy = { copy(ctx, it) },
        onOpen = { open(ctx, it) },
        onExport = { if (!Updater.shareDiagnostics(ctx)) Toast.makeText(ctx, "导出失败", Toast.LENGTH_SHORT).show() },
    )
    if (modeOpen) SourcePickerDialog(mode, onPick = { mode = it; Updater.setMode(ctx, it); modeOpen = false }, onDismiss = { modeOpen = false })
}

private fun copy(ctx: Context, url: String) {
    val cm = ctx.getSystemService(ClipboardManager::class.java) ?: return
    cm.setPrimaryClip(ClipData.newPlainText("地址", url))
    Toast.makeText(ctx, "已复制", Toast.LENGTH_SHORT).show()
}

private fun open(ctx: Context, url: String) {
    runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        .onFailure { Toast.makeText(ctx, "没有可打开此地址的应用，已改为复制", Toast.LENGTH_SHORT).show(); copy(ctx, url) }
}

@Composable
fun AboutContent(
    info: AboutInfo,
    ui: UpdateUi,
    checking: Boolean,
    prerelease: Boolean,
    mode: UpdateCheck.Mode,
    onBack: () -> Unit,
    onCheck: () -> Unit,
    onPrerelease: (Boolean) -> Unit,
    onMode: () -> Unit,
    onCopy: (String) -> Unit,
    onOpen: (String) -> Unit,
    onExport: () -> Unit,
) {
    val dark = isSystemInDarkTheme()
    val ink = Fuse.ink(dark)
    val dim = Fuse.dim(dark)
    GlassPage(title = "关于", onBack = onBack) {
        // 应用信息
        item {
            AboutCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier.size(60.dp).clip(RoundedCornerShape(16.dp)).background(colorResource(R.color.launcher_bg)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(painterResource(R.drawable.ic_launcher_fg), null, tint = Color.Unspecified, modifier = Modifier.size(36.dp))
                    }
                    Spacer(Modifier.width(14.dp))
                    Column {
                        Text("通勤胶囊", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = ink)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("v${info.versionName}", fontSize = 16.sp, fontWeight = FontWeight.Medium, color = ink, style = TnumStyle)
                            Spacer(Modifier.width(10.dp))
                            ChannelBadge(channelOf(info.versionName), dark)
                        }
                    }
                }
                Spacer(Modifier.height(16.dp))
                Text("versionCode ${info.versionCode} · 构建 ${info.gitSha} · ${info.buildDate}", fontSize = 12.sp, color = dim, style = TnumStyle)
                Spacer(Modifier.height(4.dp))
                Text("开源许可 AGPL-3.0 · 数据仅保存在本机", fontSize = 12.sp, color = dim)
            }
        }
        // 更新
        item {
            AboutCard {
                CardTitle("更新")
                Spacer(Modifier.height(6.dp))
                UpdateStatus(ui, checking, dark)
                Spacer(Modifier.height(14.dp))
                if (ui is UpdateUi.Failed) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PillButton(onClick = onCheck, enabled = !checking, modifier = Modifier.weight(1f).height(44.dp)) {
                            Text(if (checking) "正在检查…" else "重新检查", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                        }
                        PillButton(onClick = { onOpen(UpdateCheck.releasesPage(info.repo)) }, secondary = true, modifier = Modifier.weight(1f).height(44.dp)) {
                            Text("打开发布页", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Text("可复制下方地址，在浏览器中下载安装包\n覆盖安装，数据保留", fontSize = 12.sp, lineHeight = 20.sp, color = dim)
                } else {
                    PillButton(onClick = onCheck, enabled = !checking && ui !is UpdateUi.Disabled, modifier = Modifier.fillMaxWidth().height(44.dp)) {
                        Text(
                            when {
                                checking -> "正在检查…"
                                ui is UpdateUi.Available -> "查看更新"
                                else -> "检查更新"
                            },
                            fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
                Divider(dark)
                Row(
                    Modifier.fillMaxWidth().clickable(role = Role.Switch) { onPrerelease(!prerelease) },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("接收测试版更新", fontSize = 15.sp, fontWeight = FontWeight.Medium, color = ink)
                        Text("测试版先提供新功能，稳定性低于正式版", fontSize = 12.sp, color = dim, modifier = Modifier.padding(top = 2.dp))
                    }
                    Spacer(Modifier.width(8.dp))
                    Switch(
                        checked = prerelease, onCheckedChange = onPrerelease,
                        colors = SwitchDefaults.colors(
                            checkedTrackColor = if (dark) Fuse.Yellow else Fuse.Night,
                            checkedThumbColor = if (dark) Fuse.Night else Color.White,
                            checkedBorderColor = Color.Transparent,
                            uncheckedTrackColor = Color(0x667F7F8C),
                            uncheckedThumbColor = Color.White,
                            uncheckedBorderColor = Color.Transparent,
                        ),
                    )
                }
                Divider(dark)
                Row(Modifier.fillMaxWidth().clickable(onClick = onMode), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("更新来源", fontSize = 15.sp, fontWeight = FontWeight.Medium, color = ink)
                        Text(mode.summary, fontSize = 12.sp, color = dim, modifier = Modifier.padding(top = 2.dp))
                    }
                    Spacer(Modifier.width(8.dp))
                    Text("${mode.title} ›", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = dim)
                }
            }
        }
        // 地址
        if (info.repo.isNotBlank()) item {
            AboutCard {
                CardTitle("地址")
                val rows = listOf(
                    "源代码仓库" to UpdateCheck.repoPage(info.repo),
                    "发布页（全部版本）" to UpdateCheck.releasesPage(info.repo),
                    "国内镜像（jsDelivr）" to UpdateCheck.mirrorBase(info.repo) + "/",
                )
                rows.forEachIndexed { i, (label, url) ->
                    if (i > 0) HorizontalDivider(thickness = 1.dp, color = Fuse.hairline(dark))
                    // 名称与操作同行，地址单独一行完整显示
                    Column(Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(label, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = ink, modifier = Modifier.weight(1f))
                            SmallPill("复制", dark) { onCopy(url) }
                            Spacer(Modifier.width(6.dp))
                            SmallPill("打开", dark) { onOpen(url) }
                        }
                        Text(
                            url.removePrefix("https://").removeSuffix("/"), fontSize = 11.sp,
                            maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis,
                            color = if (dark) Color(0xFF8FB0FF) else BrandBlue, modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                }
            }
        }
        // 版本说明
        item {
            AboutCard {
                CardTitle("版本说明")
                listOf(
                    "正式版" to "经过测试版验证后发布，默认渠道，适合日常使用。",
                    "测试版" to "先行提供新功能，用于真机验证，可能存在问题；开启「接收测试版更新」后提示。",
                    "版本只升不降" to "测试版切回正式版需等待更高版本号的正式版；直接安装旧版需先卸载，数据会丢失。",
                ).forEach { (h, b) ->
                    Spacer(Modifier.height(12.dp))
                    Text(h, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = ink)
                    Text(b, fontSize = 12.sp, lineHeight = 18.sp, color = dim, modifier = Modifier.padding(top = 3.dp))
                }
                Spacer(Modifier.height(4.dp))
            }
        }
        // 更新日志与诊断记录
        item {
            Column(Modifier.fillMaxWidth().glass(dark)) {
                if (info.repo.isNotBlank()) {
                    NavRow("更新日志", dark) { onOpen("https://github.com/${info.repo}/blob/main/CHANGELOG.md") }
                    HorizontalDivider(Modifier.padding(horizontal = 18.dp), thickness = 1.dp, color = Fuse.hairline(dark))
                }
                NavRow("导出诊断记录（含更新检查记录）", dark, onExport)
            }
        }
        item {
            Text("诊断记录仅保存在本机，导出后由用户自行发送，不会自动上传。", fontSize = 11.sp, color = dim,
                modifier = Modifier.padding(horizontal = 8.dp))
        }
    }
}

@Composable
private fun AboutCard(content: @Composable ColumnScope.() -> Unit) {
    val dark = isSystemInDarkTheme()
    Column(Modifier.fillMaxWidth().glass(dark).padding(horizontal = 18.dp, vertical = 18.dp), content = content)
}

@Composable
private fun CardTitle(text: String) {
    Text(text, fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Fuse.ink(isSystemInDarkTheme()))
}

@Composable
private fun Divider(dark: Boolean) {
    HorizontalDivider(Modifier.padding(vertical = 14.dp), thickness = 1.dp, color = Fuse.hairline(dark))
}

@Composable
private fun ChannelBadge(text: String, dark: Boolean) {
    val c = when (text) {
        "正式版" -> Fuse.BusGreen
        "测试版" -> Fuse.Amber
        else -> Fuse.dim(dark)
    }
    Box(Modifier.clip(CircleShape).background(c.copy(alpha = 0.16f)).padding(horizontal = 10.dp, vertical = 2.dp)) {
        Text(text, fontSize = 11.sp, fontWeight = FontWeight.Medium, color = c)
    }
}

@Composable
private fun UpdateStatus(ui: UpdateUi, checking: Boolean, dark: Boolean) {
    val dim = Fuse.dim(dark)
    val (dot, title) = when (ui) {
        UpdateUi.Disabled -> dim to "本地构建，不检查更新"
        UpdateUi.Never -> dim to "尚未检查"
        is UpdateUi.Latest -> Fuse.BusGreen to "已是最新版"
        is UpdateUi.Available -> Fuse.Amber to "发现新版本 v${ui.name}"
        is UpdateUi.Failed -> Fuse.MetroRed to "无法确认是否有新版本"
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(dot))
        Spacer(Modifier.width(7.dp))
        Text(title, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = if (dot == dim) Fuse.ink(dark) else dot)
    }
    val lines = when (ui) {
        is UpdateUi.Latest -> listOf("上次检查 ${fmt(ui.at)} · 来源 ${ui.source}")
        is UpdateUi.Available -> listOf("上次检查 ${fmt(ui.at)} · 来源 ${ui.source}")
        is UpdateUi.Failed -> ui.attempts + "检查时间 ${fmt(ui.at)}"
        else -> emptyList()
    }
    if (lines.isNotEmpty()) Spacer(Modifier.height(8.dp))
    lines.forEach { Text(it, fontSize = 12.sp, lineHeight = 19.sp, color = dim, style = TnumStyle) }
}

@Composable
private fun SmallPill(text: String, dark: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.height(24.dp).clip(CircleShape).background(Color.White.copy(alpha = if (dark) 0.12f else 0.85f))
            .clickable(role = Role.Button, onClick = onClick).padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) { Text(text, fontSize = 11.sp, fontWeight = FontWeight.Medium, color = Fuse.ink(dark)) }
}

@Composable
private fun NavRow(text: String, dark: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 18.dp, vertical = 18.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = Fuse.ink(dark), modifier = Modifier.weight(1f))
        Text("›", fontSize = 18.sp, color = Fuse.dim(dark))
    }
}

/** 更新来源选择 */
@Composable
private fun SourcePickerDialog(current: UpdateCheck.Mode, onPick: (UpdateCheck.Mode) -> Unit, onDismiss: () -> Unit) {
    val dark = isSystemInDarkTheme()
    val ink = Fuse.ink(dark)
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = DialogShape, containerColor = Fuse.surface(dark), titleContentColor = ink, textContentColor = ink,
        title = { Text("更新来源") },
        text = {
            Column {
                UpdateCheck.Mode.entries.forEach { m ->
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { onPick(m) }.padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = m == current, onClick = { onPick(m) },
                            colors = RadioButtonDefaults.colors(selectedColor = Fuse.accent(dark)))
                        Column(Modifier.weight(1f)) {
                            Text(m.title, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = ink)
                            Text(m.summary, fontSize = 12.sp, color = Fuse.dim(dark))
                        }
                    }
                }
            }
        },
        confirmButton = { DialogButton("关闭", onClick = onDismiss) },
    )
}
