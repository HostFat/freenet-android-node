package org.freenet.androidnode

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun RecentLogsPanel(
    modifier: Modifier = Modifier,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val panelScope = rememberCoroutineScope()
    var selectedSource by remember { mutableStateOf(LogSource.Node) }
    var filterQuery by remember { mutableStateOf("") }
    var logs by remember { mutableStateOf("Collecting logs…") }
    var logsExportMessage by remember { mutableStateOf<String?>(null) }
    val exportLogs = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain"),
    ) { uri ->
        if (uri != null) {
            val source = selectedSource
            val query = filterQuery
            panelScope.launch {
                logsExportMessage = withContext(Dispatchers.IO) {
                    val content = NodeLogFiles.buildExportText(context, source, query)
                    writeTextToUri(context, uri, content)
                }
            }
        }
    }

    LaunchedEffect(lifecycleOwner, selectedSource, filterQuery) {
        if (filterQuery.isNotBlank()) {
            delay(250)
        }
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                val updated = withContext(Dispatchers.IO) {
                    NodeLogFiles.readSource(context, selectedSource, filterQuery)
                }
                if (updated != logs) {
                    logs = updated
                }
                delay(if (filterQuery.isBlank()) 3_000 else 5_000)
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                onClick = { copyToClipboard(context, logs) },
                modifier = Modifier.weight(1f),
            ) {
                Text(
                    stringResource(R.string.copy_all_logs),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            OutlinedButton(
                onClick = { exportLogs.launch("freenet-node-logs.txt") },
                modifier = Modifier.weight(1f),
            ) {
                Text(
                    stringResource(R.string.export_logs),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            OutlinedButton(onClick = onClose) {
                Text(stringResource(R.string.config_close))
            }
        }
        val sources = LogSource.entries
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            sources.forEachIndexed { index, source ->
                SegmentedButton(
                    selected = selectedSource == source,
                    onClick = { selectedSource = source },
                    shape = SegmentedButtonDefaults.itemShape(index = index, count = sources.size),
                    label = {
                        Text(
                            stringResource(
                                when (source) {
                                    LogSource.Node -> R.string.logs_tab_node
                                    LogSource.Errors -> R.string.logs_tab_errors
                                    LogSource.Launcher -> R.string.logs_tab_launcher
                                },
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                )
            }
        }
        OutlinedTextField(
            value = filterQuery,
            onValueChange = { filterQuery = it },
            singleLine = true,
            placeholder = {
                Text(
                    stringResource(R.string.logs_filter_placeholder),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            trailingIcon = if (filterQuery.isNotEmpty()) {
                {
                    TextButton(onClick = { filterQuery = "" }) {
                        Text(stringResource(R.string.logs_filter_clear))
                    }
                }
            } else {
                null
            },
            modifier = Modifier.fillMaxWidth(),
        )
        logsExportMessage?.let { message ->
            Text(message, style = MaterialTheme.typography.bodySmall)
        }
        ScrollableMonospaceBox(
            text = logs,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        )
    }
}

@Composable
internal fun DiagnosticsPanel(
    modifier: Modifier = Modifier,
    showHeader: Boolean = true,
    onClose: () -> Unit,
    onShowLogs: () -> Unit,
    onIdentityRestored: () -> Unit,
    onEditConfig: () -> Unit,
    onOpenExternal: () -> Unit,
    policies: NodePolicyState,
    udpPortInUse: Boolean,
    notifyUdpBusy: Boolean,
    onNotifyUdpBusy: (Boolean) -> Unit,
    minConnections: Int,
    maxConnections: Int,
    onSaveConnectionLimits: (Int, Int) -> Unit,
    notifyConnected: Boolean,
    notifyStopped: Boolean,
    onNotifyConnected: (Boolean) -> Unit,
    onNotifyStopped: (Boolean) -> Unit,
    includePrereleases: Boolean,
    onIncludePrereleases: (Boolean) -> Unit,
    onSaveUdpPortSettings: (UdpPortMode, Int) -> Unit,
    onUseSavedUdp: () -> Unit,
    onUseRandomUdp: () -> Unit,
    onReset: () -> Unit,
    resetMessage: String?,
    canRestoreBackup: Boolean,
    autoRestartOnCrash: Boolean,
    onAutoRestartOnCrash: (Boolean) -> Unit,
    verboseCoreLogs: Boolean,
    onVerboseCoreLogs: (Boolean) -> Unit,
    restoreMessage: String?,
    onRestoreBackup: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val panelScope = rememberCoroutineScope()
    var snapshot by remember { mutableStateOf("Collecting diagnostics…") }
    var storage by remember { mutableStateOf<StorageBreakdown?>(null) }
    var identityMessage by remember { mutableStateOf<String?>(null) }
    var pendingExportUri by remember { mutableStateOf<Uri?>(null) }
    var pendingImportUri by remember { mutableStateOf<Uri?>(null) }
    var passphraseInput by remember { mutableStateOf("") }

    val exportIdentity = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri ->
        if (uri != null) {
            passphraseInput = ""
            pendingExportUri = uri
        }
    }
    val importIdentity = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            panelScope.launch {
                val encrypted = withContext(Dispatchers.IO) {
                    IdentityBackup.isEncryptedBackup(context, uri)
                }
                if (encrypted) {
                    passphraseInput = ""
                    pendingImportUri = uri
                } else {
                    val message = withContext(Dispatchers.IO) {
                        IdentityBackup.importFrom(context, uri)
                    }
                    identityMessage = message
                    if (identityRestoreSucceeded(message)) {
                        onIdentityRestored()
                    }
                }
            }
        }
    }
    var showReportDialog by remember { mutableStateOf(false) }
    var reportComment by remember { mutableStateOf("") }
    var reportSending by remember { mutableStateOf(false) }
    var reportCode by remember { mutableStateOf<String?>(null) }
    var reportError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                snapshot = withContext(Dispatchers.IO) { diagnosticSnapshot() }
                delay(2_000)
            }
        }
    }

    LaunchedEffect(resetMessage) {
        storage = withContext(Dispatchers.IO) { NodeStorageStats.measure(context) }
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (showHeader) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedButton(onClick = onClose) {
                    Text("← " + stringResource(R.string.drawer_back))
                }
                Text(
                    stringResource(R.string.for_nerds_title),
                    style = MaterialTheme.typography.titleLarge,
                )
            }
            HorizontalDivider()
        }
        Text(
            stringResource(R.string.config_toml_heading),
            style = MaterialTheme.typography.bodySmall,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(
                onClick = onEditConfig,
                modifier = Modifier.weight(1f),
            ) {
                Text(stringResource(R.string.edit_config_short))
            }
            OutlinedButton(
                onClick = onOpenExternal,
                modifier = Modifier.weight(1f),
            ) {
                Text(
                    stringResource(R.string.open_config_editor_short),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Text(
            stringResource(R.string.config_open_hint),
            style = MaterialTheme.typography.bodySmall,
        )
        Text(
            stringResource(R.string.identity_heading),
            style = MaterialTheme.typography.bodySmall,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(
                onClick = { exportIdentity.launch("freenet-identity-backup.zip") },
                modifier = Modifier.weight(1f),
            ) {
                Text(stringResource(R.string.backup_identity_short))
            }
            OutlinedButton(
                onClick = { importIdentity.launch(arrayOf("application/zip", "*/*")) },
                modifier = Modifier.weight(1f),
            ) {
                Text(stringResource(R.string.restore_identity_short))
            }
        }
        Text(
            stringResource(R.string.identity_backup_hint),
            style = MaterialTheme.typography.bodySmall,
        )
        identityMessage?.let { message ->
            Text(message, style = MaterialTheme.typography.bodySmall)
        }
        OutlinedButton(
            onClick = onShowLogs,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.recent_logs))
        }
        SettingsCheckbox(
            checked = verboseCoreLogs,
            label = stringResource(R.string.verbose_core_logs_label),
            onCheckedChange = onVerboseCoreLogs,
        )
        Text(
            stringResource(R.string.verbose_core_logs_hint),
            style = MaterialTheme.typography.bodySmall,
        )
        OutlinedButton(
            onClick = {
                reportComment = presetServiceReportComment(appVersionName(context))
                reportCode = null
                reportError = null
                reportSending = false
                showReportDialog = true
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.send_service_report))
        }
        if (showReportDialog) {
            AlertDialog(
                onDismissRequest = {
                    if (!reportSending) showReportDialog = false
                },
                title = { Text(stringResource(R.string.send_service_report_title)) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            stringResource(R.string.send_service_report_warning),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        val code = reportCode
                        if (code != null) {
                            Text(stringResource(R.string.send_service_report_code, code))
                        } else {
                            OutlinedTextField(
                                value = reportComment,
                                onValueChange = { reportComment = it },
                                enabled = !reportSending,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(160.dp),
                            )
                            reportError?.let { error ->
                                Text(
                                    stringResource(R.string.send_service_report_failed, error),
                                    color = MaterialTheme.colorScheme.error,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                            if (reportSending) {
                                Text(
                                    stringResource(R.string.send_service_report_sending),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                    }
                },
                confirmButton = {
                    val code = reportCode
                    if (code != null) {
                        TextButton(onClick = { copyToClipboard(context, code) }) {
                            Text(stringResource(R.string.copy_report_code))
                        }
                    } else {
                        TextButton(
                            enabled = !reportSending,
                            onClick = {
                                reportSending = true
                                reportError = null
                                val comment = reportComment
                                panelScope.launch {
                                    val result = withContext(Dispatchers.IO) {
                                        ServiceReport.upload(context, comment)
                                    }
                                    reportSending = false
                                    result.fold(
                                        onSuccess = { reportCode = it },
                                        onFailure = { error ->
                                            reportError = error.message ?: error.toString()
                                        },
                                    )
                                }
                            },
                        ) {
                            Text(stringResource(R.string.send_service_report_send))
                        }
                    }
                },
                dismissButton = {
                    TextButton(
                        enabled = !reportSending,
                        onClick = { showReportDialog = false },
                    ) {
                        Text(stringResource(R.string.config_close))
                    }
                },
            )
        }
        HorizontalDivider()
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.diagnostics_json), style = MaterialTheme.typography.titleMedium)
            Button(onClick = { copyToClipboard(context, snapshot) }) {
                Text(stringResource(R.string.copy_json))
            }
        }
        ScrollableMonospaceBox(
            text = snapshot,
            modifier = Modifier
                .fillMaxWidth()
                .height(320.dp),
        )
        HorizontalDivider()
        UdpPortSettings(
            policies = policies,
            udpPortInUse = udpPortInUse,
            notifyUdpBusy = notifyUdpBusy,
            onNotifyUdpBusy = onNotifyUdpBusy,
            onSave = onSaveUdpPortSettings,
            onUseSaved = onUseSavedUdp,
            onUseRandom = onUseRandomUdp,
        )
        HorizontalDivider()
        ConnectionLimitsSettings(
            min = minConnections,
            max = maxConnections,
            onSave = onSaveConnectionLimits,
        )
        HorizontalDivider()
        Text(
            stringResource(R.string.event_notifications),
            style = MaterialTheme.typography.titleMedium,
        )
        Text(
            stringResource(R.string.event_notifications_hint),
            style = MaterialTheme.typography.bodySmall,
        )
        SettingsCheckbox(
            checked = notifyConnected,
            label = stringResource(R.string.notify_connected),
            onCheckedChange = onNotifyConnected,
        )
        SettingsCheckbox(
            checked = notifyStopped,
            label = stringResource(R.string.notify_stopped),
            onCheckedChange = onNotifyStopped,
        )
        HorizontalDivider()
        SettingsCheckbox(
            checked = includePrereleases,
            label = stringResource(R.string.include_prereleases),
            onCheckedChange = onIncludePrereleases,
        )
        Text(
            stringResource(R.string.include_prereleases_hint),
            style = MaterialTheme.typography.bodySmall,
        )
        HorizontalDivider()
        Text(
            stringResource(R.string.storage_heading),
            style = MaterialTheme.typography.titleMedium,
        )
        Text(
            stringResource(R.string.storage_hint),
            style = MaterialTheme.typography.bodySmall,
        )
        val measured = storage
        if (measured == null) {
            Text("Calculating disk usage…", style = MaterialTheme.typography.bodySmall)
        } else {
            Text(
                stringResource(R.string.storage_total, formatTrafficBytes(measured.totalBytes)),
                style = MaterialTheme.typography.labelLarge,
            )
            Text(
                stringResource(R.string.storage_db, formatTrafficBytes(measured.dbBytes)),
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                stringResource(R.string.storage_contracts, formatTrafficBytes(measured.contractsBytes)),
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                stringResource(R.string.storage_delegates, formatTrafficBytes(measured.delegatesBytes)),
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                stringResource(R.string.storage_secrets, formatTrafficBytes(measured.secretsBytes)),
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                stringResource(R.string.storage_logs, formatTrafficBytes(measured.logsBytes)),
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                stringResource(
                    R.string.storage_wasmtime,
                    formatTrafficBytes(measured.wasmtimeCacheBytes),
                ),
                style = MaterialTheme.typography.bodySmall,
            )
            if (measured.otherBytes > 0L) {
                Text(
                    stringResource(R.string.storage_other, formatTrafficBytes(measured.otherBytes)),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        HorizontalDivider()
        Text(
            stringResource(R.string.node_actions),
            style = MaterialTheme.typography.titleMedium,
        )
        SettingsCheckbox(
            checked = autoRestartOnCrash,
            label = stringResource(R.string.auto_restart_on_crash),
            onCheckedChange = onAutoRestartOnCrash,
        )
        Text(
            stringResource(R.string.auto_restart_on_crash_hint),
            style = MaterialTheme.typography.bodySmall,
        )
        OutlinedButton(
            enabled = NodeBackend.isAvailable() && canRestoreBackup,
            onClick = onRestoreBackup,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.restore_backup))
        }
        restoreMessage?.let { message ->
            Text(message, style = MaterialTheme.typography.bodySmall)
        }
        OutlinedButton(
            enabled = NodeBackend.isAvailable(),
            onClick = onReset,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.reset_node))
        }
        resetMessage?.let { message ->
            Text(message, style = MaterialTheme.typography.bodySmall)
        }
    }

    pendingExportUri?.let { uri ->
        AlertDialog(
            onDismissRequest = {
                pendingExportUri = null
                passphraseInput = ""
            },
            title = { Text(stringResource(R.string.identity_passphrase_export_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        stringResource(R.string.identity_passphrase_export_hint),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedTextField(
                        value = passphraseInput,
                        onValueChange = { passphraseInput = it },
                        label = { Text(stringResource(R.string.identity_passphrase_label)) },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val passphrase = passphraseInput
                        pendingExportUri = null
                        passphraseInput = ""
                        panelScope.launch {
                            identityMessage = withContext(Dispatchers.IO) {
                                IdentityBackup.export(context, uri, passphrase)
                            }
                        }
                    },
                ) {
                    Text(stringResource(R.string.identity_export_continue))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        pendingExportUri = null
                        passphraseInput = ""
                    },
                ) {
                    Text(stringResource(R.string.external_guide_cancel))
                }
            },
        )
    }

    pendingImportUri?.let { uri ->
        AlertDialog(
            onDismissRequest = {
                pendingImportUri = null
                passphraseInput = ""
            },
            title = { Text(stringResource(R.string.identity_passphrase_import_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        stringResource(R.string.identity_passphrase_import_hint),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedTextField(
                        value = passphraseInput,
                        onValueChange = { passphraseInput = it },
                        label = { Text(stringResource(R.string.identity_passphrase_required_label)) },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = passphraseInput.isNotEmpty(),
                    onClick = {
                        val passphrase = passphraseInput
                        pendingImportUri = null
                        passphraseInput = ""
                        panelScope.launch {
                            val message = withContext(Dispatchers.IO) {
                                IdentityBackup.importFrom(context, uri, passphrase)
                            }
                            identityMessage = message
                            if (identityRestoreSucceeded(message)) {
                                onIdentityRestored()
                            }
                        }
                    },
                ) {
                    Text(stringResource(R.string.identity_import_continue))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        pendingImportUri = null
                        passphraseInput = ""
                    },
                ) {
                    Text(stringResource(R.string.external_guide_cancel))
                }
            },
        )
    }
}

@Composable
private fun ScrollableMonospaceBox(
    text: String,
    modifier: Modifier = Modifier,
) {
    val scroll = rememberScrollState()
    val density = LocalDensity.current
    Surface(
        modifier = modifier,
        tonalElevation = 1.dp,
        shape = MaterialTheme.shapes.small,
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            SelectionContainer(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(end = 10.dp)
                    .verticalScroll(scroll)
                    .padding(8.dp),
            ) {
                Text(
                    text = text,
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            BoxWithConstraints(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .fillMaxHeight()
                    .width(8.dp)
                    .padding(vertical = 4.dp, horizontal = 2.dp),
            ) {
                val trackPx = with(density) { maxHeight.toPx() }
                val canScroll = scroll.maxValue > 0
                val visibleFraction = if (!canScroll) {
                    1f
                } else {
                    (scroll.viewportSize.toFloat() /
                        (scroll.viewportSize + scroll.maxValue).toFloat())
                        .coerceIn(0.12f, 1f)
                }
                val thumbPx = (trackPx * visibleFraction).coerceAtLeast(with(density) { 24.dp.toPx() })
                val yPx = if (!canScroll) {
                    0f
                } else {
                    scroll.value.toFloat() / scroll.maxValue.toFloat() * (trackPx - thumbPx)
                }
                Box(
                    modifier = Modifier
                        .fillMaxHeight()
                        .width(3.dp)
                        .align(Alignment.Center)
                        .background(
                            MaterialTheme.colorScheme.outlineVariant,
                            RoundedCornerShape(2.dp),
                        ),
                )
                Box(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .offset { IntOffset(0, yPx.toInt()) }
                        .width(3.dp)
                        .height(with(density) { thumbPx.toDp() })
                        .background(
                            MaterialTheme.colorScheme.outline,
                            RoundedCornerShape(2.dp),
                        ),
                )
            }
        }
    }
}
