package com.music.bitchord.ui.screens

import com.music.bitchord.ui.icons.SfIcons
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import com.music.bitchord.ui.components.IosSwitch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.R
import com.music.bitchord.data.innertube.MusicGateFallback
import com.music.bitchord.data.innertube.ProxyConnectionTest
import com.music.bitchord.data.net.ProxyConfig
import com.music.bitchord.data.net.ProxyConfigError
import com.music.bitchord.data.net.ProxyHealth
import com.music.bitchord.data.net.ProxyHealthMonitor
import com.music.bitchord.data.net.ProxyMode
import com.music.bitchord.data.net.ProxyRoute
import com.music.bitchord.data.net.ProxyScope
import com.music.bitchord.data.net.ProxyValidation
import com.music.bitchord.data.net.YouTubeProxy
import com.music.bitchord.data.settings.AppSettings
import kotlinx.coroutines.launch

/**
 * Settings > Account & integrations > Network proxy.
 *
 * The proxy exists for one network: Korea, where music.youtube.com answers
 * without Premium while the rest of YouTube still works. The scope switch is
 * therefore part of the feature rather than a detail — music-only keeps the
 * phone's own connection for pages and media, and "all YouTube" is for when
 * the whole origin, stream downloads included, has to leave from somewhere
 * else.
 *
 * Credentials are never shown back from storage: the password field starts
 * with the saved value only because the settings screen already mirrors the
 * encrypted store in memory; it is never logged or displayed outside the
 * edit dialog.
 */
@Composable
internal fun ProxySettingsSection() {
    val mode by AppSettings.proxyMode.collectAsStateWithLifecycle()
    val host by AppSettings.proxyHost.collectAsStateWithLifecycle()
    val port by AppSettings.proxyPort.collectAsStateWithLifecycle()
    val backupHost by AppSettings.proxyBackupHost.collectAsStateWithLifecycle()
    val backupPort by AppSettings.proxyBackupPort.collectAsStateWithLifecycle()
    val activeRoute by YouTubeProxy.activeRoute.collectAsStateWithLifecycle()
    val username by AppSettings.proxyUsername.collectAsStateWithLifecycle()
    val password by AppSettings.proxyPassword.collectAsStateWithLifecycle()
    val proxyScope by AppSettings.proxyScope.collectAsStateWithLifecycle()
    val gateActive by MusicGateFallback.active.collectAsStateWithLifecycle()
    val proxyHealth by ProxyHealthMonitor.state.collectAsStateWithLifecycle()

    var editing by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<ProxyConnectionTest.Result?>(null) }
    var testRevision by remember { mutableStateOf(0) }
    val coroutineScope = rememberCoroutineScope()

    // A result belongs to the route it was measured on. The saved dialog
    // already clears it on save; this also covers the scope switch and any
    // other publication of a new configuration. The revision makes an
    // in-flight test's late answer land only if the route did not change.
    LaunchedEffect(mode, host, port, backupHost, backupPort, username, password, proxyScope) {
        testRevision++
        testResult = null
    }

    val result = testResult
    val testSubtitle = when {
        testing -> stringResource(R.string.proxy_testing)
        result is ProxyConnectionTest.Result.Ok ->
            stringResource(R.string.proxy_test_ok_shelves, result.shelves)
        result is ProxyConnectionTest.Result.Gated -> stringResource(R.string.proxy_test_gated)
        result is ProxyConnectionTest.Result.Failed ->
            result.message?.let { stringResource(R.string.proxy_test_failed, it) }
                ?: stringResource(R.string.proxy_test_no_content)
        else -> stringResource(R.string.proxy_connection_test_subtitle)
    }
    val runTest = {
        if (!testing) {
            testing = true
            testResult = null
            val revision = ++testRevision
            coroutineScope.launch {
                val outcome = ProxyConnectionTest.run()
                if (revision == testRevision) testResult = outcome
                testing = false
            }
        }
    }

    SettingsGroup(
        header = stringResource(R.string.network_proxy),
        footer = stringResource(R.string.network_proxy_footer),
    ) {
        SettingsRow(
            icon = SfIcons.Language,
            title = stringResource(R.string.proxy_type),
            subtitle = stringResource(mode.labelRes()),
            onClick = { editing = true },
        )
        RowDivider()
        SettingsRow(
            icon = SfIcons.Downloaded,
            title = stringResource(R.string.proxy_gate_state),
            subtitle = stringResource(
                if (gateActive) R.string.proxy_gate_fallback else R.string.proxy_gate_direct,
            ),
        )
        if (proxyHealth == ProxyHealth.UNREACHABLE) {
            Text(
                text = stringResource(R.string.proxy_health_unreachable),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
            )
        }

        if (mode != ProxyMode.OFF) {
            RowDivider()
            SettingsRow(
                icon = SfIcons.Dns,
                title = stringResource(R.string.proxy_server),
                subtitle = if (host.isBlank()) {
                    stringResource(R.string.proxy_server_not_set)
                } else {
                    "$host:$port"
                },
                onClick = { editing = true },
            )
            RowDivider()
            SettingsRow(
                icon = SfIcons.Dns,
                title = stringResource(R.string.proxy_active_server),
                subtitle = when {
                    activeRoute == ProxyRoute.BACKUP && backupHost.isNotBlank() ->
                        stringResource(R.string.proxy_active_backup, "$backupHost:$backupPort")
                    host.isBlank() -> stringResource(R.string.proxy_server_not_set)
                    else -> stringResource(R.string.proxy_active_primary, "$host:$port")
                },
            )
            RowDivider()
            SettingsRow(
                icon = SfIcons.Dns,
                title = stringResource(R.string.proxy_backup_server),
                subtitle = if (backupHost.isBlank()) {
                    stringResource(R.string.proxy_backup_not_set)
                } else {
                    "$backupHost:$backupPort"
                },
                onClick = { editing = true },
            )
            RowDivider()
            SettingsRow(
                icon = SfIcons.Language,
                title = stringResource(
                    if (proxyScope == ProxyScope.ALL_YOUTUBE) {
                        R.string.proxy_scope_all
                    } else {
                        R.string.proxy_scope_music
                    },
                ),
                subtitle = stringResource(
                    if (proxyScope == ProxyScope.ALL_YOUTUBE) {
                        R.string.proxy_scope_all_subtitle
                    } else {
                        R.string.proxy_scope_music_subtitle
                    },
                ),
                trailing = {
                    IosSwitch(
                        checked = proxyScope == ProxyScope.ALL_YOUTUBE,
                        onCheckedChange = { checked ->
                            AppSettings.setProxyScope(
                                if (checked) ProxyScope.ALL_YOUTUBE else ProxyScope.MUSIC_ONLY,
                            )
                        },
                        colors = SwitchDefaults.colors(
                            checkedTrackColor = MaterialTheme.colorScheme.primary,
                            checkedBorderColor = MaterialTheme.colorScheme.primary,
                        ),
                    )
                },
            )
            RowDivider()
            SettingsRow(
                icon = SfIcons.Downloaded,
                title = stringResource(R.string.proxy_connection_test),
                subtitle = testSubtitle,
                enabled = !testing && host.isNotBlank(),
                trailing = {
                    TextButton(
                        onClick = runTest,
                        enabled = !testing && host.isNotBlank(),
                    ) {
                        Text(stringResource(R.string.proxy_test_action))
                    }
                },
            )
        }
    }

    if (editing) {
        ProxyConfigDialog(
            initial = ProxyConfig(
                mode = mode,
                host = host,
                port = port,
                backupHost = backupHost,
                backupPort = backupPort,
                username = username,
                password = password,
                scope = proxyScope,
            ),
            onDismiss = { editing = false },
            onSave = { config ->
                AppSettings.setProxyConfig(config)
                testResult = null
                editing = false
            },
        )
    }
}

@Composable
private fun ProxyConfigDialog(
    initial: ProxyConfig,
    onDismiss: () -> Unit,
    onSave: (ProxyConfig) -> Unit,
) {
    var mode by remember { mutableStateOf(initial.mode) }
    var host by remember { mutableStateOf(initial.host) }
    var port by remember { mutableStateOf(initial.port.takeIf { it > 0 }?.toString().orEmpty()) }
    var backupHost by remember { mutableStateOf(initial.backupHost) }
    var backupPort by remember {
        mutableStateOf(initial.backupPort.takeIf { it > 0 }?.toString().orEmpty())
    }
    var username by remember { mutableStateOf(initial.username) }
    var password by remember { mutableStateOf(initial.password) }

    val candidate = ProxyConfig(
        mode = mode,
        host = host,
        port = port.trim().toIntOrNull() ?: 0,
        backupHost = backupHost,
        backupPort = backupPort.trim().toIntOrNull() ?: 0,
        username = username,
        password = password,
        scope = initial.scope,
    )
    // The optional backup is validated with the same rules, and an invalid
    // one is refused here rather than silently saved as "no backup".
    val primaryError = ProxyValidation.validate(candidate)
    val backupError = ProxyValidation.validateBackup(candidate)
    val error = primaryError ?: backupError

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.network_proxy)) },
        text = {
            Column {
                Text(
                    text = stringResource(R.string.proxy_type),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(4.dp))
                ProxyMode.entries.forEach { entry ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { mode = entry }
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = mode == entry,
                            onClick = { mode = entry },
                        )
                        Text(stringResource(entry.labelRes()))
                    }
                }

                if (mode != ProxyMode.OFF) {
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = host,
                        onValueChange = { host = it },
                        label = { Text(stringResource(R.string.proxy_host)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = port,
                        onValueChange = { port = it.filter(Char::isDigit) },
                        label = { Text(stringResource(R.string.proxy_port)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = username,
                        onValueChange = { username = it },
                        label = { Text(stringResource(R.string.proxy_username)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it },
                        label = { Text(stringResource(R.string.proxy_password)) },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    // Backup server: same transport, scope and credentials as
                    // the primary; only the address differs.
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = backupHost,
                        onValueChange = { backupHost = it },
                        label = { Text(stringResource(R.string.proxy_backup_host)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = backupPort,
                        onValueChange = { backupPort = it.filter(Char::isDigit) },
                        label = { Text(stringResource(R.string.proxy_backup_port)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (error != null) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = stringResource(error.messageRes()),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onSave(candidate) },
                enabled = error == null,
            ) {
                Text(stringResource(R.string.save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}

private fun ProxyMode.labelRes(): Int = when (this) {
    ProxyMode.OFF -> R.string.proxy_off
    ProxyMode.HTTP -> R.string.proxy_http
    ProxyMode.SOCKS5 -> R.string.proxy_socks5
}

private fun ProxyConfigError.messageRes(): Int = when (this) {
    ProxyConfigError.HOST_MISSING -> R.string.proxy_error_host_missing
    ProxyConfigError.HOST_INVALID -> R.string.proxy_error_host_invalid
    ProxyConfigError.PORT_INVALID -> R.string.proxy_error_port_invalid
}
