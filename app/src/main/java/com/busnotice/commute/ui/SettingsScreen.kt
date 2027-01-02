package com.busnotice.commute.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import android.widget.Toast
import androidx.compose.ui.unit.sp
import com.busnotice.commute.Places
import com.busnotice.commute.Transit

/** 设置：家和公司、线路数据、自动启动（法定节假日）、行程回放、设置检查、首次引导、系统备份、迁移、更新（入口在「关于」页）、学习数据 */
@Composable
fun SettingsScreen(
    onBack: () -> Unit,
    onChecks: (() -> Unit)? = null,
    onOnboarding: (() -> Unit)? = null,
    onImport: (() -> Unit)? = null,
    onRoutes: (() -> Unit)? = null,
    onReview: (() -> Unit)? = null,
    onAbout: (() -> Unit)? = null,
) {
    val ctx = LocalContext.current
    val dark = isSystemInDarkTheme()
    var sourceOpen by remember { mutableStateOf(false) }
    var confirmReset by remember { mutableStateOf(false) }
    var resetVer by remember { mutableStateOf(0) }
    var confirmRestore by remember { mutableStateOf(false) }
    var exportOpen by remember { mutableStateOf(false) }
    var undoOpen by remember { mutableStateOf(false) }
    val undoAt = remember(undoOpen) { com.busnotice.commute.MigrationStore.undoAt(ctx) }
    GlassPage(title = "设置", onBack = onBack) {
        sectionHeader("家和公司")
        item { androidx.compose.runtime.key(resetVer) { PlacesSetup() } }
        sectionHeader("线路数据")
        item {
            GlassRow(
                headline = "数据源",
                supporting = when {
                    Transit.hasExtraSource -> Transit.static.title
                    Transit.mode == Transit.DataMode.DEMO -> "演示数据（虚构城市）"
                    else -> "边用边学"
                },
                onClick = { sourceOpen = true },
            )
        }
        if (onRoutes != null) item {
            GlassRow(headline = "我的线路", supporting = "按站名新建线路、生成反向线路，导入或导出线路文件", onClick = onRoutes)
        }
        sectionHeader("自动启动")
        item {
            var holidayOn by remember { mutableStateOf(com.busnotice.commute.WorkCalendar.enabled(ctx)) }
            GlassRow(
                headline = "按法定节假日调整",
                onClick = { holidayOn = !holidayOn; com.busnotice.commute.WorkCalendar.setEnabled(ctx, holidayOn) },
                supportingContent = {
                    androidx.compose.material3.Text(
                        "开启后，法定节假日不自动启动，调休上班日按工作日启动；需要时可在首页手动开始。" +
                            "已收录 ${com.busnotice.commute.WorkCalendar.coveredYears().joinToString("、")} 年安排，未收录的年份按所选星期几启动。",
                        fontSize = 13.sp, lineHeight = 18.sp, color = Fuse.dim(dark),
                    )
                },
                trailing = {
                    androidx.compose.material3.Switch(checked = holidayOn, onCheckedChange = {
                        holidayOn = it; com.busnotice.commute.WorkCalendar.setEnabled(ctx, it)
                    })
                },
            )
        }
        if (onReview != null) {
            sectionHeader("行程记录")
            item {
                GlassRow(headline = "行程回放", supporting = "按天查看各项判定与提醒的时刻，与参考时刻对照，并逐项反馈准确度", onClick = onReview)
            }
        }
        if (onChecks != null || onOnboarding != null) sectionHeader("权限与引导")
        if (onChecks != null) item {
            GlassRow(headline = "设置检查", supporting = "权限、电池与手机厂商的后台设置，与首页「设置检查」相同", onClick = onChecks)
        }
        if (onOnboarding != null) item {
            GlassRow(headline = "重看首页介绍", supporting = "回到首页重新逐项介绍，已有的行程和设置不受影响", onClick = onOnboarding)
        }
        sectionHeader("备份")
        item {
            var backupOn by remember { mutableStateOf(com.busnotice.commute.SystemBackup.enabled(ctx)) }
            GlassRow(
                headline = "参与系统备份",
                onClick = { backupOn = !backupOn; com.busnotice.commute.SystemBackup.setEnabled(ctx, backupOn) },
                supportingContent = {
                    androidx.compose.material3.Text(
                        "开启后，行程、设置和学习结果会随手机云备份和换机迁移恢复；原始定位记录不备份。关闭后，下一次系统备份起不再带走本 App 的数据。",
                        fontSize = 13.sp, lineHeight = 18.sp, color = Fuse.dim(dark),
                    )
                },
                trailing = {
                    androidx.compose.material3.Switch(checked = backupOn, onCheckedChange = {
                        backupOn = it; com.busnotice.commute.SystemBackup.setEnabled(ctx, it)
                    })
                },
            )
        }
        sectionHeader("迁移")
        item {
            GlassRow(headline = "迁移到新手机",
                supporting = "导出加密的迁移文件和恢复码：行程、设置、学习结果，可选包含行程轨迹和原始定位",
                onClick = { exportOpen = true })
        }
        if (onImport != null) item {
            GlassRow(headline = "从迁移文件恢复", supporting = "用旧手机导出的迁移文件和恢复码替换这台手机上的数据",
                onClick = onImport)
        }
        if (undoAt != null) item {
            GlassRow(headline = "撤销上次导入",
                supporting = "恢复到 " + java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault()).format(java.util.Date(undoAt)) +
                    " 导入之前的数据；导入后 7 天内可撤销一次",
                onClick = { undoOpen = true })
        }
        if (onAbout != null) {
            sectionHeader("更新")
            item {
                GlassRow(headline = "关于", supporting = "版本信息、检查更新、接收测试版更新、更新来源与仓库地址", onClick = onAbout)
            }
        }
        sectionHeader("学习数据")
        item {
            GlassRow(headline = "重置自动学习的常去地点", supporting = "清空自动学到的家和公司，手动设置的保留",
                onClick = { confirmReset = true })
        }
        Places.backupAt(ctx).takeIf { it > 0 && resetVer >= 0 }?.let { at ->
            item {
                val t = java.time.Instant.ofEpochMilli(at).atZone(java.time.ZoneId.systemDefault())
                GlassRow(headline = "恢复重置前的常去地点",
                    supporting = "备份于 %d 月 %d 日 %02d:%02d".format(t.monthValue, t.dayOfMonth, t.hour, t.minute),
                    onClick = { confirmRestore = true })
            }
        }
    }
    if (sourceOpen) SourceDialog(dark) { sourceOpen = false }
    if (exportOpen) ExportMigrationDialog { exportOpen = false }
    if (undoOpen) UndoImportDialog { undoOpen = false }
    if (confirmReset) ConfirmDestructiveDialog(
        RESET_PLACES_TITLE, RESET_PLACES_MESSAGE, "重置",
        onConfirm = {
            Places.reset(ctx); confirmReset = false; resetVer++
            Toast.makeText(ctx, "已清空，将重新学习", Toast.LENGTH_SHORT).show()
        },
        onDismiss = { confirmReset = false },
    )
    if (confirmRestore) ConfirmDestructiveDialog(
        "恢复重置前的常去地点？", "将以重置前的备份替换当前自动学到的数据；手动设置的位置保留。", "恢复",
        onConfirm = {
            confirmRestore = false
            val ok = Places.restoreBackup(ctx); resetVer++
            Toast.makeText(ctx, if (ok) "已恢复" else "没有可恢复的备份", Toast.LENGTH_SHORT).show()
        },
        onDismiss = { confirmRestore = false },
    )
}
