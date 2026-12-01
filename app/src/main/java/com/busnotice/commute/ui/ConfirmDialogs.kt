package com.busnotice.commute.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable

/**
 * 破坏性操作的统一确认对话框：清空、删除、重置或覆盖用户数据前必须经此确认。
 * 确认按钮使用危险样式，取消为默认选项；点按对话框外部等同取消。
 */
@Composable
fun ConfirmDestructiveDialog(
    title: String,
    message: String,
    confirmText: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val dark = isSystemInDarkTheme()
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = DialogShape, containerColor = Fuse.surface(dark),
        titleContentColor = Fuse.ink(dark), textContentColor = Fuse.ink(dark),
        title = { Text(title) },
        text = { Text(message) },
        confirmButton = { DialogButton(confirmText, danger = true, onClick = onConfirm) },
        dismissButton = { DialogButton("取消", primary = true, onClick = onDismiss) },
    )
}

/** 重置常去地点的确认文案，主页菜单与设置页共用 */
const val RESET_PLACES_TITLE = "重置常去地点？"
const val RESET_PLACES_MESSAGE = "将清空自动学到的家和公司及全部定位采样，需重新学习约 3 天；手动设置的位置保留。清空前会自动备份，可在设置的「学习数据」中恢复。"
