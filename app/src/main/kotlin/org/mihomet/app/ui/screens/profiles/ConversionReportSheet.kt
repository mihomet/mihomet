package org.mihomet.app.ui.screens.profiles

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.mutableStateOf
import kotlinx.coroutines.launch
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.mihomet.app.BuildConfig
import org.mihomet.app.R
import org.mihomet.app.core.config.ConversionIssueCode
import org.mihomet.app.core.config.WarningLocalizer
import org.mihomet.app.core.stringRes
import org.mihomet.app.ui.components.DiagnosticExportActions

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConversionReportSheet(
    diagnostic: ConversionDiagnostic,
    onApplyPorts: (suspend (ConversionDiagnostic) -> Boolean)? = null,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val portResult = remember(diagnostic) { mutableStateOf<Int?>(null) }
    val report = diagnostic.report
    val groups = diagnostic.warningGroups
    val expanded = remember(diagnostic) { mutableStateMapOf<Int, Boolean>() }
    val descriptions = remember(diagnostic, context, LocalConfiguration.current) {
        diagnostic.safeWarnings.map { WarningLocalizer.localize(it, context) }
    }
    val omitted = stringResource(R.string.diagnostic_detail_omitted)
    val sourceOmitted = stringResource(R.string.diagnostic_source_omitted)
    val failure = diagnostic.failureCode?.let { stringResource(it.stringRes(), omitted, omitted, omitted) }
    val export = remember(diagnostic, descriptions, failure) {
        buildConversionDiagnosticText(diagnostic, BuildConfig.VERSION_NAME, listOfNotNull(failure) + descriptions)
    }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        LazyColumn(
            modifier = Modifier.fillMaxWidth().heightIn(max = 640.dp),
            contentPadding = PaddingValues(start = 24.dp, end = 24.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                Text(stringResource(if (failure == null) R.string.conversion_report_title else R.string.conversion_report_failed), style = MaterialTheme.typography.headlineSmall)
                Spacer(Modifier.height(16.dp))
                if (failure != null) Text(failure, color = MaterialTheme.colorScheme.error)
                if (report != null) {
                    Text(stringResource(R.string.conversion_report_nodes, report.importedNodes, report.sourceNodes), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.conversion_report_rules, report.importedRules, report.sourceRules))
                    if (report.alternativeRules > 0) {
                        Text(stringResource(R.string.conversion_report_alternative_rules, report.alternativeRules))
                    }
                    if (report.duplicateNodes > 0) Text(stringResource(R.string.conversion_report_duplicates, report.duplicateNodes))
                }
                if (descriptions.isEmpty() && failure == null && report?.settings.isNullOrEmpty()) Text(stringResource(if (report == null) R.string.conversion_report_unavailable else R.string.conversion_report_complete), color = MaterialTheme.colorScheme.primary)
            }
            if (report != null && report.settings.isNotEmpty()) {
                item {
                    Text(stringResource(R.string.report_settings), style = MaterialTheme.typography.titleMedium)
                    for (note in report.settings.distinctBy { it.code }) {
                        when (note.code) {
                            ConversionIssueCode.LOCAL_PROXY_OVERRIDE -> Text(stringResource(R.string.report_local_proxy))
                            ConversionIssueCode.LOCAL_DNS_CONSENT -> Text(stringResource(R.string.report_local_dns))
                            ConversionIssueCode.SYSTEM_DNS_CONSENT -> Text(stringResource(R.string.conv_system_dns_consent, note.path))
                            else -> Unit
                        }
                    }
                }
            }
            if (onApplyPorts != null) diagnostic.localPorts?.let { ports ->
                item {
                    Text(stringResource(R.string.profile_ports_offer, ports.socks, ports.http))
                    if (portResult.value == null) {
                        OutlinedButton(onClick = {
                            portResult.value = 0
                            scope.launch {
                                portResult.value = if (onApplyPorts(diagnostic)) R.string.profile_ports_saved
                                    else R.string.profile_ports_unavailable
                            }
                        }) { Text(stringResource(R.string.profile_ports_apply)) }
                    } else {
                        portResult.value?.takeIf { it != 0 }?.let { Text(stringResource(it)) }
                    }
                }
            }
            if (groups.size < descriptions.size) {
                item {
                    Text(stringResource(R.string.conversion_report_summary, descriptions.size, groups.size),
                        style = MaterialTheme.typography.titleMedium)
                }
            }
            groups.forEachIndexed { index, group ->
                val open = expanded[index] == true
                item(key = "group:$index") {
                    ListItem(
                        headlineContent = { Text(WarningLocalizer.localize(group.summary, context)) },
                        leadingContent = { Icon(Icons.Outlined.Info, contentDescription = null) },
                        supportingContent = if (group.details.size > 1) {
                            {
                                TextButton(onClick = { expanded[index] = !open }) {
                                    Text(stringResource(if (open) R.string.conversion_report_collapse
                                        else R.string.conversion_report_expand, group.details.size))
                                }
                            }
                        } else null,
                        colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
                    )
                }
                if (open) {
                    items(group.details) { warning ->
                        Text(WarningLocalizer.localize(warning, context), modifier = Modifier.padding(start = 16.dp),
                            style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
            item {
                DiagnosticExportActions(
                    text = export,
                    sourceText = diagnostic.sourcePayload?.let {
                        { writer ->
                            appendConversionDiagnostic(
                                writer,
                                diagnostic,
                                BuildConfig.VERSION_NAME,
                                listOfNotNull(failure) + descriptions,
                                includeSource = true,
                                sourceOmittedText = sourceOmitted
                            )
                        }
                    }
                )
            }
            item { Text(stringResource(R.string.conversion_report_privacy), style = MaterialTheme.typography.bodySmall) }
            item {
                FilledTonalButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.action_close))
                }
            }
        }
    }
}
