package org.mihomet.app.ui.screens.routing

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.koin.androidx.compose.koinViewModel
import org.mihomet.app.R
import org.mihomet.app.core.config.*
import org.mihomet.app.data.preferences.ProxyMode
import org.mihomet.app.ui.components.D2BackHeader
import org.mihomet.app.ui.design2.*

@Composable
fun SiteRulesScreen(onNavigateBack: () -> Unit = {}, viewModel: RoutingViewModel = koinViewModel()) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val profile by viewModel.routingProfile.collectAsStateWithLifecycle()
    val failure by viewModel.saveFailed.collectAsStateWithLifecycle()
    val current = profile
    if (current == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        return
    }
    key(current.id) {
        var edit by rememberSaveable { mutableStateOf<Int?>(null) }
        var copy by rememberSaveable { mutableStateOf(false) }
        var delete by remember { mutableStateOf<Int?>(null) }
        val rules = current.rules
        val editor = edit
        val close = { edit = null; copy = false }
        if (editor != null && editor in 0..rules.size) {
            BackHandler { close() }
            RouteEditor(current, state, rules.getOrNull(editor), copy, close) { draft ->
                val updated = rules.toMutableList()
                if (copy || editor == rules.size) updated.add(draft) else updated[editor] = draft
                viewModel.save(current, updated)
                close()
            }
        } else LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = D2.ScreenH, end = D2.ScreenH, top = 12.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(D2.BlockGap)
        ) {
            item { D2BackHeader(stringResource(R.string.nav_site_rules), stringResource(R.string.cd_back), onNavigateBack) }
            item {
                D2Panel(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.secondaryContainer) {
                    Text(current.name ?: stringResource(R.string.dashboard_default_profile_name), style = MaterialTheme.typography.titleMedium)
                    D2Gap()
                    Text(stringResource(R.string.routing_user_rules_desc), style = MaterialTheme.typography.bodyMedium)
                    if (state.settings.proxyMode != ProxyMode.RULE) RouteWarning(R.string.route_mode_hint)
                    if (rules.any { it.enabled && it.match == RouteMatch.APPLICATION }) {
                        D2Caption(stringResource(R.string.route_android_hint), Modifier.padding(top = 6.dp))
                        if (!state.settings.isRootMode && state.settings.vpnHttpProxy) RouteWarning(R.string.route_http_proxy_hint)
                    }
                    if (current.catalog == null) RouteWarning(R.string.route_profile_error)
                    if (failure) RouteWarning(R.string.route_save_error)
                    if (current.unreadable) {
                        RouteWarning(R.string.core_routes_invalid)
                        TextButton(onClick = { delete = -1 }) { Text(stringResource(R.string.action_delete)) }
                    } else {
                        D2Gap()
                        Button(onClick = { edit = rules.size }, modifier = Modifier.fillMaxWidth()) {
                            Icon(Icons.Default.Add, null)
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.route_new))
                        }
                    }
                }
            }
            if (rules.isEmpty() && !current.unreadable) item { D2Caption(stringResource(R.string.route_no_rules), Modifier.padding(8.dp)) }
            itemsIndexed(rules) { index, rule ->
                D2Panel(Modifier.fillMaxWidth(), contentPadding = PaddingValues(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).clickable { edit = index }.padding(4.dp)) {
                            D2Caption("${index + 1} · ${stringResource(rule.match.label())}")
                            if (rule.match != RouteMatch.ALL) {
                                val app = state.installedApps.firstOrNull { it.packageName == rule.value && rule.match == RouteMatch.APPLICATION }
                                Text(app?.label ?: rule.value, style = MaterialTheme.typography.titleMedium)
                                if (app != null) D2Caption(app.packageName)
                            }
                            Text(rule.description(), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.primary)
                        }
                        val enabled = stringResource(R.string.route_enabled)
                        Switch(rule.enabled, { value -> viewModel.save(current, rules.toMutableList().apply {
                            set(index, rule.copy(enabled = value))
                        }) }, modifier = Modifier.semantics { contentDescription = enabled })
                    }
                    if (rule.enabled) {
                        if (current.catalog?.available(rule) == false) RouteWarning(R.string.route_unavailable)
                        if (rule.match == RouteMatch.APPLICATION) AppRouteHint(rule.value, state)
                        if (rules.take(index).any { it.shadows(rule) }) RouteWarning(R.string.route_shadowed)
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        OrderButtons(index, rules.size) { to -> viewModel.save(current, rules.move(index, to)) }
                        IconButton({ edit = index }) { Icon(Icons.Default.Edit, stringResource(R.string.route_edit)) }
                        IconButton({ copy = true; edit = index }) { Icon(Icons.Default.ContentCopy, stringResource(R.string.route_duplicate)) }
                        IconButton({ delete = index }) { Icon(Icons.Default.Delete, stringResource(R.string.cd_delete)) }
                    }
                }
            }
            item { D2SectionLabel(stringResource(R.string.route_direct_all), Modifier.padding(top = 16.dp)) }
            item { SharedDirectInput(viewModel) }
            if (state.settings.userDirectDomains.isEmpty()) item {
                D2Caption(stringResource(R.string.routing_user_rules_empty), Modifier.padding(8.dp))
            }
            items(state.settings.userDirectDomains.sorted(), key = { it }) { domain ->
                D2Panel(Modifier.fillMaxWidth(), contentPadding = PaddingValues(horizontal = 16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(domain, Modifier.weight(1f))
                        IconButton({ viewModel.removeDirectDomain(domain) }) { Icon(Icons.Default.Close, stringResource(R.string.cd_delete)) }
                    }
                }
            }
        }
        delete?.let { index ->
            AlertDialog(onDismissRequest = { delete = null }, title = {
                Text(stringResource(if (index < 0) R.string.route_reset else R.string.route_delete))
            }, text = { rules.getOrNull(index)?.let { Text(it.value.ifEmpty { stringResource(it.match.label()) }) } },
                confirmButton = { TextButton({
                    if (index < 0) viewModel.save(current, emptyList())
                    else if (index in rules.indices) viewModel.save(current, rules.toMutableList().apply { removeAt(index) })
                    delete = null
                }) { Text(stringResource(R.string.action_delete)) } },
                dismissButton = { TextButton({ delete = null }) { Text(stringResource(R.string.action_cancel)) } })
        }
    }
}

@Composable
private fun SharedDirectInput(viewModel: RoutingViewModel) {
    var domain by rememberSaveable { mutableStateOf("") }
    var invalid by rememberSaveable { mutableStateOf(false) }
    D2Panel(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextField(domain, { domain = it; invalid = false }, Modifier.weight(1f), singleLine = true,
                label = { Text(stringResource(R.string.routing_user_rules_add_hint)) }, isError = invalid, shape = D2.Inner)
            Spacer(Modifier.width(8.dp))
            FilledTonalIconButton(onClick = {
                val value = routeDomain(domain)
                if (value == null) invalid = true else { viewModel.addDirectDomain(value); domain = "" }
            }) { Icon(Icons.Default.Add, stringResource(R.string.routing_user_rules_add)) }
        }
        if (invalid) RouteWarning(R.string.routing_user_rules_invalid)
    }
}

@Composable
internal fun RouteWarning(id: Int) {
    Text(stringResource(id), Modifier.padding(top = 6.dp), color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodyMedium)
}

@Composable
internal fun AppRouteHint(name: String, state: RoutingUiState) {
    if (name.isEmpty() || state.isLoadingApps) return
    val selected = state.installedApps.firstOrNull { it.packageName == name }
    when {
        selected == null -> RouteWarning(R.string.route_app_missing)
        !state.settings.capturesApp(selected.uid) -> RouteWarning(R.string.route_app_excluded)
        else -> {
            val shared = state.installedApps.filter { it.uid == selected.uid && it.packageName != name }
            if (shared.isNotEmpty()) D2Caption(stringResource(R.string.route_shared_uid, shared.joinToString { it.label }))
        }
    }
}

internal fun ProfileRoute.shadows(next: ProfileRoute): Boolean = enabled && (match == RouteMatch.ALL ||
    match == next.match && value == next.value || match == RouteMatch.SUFFIX &&
    next.match in setOf(RouteMatch.SUFFIX, RouteMatch.EXACT) && (next.value == value || next.value.endsWith(".$value")))

@Composable
internal fun OrderButtons(index: Int, size: Int, onMove: (Int) -> Unit) {
    IconButton({ onMove(index - 1) }, enabled = index > 0) { Icon(Icons.Default.ArrowUpward, stringResource(R.string.route_move_up)) }
    IconButton({ onMove(index + 1) }, enabled = index < size - 1) { Icon(Icons.Default.ArrowDownward, stringResource(R.string.route_move_down)) }
}

internal fun <T> List<T>.move(from: Int, to: Int): List<T> = toMutableList().apply { add(to, removeAt(from)) }
