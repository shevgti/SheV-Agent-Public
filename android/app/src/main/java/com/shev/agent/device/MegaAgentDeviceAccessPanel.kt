package com.shev.agent.device

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.accessibilityservice.AccessibilityServiceInfo
import android.view.accessibility.AccessibilityManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat

/**
 * Explicit permission dashboard. Android special permissions always require
 * the device owner to confirm them in system Settings.
 */
@Composable
fun MegaAgentDeviceAccessPanel() {
    val context = LocalContext.current
    var refresh by remember { mutableStateOf(0) }
    val prefs = remember(context) { context.getSharedPreferences("megaagent_device_bridge", Context.MODE_PRIVATE) }
    var workspace by remember { mutableStateOf(prefs.getString("workspace_tree_uri", null)) }

    val runtimePermissions = remember {
        buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33) {
                add(Manifest.permission.READ_MEDIA_IMAGES)
                add(Manifest.permission.READ_MEDIA_VIDEO)
                add(Manifest.permission.READ_MEDIA_AUDIO)
                if (Build.VERSION.SDK_INT >= 34) add(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
                add(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        }
    }
    val runtimeLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { refresh++ }
    val treePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            runCatching { context.contentResolver.takePersistableUriPermission(uri, flags) }
            prefs.edit().putString("workspace_tree_uri", uri.toString()).apply()
            workspace = uri.toString()
            refresh++
        }
    }

    fun granted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == android.content.pm.PackageManager.PERMISSION_GRANTED

    fun accessibilityEnabled(): Boolean {
        val manager = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        return manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            .any { it.resolveInfo.serviceInfo.packageName == context.packageName &&
                it.resolveInfo.serviceInfo.name == "com.shev.agent.device.MegaAgentAccessibilityService" }
    }

    fun openSettings(action: String, fallback: String? = null) {
        runCatching { context.startActivity(Intent(action).apply {
            data = Uri.parse("package:" + context.packageName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }) }.onFailure {
            if (fallback != null) runCatching { context.startActivity(Intent(fallback).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }
    }

    LaunchedEffect(refresh) { workspace = prefs.getString("workspace_tree_uri", null) }

    val allFiles = Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager()
    val accessibility = accessibilityEnabled()
    val media = if (Build.VERSION.SDK_INT >= 33) {
        granted(Manifest.permission.READ_MEDIA_IMAGES) ||
            granted(Manifest.permission.READ_MEDIA_VIDEO) ||
            granted(Manifest.permission.READ_MEDIA_AUDIO) ||
            (Build.VERSION.SDK_INT >= 34 && granted(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED))
    } else granted(Manifest.permission.READ_EXTERNAL_STORAGE)
    val mic = granted(Manifest.permission.RECORD_AUDIO)
    val notifications = Build.VERSION.SDK_INT < 33 || granted(Manifest.permission.POST_NOTIFICATIONS)

    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Доступ MegaAgent к телефону", style = MaterialTheme.typography.titleLarge)
            Text("Статус проверяется по системным настройкам Android. Специальные разрешения включаются тобой на следующем экране.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            StatusLine("Микрофон", mic)
            StatusLine("Фото и видео / медиа", media)
            StatusLine("Все файлы", allFiles)
            StatusLine("Управление экраном (Accessibility)", accessibility)
            StatusLine("Рабочая папка", !workspace.isNullOrBlank())
            StatusLine("Уведомления", notifications)

            TextButton(onClick = { refresh++ }, modifier = Modifier.fillMaxWidth()) { Text("Обновить статусы после возврата из настроек") }
            Button(onClick = { runtimeLauncher.launch(runtimePermissions.toTypedArray()) }, modifier = Modifier.fillMaxWidth()) {
                Text("Запросить обычные разрешения")
            }
            Button(onClick = {
                if (Build.VERSION.SDK_INT >= 30) openSettings(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
            }, enabled = Build.VERSION.SDK_INT >= 30 && !allFiles, modifier = Modifier.fillMaxWidth()) {
                Text(if (allFiles) "Доступ ко всем файлам включён" else "Разрешить доступ ко всем файлам")
            }
            Button(onClick = {
                runCatching { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }, modifier = Modifier.fillMaxWidth()) {
                Text(if (accessibility) "Настроить специальные возможности" else "Включить управление телефоном")
            }
            Button(onClick = { treePicker.launch(workspace?.let(Uri::parse)) }, modifier = Modifier.fillMaxWidth()) {
                Text(if (workspace.isNullOrBlank()) "Выбрать папку для файлов" else "Изменить рабочую папку")
            }
            TextButton(onClick = {
                runCatching { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + context.packageName)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }, modifier = Modifier.fillMaxWidth()) { Text("Открыть все настройки приложения") }
            Text("Ограничения Android: доступ к личным данным других приложений, SMS, звонкам и системным защищённым функциям нельзя выдать обычному приложению. Для операций удаления и изменения чужих медиа Android может отдельно спросить подтверждение.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun StatusLine(label: String, enabled: Boolean) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.bodyMedium)
        Text(if (enabled) "Включено" else "Не включено",
            color = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodyMedium)
    }
}
