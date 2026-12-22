package org.freenet.androidnode

import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

@Composable
internal fun DappAlertsPanel(
    modifier: Modifier = Modifier,
    nodeRunning: Boolean,
    onClose: () -> Unit,
    onRequestNotificationPermission: (() -> Unit) -> Unit,
) {
    val context = LocalContext.current
    val testTitle = stringResource(R.string.dapp_alerts_test_title)
    val testBody = stringResource(R.string.dapp_alerts_test_body)
    val testSentMsg = stringResource(R.string.dapp_alerts_test_sent)
    var settings by remember { mutableStateOf(DappAlertPrefs.load(context)) }
    var watcherStatus by remember { mutableStateOf(DappWatcherBridge.status()) }
    var editingRule by remember { mutableStateOf<DappAlertRule?>(null) }
    var showAddDialog by remember { mutableStateOf(false) }
    var feedbackMsg by remember { mutableStateOf<String?>(null) }

    val knownSites = remember { FreenetSites.load(context) }

    fun persistAndReload(next: DappAlertSettings) {
        settings = next
        DappAlertPrefs.save(context, next)
        if (nodeRunning) {
            NodeService.reloadDappAlerts(context)
        }
    }

    LaunchedEffect(nodeRunning, settings.masterEnabled, settings.rules.size) {
        while (true) {
            watcherStatus = DappWatcherBridge.status()
            delay(2_000L)
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(R.string.dapp_alerts_title),
                style = MaterialTheme.typography.titleMedium,
            )
            OutlinedButton(onClick = onClose) {
                Text(stringResource(R.string.close_dashboard))
            }
        }

        Text(
            stringResource(R.string.dapp_alerts_subtitle),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        // Master switch + live status
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            stringResource(R.string.dapp_alerts_master_label),
                            style = MaterialTheme.typography.titleSmall,
                        )
                        val statusLine = when {
                            !settings.masterEnabled -> stringResource(R.string.dapp_alerts_status_off)
                            !watcherStatus.available -> stringResource(R.string.dapp_alerts_status_no_lib)
                            !nodeRunning -> stringResource(R.string.dapp_alerts_status_node_stopped)
                            watcherStatus.connected -> stringResource(
                                R.string.dapp_alerts_status_connected,
                                watcherStatus.watchedCount,
                            )
                            watcherStatus.running -> stringResource(R.string.dapp_alerts_status_connecting)
                            else -> stringResource(R.string.dapp_alerts_status_idle)
                        }
                        Text(
                            statusLine,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = settings.masterEnabled,
                        onCheckedChange = { checked ->
                            if (checked) {
                                onRequestNotificationPermission {
                                    persistAndReload(settings.copy(masterEnabled = true))
                                }
                            } else {
                                persistAndReload(settings.copy(masterEnabled = false))
                            }
                        },
                    )
                }
                watcherStatus.lastError?.let { err ->
                    Text(
                        err,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = {
                            onRequestNotificationPermission {
                                val mgr = NodeNotificationManager(context)
                                mgr.ensureChannel()
                                mgr.notifyDappAlert(
                                    alertId = NodeNotificationManager.DAPP_ALERT_TEST_ID,
                                    title = testTitle,
                                    text = testBody,
                                    openUrl = null,
                                    urgent = true,
                                )
                                feedbackMsg = testSentMsg
                            }
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(stringResource(R.string.dapp_alerts_test_btn))
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        OutlinedButton(
                            onClick = {
                                val intent = Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).apply {
                                    putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                                    putExtra(
                                        Settings.EXTRA_CHANNEL_ID,
                                        NodeNotificationManager.DAPP_ALERT_CHANNEL_ID,
                                    )
                                }
                                runCatching { context.startActivity(intent) }
                            },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(stringResource(R.string.dapp_alerts_sound_settings))
                        }
                    }
                }
            }
        }

        feedbackMsg?.let { msg ->
            Text(
                msg,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }

        Button(
            onClick = {
                editingRule = null
                showAddDialog = true
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.dapp_alerts_add_rule))
        }

        if (settings.rules.isEmpty()) {
            Text(
                stringResource(R.string.dapp_alerts_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 8.dp),
            )
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(settings.rules, key = { it.id }) { rule ->
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        rule.name,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    val modeSummary = if (rule.mode == DappAlertMode.TerraFlux) {
                                        stringResource(
                                            R.string.dapp_alerts_mode_terraflux_summary,
                                            rule.nationCode.ifBlank { "#${rule.nationId}" },
                                        )
                                    } else {
                                        stringResource(
                                            R.string.dapp_alerts_mode_generic_summary,
                                            rule.cooldownMinutes,
                                        )
                                    }
                                    Text(
                                        modeSummary,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Switch(
                                    checked = rule.enabled,
                                    onCheckedChange = { on ->
                                        val updated = settings.rules.map {
                                            if (it.id == rule.id) it.copy(enabled = on) else it
                                        }
                                        persistAndReload(settings.copy(rules = updated))
                                    },
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(
                                    onClick = {
                                        editingRule = rule
                                        showAddDialog = true
                                    },
                                ) {
                                    Text(stringResource(R.string.edit_site))
                                }
                                TextButton(
                                    onClick = {
                                        val remaining = settings.rules.filterNot { it.id == rule.id }
                                        persistAndReload(settings.copy(rules = remaining))
                                    },
                                ) {
                                    Text(stringResource(R.string.remove_site))
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showAddDialog) {
        DappAlertRuleDialog(
            initial = editingRule,
            knownSites = knownSites,
            onDismiss = {
                showAddDialog = false
                editingRule = null
            },
            onSave = { saved ->
                val nextRules = if (editingRule == null) {
                    settings.rules + saved
                } else {
                    settings.rules.map { if (it.id == saved.id) saved else it }
                }
                showAddDialog = false
                editingRule = null
                persistAndReload(settings.copy(rules = nextRules))
            },
        )
    }
}

@Composable
private fun DappAlertRuleDialog(
    initial: DappAlertRule?,
    knownSites: List<FreenetSite>,
    onDismiss: () -> Unit,
    onSave: (DappAlertRule) -> Unit,
) {
    var name by remember(initial) { mutableStateOf(initial?.name.orEmpty()) }
    var urlInput by remember(initial) { mutableStateOf(initial?.url.orEmpty()) }
    var mode by remember(initial) { mutableStateOf(initial?.mode ?: DappAlertMode.Generic) }
    var cooldownText by remember(initial) { mutableStateOf((initial?.cooldownMinutes ?: 10).toString()) }
    var nationCode by remember(initial) { mutableStateOf(initial?.nationCode ?: "IT") }
    var nationIdText by remember(initial) { mutableStateOf((initial?.nationId ?: 5).toString()) }
    var notifyDefense by remember(initial) { mutableStateOf(initial?.notifyDefense ?: true) }
    var notifyVotes by remember(initial) { mutableStateOf(initial?.notifyVotes ?: true) }
    var notifyTeam by remember(initial) { mutableStateOf(initial?.notifyTeam ?: true) }
    var notifyAttack by remember(initial) { mutableStateOf(initial?.notifyAttack ?: false) }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    val contractSites = remember(knownSites) {
        knownSites.filter { DappAlertPrefs.extractContractId(it.url) != null }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(
                    if (initial == null) R.string.dapp_alerts_add_rule else R.string.dapp_alerts_edit_rule,
                ),
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (initial == null && contractSites.isNotEmpty()) {
                    Text(
                        stringResource(R.string.dapp_alerts_pick_site),
                        style = MaterialTheme.typography.labelMedium,
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        contractSites.take(6).forEach { site ->
                            OutlinedButton(
                                onClick = {
                                    name = site.name
                                    urlInput = site.url
                                    if (site.name.contains("TerraFlux", ignoreCase = true)) {
                                        mode = DappAlertMode.TerraFlux
                                    }
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(site.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                    HorizontalDivider()
                }

                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.site_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = urlInput,
                    onValueChange = {
                        urlInput = it
                        errorMsg = null
                    },
                    label = { Text(stringResource(R.string.dapp_alerts_url_or_contract)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilterChip(
                        selected = mode == DappAlertMode.Generic,
                        onClick = { mode = DappAlertMode.Generic },
                        label = { Text(stringResource(R.string.dapp_alerts_mode_generic)) },
                    )
                    FilterChip(
                        selected = mode == DappAlertMode.TerraFlux,
                        onClick = { mode = DappAlertMode.TerraFlux },
                        label = { Text(stringResource(R.string.dapp_alerts_mode_terraflux)) },
                    )
                }

                if (mode == DappAlertMode.Generic) {
                    OutlinedTextField(
                        value = cooldownText,
                        onValueChange = { cooldownText = it.filter(Char::isDigit).take(4) },
                        label = { Text(stringResource(R.string.dapp_alerts_cooldown_min)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedTextField(
                            value = nationCode,
                            onValueChange = { raw ->
                                val clean = raw.uppercase().filter(Char::isLetter).take(2)
                                nationCode = clean
                                TerraFluxFlags.findByCode(clean)?.let {
                                    nationIdText = it.id.toString()
                                }
                            },
                            label = { Text(stringResource(R.string.dapp_alerts_flag_code)) },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = nationIdText,
                            onValueChange = { nationIdText = it.filter(Char::isDigit).take(3) },
                            label = { Text(stringResource(R.string.dapp_alerts_nation_id)) },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    AlertTriggerRow(
                        checked = notifyDefense,
                        label = stringResource(R.string.dapp_alerts_tf_defense),
                        onCheckedChange = { notifyDefense = it },
                    )
                    AlertTriggerRow(
                        checked = notifyVotes,
                        label = stringResource(R.string.dapp_alerts_tf_votes),
                        onCheckedChange = { notifyVotes = it },
                    )
                    AlertTriggerRow(
                        checked = notifyTeam,
                        label = stringResource(R.string.dapp_alerts_tf_team),
                        onCheckedChange = { notifyTeam = it },
                    )
                    AlertTriggerRow(
                        checked = notifyAttack,
                        label = stringResource(R.string.dapp_alerts_tf_attack),
                        onCheckedChange = { notifyAttack = it },
                    )
                }

                errorMsg?.let { err ->
                    Text(
                        err,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val contractId = DappAlertPrefs.extractContractId(urlInput)
                    if (contractId == null) {
                        errorMsg = "Enter a valid Freenet contract URL or Base58 contract ID."
                        return@Button
                    }
                    val finalCode = nationCode.ifBlank { "IT" }
                    val finalId = nationIdText.toIntOrNull()?.coerceIn(0, 255) ?: 5
                    val finalUrl = DappAlertPrefs.normalizeOpenUrl(urlInput, contractId, mode, finalCode)
                    onSave(
                        DappAlertRule(
                            id = initial?.id ?: DappAlertPrefs.newRuleId(),
                            name = name.trim().ifBlank {
                                if (mode == DappAlertMode.TerraFlux) "TerraFlux" else contractId.take(10)
                            },
                            url = finalUrl,
                            contractId = contractId,
                            mode = mode,
                            enabled = initial?.enabled ?: true,
                            cooldownMinutes = cooldownText.toIntOrNull()?.coerceIn(1, 1440) ?: 10,
                            nationId = finalId,
                            nationCode = finalCode,
                            notifyDefense = notifyDefense,
                            notifyVotes = notifyVotes,
                            notifyTeam = notifyTeam,
                            notifyAttack = notifyAttack,
                        ),
                    )
                },
            ) {
                Text(stringResource(R.string.config_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.close_dashboard))
            }
        },
    )
}

@Composable
private fun AlertTriggerRow(
    checked: Boolean,
    label: String,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = onCheckedChange)
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.weight(1f),
        )
    }
}
