package com.shev.agent.model

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.shev.agent.device.MegaAgentBrowserBridge
import dev.shantoislam.agenticwebview.api.AgenticBrowserConfiguration
import dev.shantoislam.agenticwebview.api.NavigationPolicy
import dev.shantoislam.agenticwebview.api.NavigationRequest
import dev.shantoislam.agenticwebview.api.PrivilegedRequestPolicy
import dev.shantoislam.agenticwebview.webview.AgenticBrowserHost
import dev.shantoislam.agenticwebview.webview.BrowserHostDelegate
import kotlinx.coroutines.launch

@Composable
internal fun AgenticBrowserDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val configuration = remember {
        AgenticBrowserConfiguration(
            navigation = NavigationPolicy(
                allowedSchemes = setOf("https"),
                popupPolicy = PrivilegedRequestPolicy.DENY,
                dialogPolicy = PrivilegedRequestPolicy.DENY,
                downloadPolicy = PrivilegedRequestPolicy.DENY,
                permissionPolicy = PrivilegedRequestPolicy.DENY,
                fileChooserPolicy = PrivilegedRequestPolicy.DENY
            )
        ).requireValid()
    }
    val host = remember(context, configuration) {
        AgenticBrowserHost.create(
            context = context,
            configuration = configuration,
            delegate = BrowserHostDelegate.DenyAll
        )
    }
    var address by remember { mutableStateOf("https://") }
    val scope = rememberCoroutineScope()

    DisposableEffect(host, lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> host.onResume()
                Lifecycle.Event.ON_PAUSE -> host.onPause()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        MegaAgentBrowserBridge.attach(host.session)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            MegaAgentBrowserBridge.detach(host.session)
            host.close()
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
    ) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(
                modifier = Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(modifier = Modifier.fillMaxWidth()) {
                    Text("Браузер ИИ-агента", style = MaterialTheme.typography.titleLarge)
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = onDismiss) { Text("Закрыть") }
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = address,
                        onValueChange = { address = it },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        label = { Text("HTTPS-адрес") }
                    )
                    Button(onClick = {
                        val raw = address.trim()
                        val target = if (raw.startsWith("https://", ignoreCase = true)) raw else "https://$raw"
                        scope.launch { host.session.navigate(NavigationRequest(target)) }
                    }) { Text("Открыть") }
                }
                AndroidView(
                    factory = { host.view },
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    update = {}
                )
            }
        }
    }
}
