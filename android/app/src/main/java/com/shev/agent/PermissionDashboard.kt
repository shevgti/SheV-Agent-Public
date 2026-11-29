package com.shev.agent

import android.Manifest
import android.app.AppOpsManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.weight
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

private data class DevicePermissionRow(
    val title: String,
    val granted: Boolean,
    val description: String,
    val action: () -> Unit
)

/**
 * Shows live Android permission state and opens the exact system page for each
 * special access. Android remains the authority: this screen never grants access
 * itself and refreshes the status when the user returns from system Settings.
 */
@Composable
internal fun PermissionDashboard() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var refreshKey by remember { mutableIntStateOf(0) }
    val runtimePermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { refreshKey++ }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refreshKey++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val rows = remember(context, refreshKey) {
        buildPermissionRows(context) { permission ->
            pendingRuntimePermission = permission
            runtimePermissionLauncher.launch(permission)
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            "Здесь видно, какие доступы Android уже выдал MegaAgent. Для специальных доступов Android откроет системную страницу подтверждения.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        rows.forEach { row ->
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(Modifier.weight(1f).padding(end = 10.dp)) {
                    Text(row.title, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        (if (row.granted) "Разрешено" else "Не разрешено") + " · " + row.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (row.granted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                    )
                }
                Button(onClick = row.action) {
                    Text(if (row.granted) "Настроить" else "Разрешить")
                }
            }
        }
        Text(
            "Некоторые функции доступны только на определённых версиях Android или оболочках производителей. MegaAgent не может выдать их самостоятельно и не обходит системное подтверждение.",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

private fun buildPermissionRows(
    context: Context,
    requestRuntimePermission: (String) -> Unit
): List<DevicePermissionRow> {
    fun runtimeGranted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    fun open(action: String, data: Uri? = null) {
        val intent = Intent(action).apply {
            if (data != null) setData(data)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
            .onFailure {
                context.startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:${context.packageName}"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
    }

    val packageUri = Uri.parse("package:${context.packageName}")
    val rows = mutableListOf<DevicePermissionRow>()

    rows += DevicePermissionRow(
        "Микрофон",
        runtimeGranted(Manifest.permission.RECORD_AUDIO),
        "голосовой ввод",
        { requestRuntimePermission(Manifest.permission.RECORD_AUDIO) }
    )

    if (Build.VERSION.SDK_INT >= 33) {
        rows += DevicePermissionRow(
            "Уведомления",
            runtimeGranted(Manifest.permission.POST_NOTIFICATIONS),
            "уведомления MegaAgent",
            { requestRuntimePermission(Manifest.permission.POST_NOTIFICATIONS) }
        )
    } else {
        rows += DevicePermissionRow(
            "Уведомления",
            true,
            "отдельное runtime-разрешение не требуется на этой версии Android",
            { open(Settings.ACTION_APP_NOTIFICATION_SETTINGS, packageUri) }
        )
    }

    if (Build.VERSION.SDK_INT >= 23) {
        rows += DevicePermissionRow(
            "Отображение поверх окон",
            Settings.canDrawOverlays(context),
            "плавающие окна и виджеты",
            { open(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, packageUri) }
        )
        rows += DevicePermissionRow(
            "Изменение системных настроек",
            Settings.System.canWrite(context),
            "только функции, которым это требуется",
            { open(Settings.ACTION_MANAGE_WRITE_SETTINGS, packageUri) }
        )
    }

    if (Build.VERSION.SDK_INT >= 30) {
        rows += DevicePermissionRow(
            "Доступ ко всем файлам",
            Environment.isExternalStorageManager(),
            "управление файлами в пределах политики Android",
            { open(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, packageUri) }
        )
    }

    if (Build.VERSION.SDK_INT >= 26) {
        rows += DevicePermissionRow(
            "Установка неизвестных приложений",
            context.packageManager.canRequestPackageInstalls(),
            "установка обновлений APK после подтверждения Android",
            { open(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, packageUri) }
        )
    }

    val accessibilityComponent = ComponentName(
        context,
        "com.shev.agent.device.MegaAgentAccessibilityService"
    ).flattenToString()
    val enabledServices = Settings.Secure.getString(
        context.contentResolver,
        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
    ).orEmpty()
    val accessibilityEnabled = enabledServices.split(':').any {
        it.equals(accessibilityComponent, ignoreCase = true)
    }
    rows += DevicePermissionRow(
        "Специальные возможности",
        accessibilityEnabled,
        "управление интерфейсом только по команде пользователя",
        { open(Settings.ACTION_ACCESSIBILITY_SETTINGS) }
    )

    val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    val ignoresBatteryOptimizations = if (Build.VERSION.SDK_INT >= 23) {
        powerManager.isIgnoringBatteryOptimizations(context.packageName)
    } else true
    rows += DevicePermissionRow(
        "Исключение из оптимизации батареи",
        ignoresBatteryOptimizations,
        "может помочь длительной работе в фоне",
        { open(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS) }
    )

    val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
    @Suppress("DEPRECATION")
    val usageMode = appOps.checkOpNoThrow(
        AppOpsManager.OPSTR_GET_USAGE_STATS,
        android.os.Process.myUid(),
        context.packageName
    )
    val usageGranted = usageMode == AppOpsManager.MODE_ALLOWED
    rows += DevicePermissionRow(
        "Доступ к статистике использования",
        usageGranted,
        "необязательный доступ для функций анализа использования",
        { open(Settings.ACTION_USAGE_ACCESS_SETTINGS) }
    )

    return rows
}
