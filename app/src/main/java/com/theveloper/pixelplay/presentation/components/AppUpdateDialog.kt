package com.theveloper.pixelplay.presentation.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.theveloper.pixelplay.data.update.GithubReleaseChecker
import com.theveloper.pixelplay.data.update.UpdateOffer
import kotlinx.coroutines.launch

@Composable
fun AppUpdateDialog(
    offer: UpdateOffer,
    checker: GithubReleaseChecker,
    onDismiss: (dontAskAgain: Boolean) -> Unit
) {
    var dontAskAgain by remember(offer.versionCode) { mutableStateOf(false) }
    var downloading by remember(offer.versionCode) { mutableStateOf(false) }
    var failure by remember(offer.versionCode) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    AlertDialog(
        onDismissRequest = { if (!downloading) onDismiss(dontAskAgain) },
        title = { Text("发现新版本") },
        text = {
            Column {
                Text("GitHub 上有新的安装包（${offer.versionName}）。要现在下载并安装吗？")
                failure?.let {
                    Text(it, modifier = Modifier.padding(top = 8.dp))
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(
                        checked = dontAskAgain,
                        onCheckedChange = { if (!downloading) dontAskAgain = it },
                        enabled = !downloading
                    )
                    Text("不再提示")
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !downloading,
                onClick = {
                    downloading = true
                    failure = null
                    scope.launch {
                        val file = runCatching { checker.download(offer) }.getOrElse { error ->
                            downloading = false
                            failure = error.message ?: "下载失败"
                            return@launch
                        }
                        downloading = false
                        runCatching { checker.install(file) }.onFailure { error ->
                            failure = error.message ?: "无法打开安装"
                        }
                    }
                }
            ) {
                Text(if (downloading) "正在下载" else "下载并安装")
            }
        },
        dismissButton = {
            TextButton(
                enabled = !downloading,
                onClick = { onDismiss(dontAskAgain) }
            ) {
                Text("以后再说")
            }
        }
    )
}
