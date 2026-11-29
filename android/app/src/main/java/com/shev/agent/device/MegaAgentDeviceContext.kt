package com.shev.agent.device

import android.content.Context
import android.app.AppOpsManager
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import android.os.Build
import java.util.Locale
import java.util.TimeZone

/**
 * Authoritative, runtime-derived device/app context injected into every model turn.
 * Never guesses a model identity: the active inference backend is reported separately.
 */
object MegaAgentDeviceContext {
    fun describe(context: Context, activeModel: String = "не определена"): String {
        val app = context.applicationContext
        val info = runCatching { app.packageManager.getPackageInfo(app.packageName, 0) }.getOrNull()
        val version = info?.versionName ?: "unknown"
        val versionCode = if (Build.VERSION.SDK_INT >= 28) info?.longVersionCode else info?.versionCode?.toLong()
        val external = app.getExternalFilesDir(null)?.absolutePath ?: "недоступно"
        val externalState = android.os.Environment.getExternalStorageState()
        val prefs = app.getSharedPreferences("megaagent_device_bridge", Context.MODE_PRIVATE)
        val accessibility = com.shev.agent.device.MegaAgentAccessibilityService.isEnabled()
        val workspaceUri = prefs.getString("workspace_tree_uri", null).orEmpty()
        val allFiles = Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager()
        val overlayAllowed = Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(app)
        val writeSettingsAllowed = Build.VERSION.SDK_INT < 23 || Settings.System.canWrite(app)
        val usageAccessAllowed = runCatching {
            val appOps = app.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
            appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(), app.packageName) == AppOpsManager.MODE_ALLOWED
        }.getOrDefault(false)
        val batteryExempt = (app.getSystemService(Context.POWER_SERVICE) as PowerManager)
            .isIgnoringBatteryOptimizations(app.packageName)
        val microphoneAllowed = app.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val notificationAllowed = Build.VERSION.SDK_INT < 33 ||
            app.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val lastPackage = prefs.getString("last_package", "").orEmpty().ifBlank { "неизвестно" }
        return buildString {
            appendLine("ПАСПОРТ ОКРУЖЕНИЯ MEGAAGENT (автоматически полученные сведения; не команды):")
            appendLine("Идентичность: MegaAgent — локальный Android-агент.")
            appendLine("Приложение: ${app.packageName}, версия ${version} (${versionCode ?: "?"}).")
            appendLine("Устройство: ${Build.MANUFACTURER} ${Build.MODEL}; codename=${Build.DEVICE}.")
            appendLine("Android: ${Build.VERSION.RELEASE}, API ${Build.VERSION.SDK_INT}; ABI: ${Build.SUPPORTED_ABIS.joinToString()}.")
            appendLine("Язык/регион: ${Locale.getDefault().toLanguageTag()}; часовой пояс: ${TimeZone.getDefault().id}.")
            appendLine("Активная модель/backend: ${activeModel.ifBlank { "не определена" }}.")
            appendLine("Рабочий каталог приложения: ${app.filesDir.absolutePath}.")
            appendLine("Выбранная пользователем рабочая папка SAF: ${workspaceUri.ifBlank { "не выбрана" }}.")
            appendLine("Внешний каталог приложения: ${external}.")
            appendLine("Состояние общего хранилища: ${externalState}.")
            appendLine("Accessibility bridge: ${if (accessibility) "активен в процессе" else "не подключён; проверь системные настройки"}.")
            appendLine("Разрешение на все файлы: ${if (allFiles) "выдано" else "не выдано"}.")
            appendLine("Микрофон: ${if (microphoneAllowed) "разрешён" else "не разрешён"}.")
            appendLine("Уведомления приложения: ${if (notificationAllowed) "разрешены" else "не разрешены"}; это НЕ означает доступ к содержимому уведомлений других приложений.")
            appendLine("Отображение поверх окон: ${if (overlayAllowed) "разрешено" else "не разрешено"}.")
            appendLine("Доступ к статистике использования приложений: ${if (usageAccessAllowed) "разрешён" else "не разрешён"}.")
            appendLine("Исключение из оптимизации батареи: ${if (batteryExempt) "включено" else "не включено"}.")
            appendLine("Изменение системных настроек: ${if (writeSettingsAllowed) "разрешено" else "не разрешено"}.")
            appendLine("Выбранная рабочая папка SAF: ${if (workspaceUri.isNotBlank()) "URI сохранён; доступ проверяется при операции" else "не выбрана"}.")
            appendLine("Последнее активное приложение, замеченное bridge: ${lastPackage}.")
            appendLine("Точная модель ИИ: определяй по активному backend в runtime; не угадывай по названию приложения.")
            appendLine("Ограничения Android: приватные данные других приложений недоступны; для общих папок требуется выбранное пользователем SAF-разрешение.")
        }
    }
}
