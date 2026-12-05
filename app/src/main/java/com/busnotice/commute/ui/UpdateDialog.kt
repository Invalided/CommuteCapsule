package com.busnotice.commute.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.busnotice.commute.UpdateCheck
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.busnotice.commute.Updater
import kotlinx.coroutines.launch
import java.io.File

/**
 * 新版本提示：打开 App 与回到前台时静默检查（15 分钟节流，失败不打扰）；
 * 发现新版本或「关于」页检查到新版本时（[Updater.pending] 非空）弹出。
 */
@Composable
fun UpdateDialog(tick: Int) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val r = Updater.pending.value
    var progress by remember(r) { mutableFloatStateOf(-1f) }
    var file by remember(r) { mutableStateOf<File?>(null) }
    var error by remember(r) { mutableStateOf<String?>(null) }
    var waitPerm by remember(r) { mutableStateOf(false) }

    LaunchedEffect(tick) { if (Updater.pending.value == null) Updater.check(ctx) }
    // 去设置里打开「安装未知应用」后回来，自动接着安装
    LaunchedEffect(tick) { if (waitPerm) file?.let { waitPerm = !Updater.install(ctx, it) } }

    if (r == null) return
    val downloading = progress >= 0f && file == null && error == null
    val dark = isSystemInDarkTheme()
    val ink = Fuse.ink(dark)
    AlertDialog(
        onDismissRequest = { if (!downloading) Updater.pending.value = null },
        shape = DialogShape, containerColor = Fuse.surface(dark), titleContentColor = ink, textContentColor = ink,
        title = { Text(if (r.prerelease) "有新测试版 v${r.name}" else "有新版本 v${r.name}") },
        text = {
            Column {
                Text("当前 v${Updater.currentName(ctx)}，来源 ${r.source.shortLabel}。" + (error?.let { "\n$it。" } ?: ""))
                // 本次更新内容：按 Release 说明的板块列出，过长时可滚动；来源未提供说明时只给出发布页入口
                val sections = remember(r) { UpdateCheck.parseNotes(r.notes) }
                if (sections.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    Column(Modifier.fillMaxWidth().heightIn(max = 280.dp).verticalScroll(rememberScrollState())) {
                        sections.forEachIndexed { i, sec ->
                            if (sec.title.isNotEmpty()) Text(
                                sec.title, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(top = if (i == 0) 0.dp else 10.dp, bottom = 4.dp),
                            )
                            sec.items.forEach { Text("• $it", fontSize = 13.sp, lineHeight = 19.sp, color = Fuse.dim(dark), modifier = Modifier.padding(bottom = 3.dp)) }
                        }
                    }
                }
                if (Updater.repo.isNotBlank()) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        if (sections.isEmpty()) "查看本次更新内容 ›" else "查看完整说明 ›", fontSize = 13.sp, fontWeight = FontWeight.Medium,
                        color = Fuse.accent(dark),
                        modifier = Modifier.padding(vertical = 4.dp).clickable {
                            runCatching {
                                ctx.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,
                                    android.net.Uri.parse(UpdateCheck.releaseTagPage(Updater.repo, r.name))))
                            }
                        },
                    )
                }
                if (downloading) {
                    Spacer(Modifier.height(12.dp))
                    LinearProgressIndicator(
                        progress = { progress }, modifier = Modifier.fillMaxWidth().height(6.dp).clip(CircleShape),
                        color = Fuse.accent(dark), trackColor = Fuse.hairline(dark),
                        strokeCap = StrokeCap.Round, gapSize = 0.dp, drawStopIndicator = {},
                    )
                }
            }
        },
        confirmButton = {
            DialogButton(if (file != null) "安装" else if (downloading) "下载中…" else "更新", primary = true, enabled = !downloading, onClick = {
                val have = file
                if (have != null) waitPerm = !Updater.install(ctx, have)
                else {
                    error = null; progress = 0f
                    scope.launch {
                        when (val d = Updater.download(ctx, r) { progress = it }) {
                            is Updater.Download.Fail -> { error = d.reason; progress = -1f }
                            is Updater.Download.Ok -> { file = d.file; waitPerm = !Updater.install(ctx, d.file) }
                        }
                    }
                }
            })
        },
        dismissButton = {
            if (!downloading) Row2(
                onLater = { Updater.pending.value = null },
                onSkip = { Updater.skip(ctx, r); Updater.pending.value = null },
            )
        },
    )
}

@Composable
private fun Row2(onLater: () -> Unit, onSkip: () -> Unit) {
    androidx.compose.foundation.layout.Row {
        DialogButton("跳过此版", onClick = onSkip)
        DialogButton("稍后", onClick = onLater)
    }
}
