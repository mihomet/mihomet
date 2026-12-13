package org.mihomet.app.ui.screens.routing

import android.os.Process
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
import androidx.compose.ui.unit.dp
import org.mihomet.app.R
import org.mihomet.app.core.config.*
import org.mihomet.app.ui.components.D2BackHeader
import org.mihomet.app.ui.components.SearchPill
import org.mihomet.app.ui.design2.*

internal fun RouteMatch.label() = when (this) {
    RouteMatch.SUFFIX -> R.string.route_suffix
    RouteMatch.EXACT -> R.string.route_exact
    RouteMatch.APPLICATION -> R.string.route_app
    RouteMatch.ALL -> R.string.route_all
}

internal fun RouteTarget.label() = when (this) {
    RouteTarget.GROUP -> R.string.route_group
    RouteTarget.SERVER -> R.string.route_server
    RouteTarget.CHAIN -> R.string.route_chain
    RouteTarget.DIRECT -> R.string.route_direct
    RouteTarget.REJECT -> R.string.route_block
}

@Composable
internal fun ProfileRoute.description() = hops.joinToString(" → ").ifEmpty { stringResource(target.label()) }

private enum class Picker { MATCH, TARGET, APP, SERVER, GROUP, HOP }

@Composable
internal fun RouteEditor(
    profile: RoutingProfile, state: RoutingUiState, initial: ProfileRoute?, copy: Boolean,
    cancel: () -> Unit, save: (ProfileRoute) -> Unit
) {
    var match by rememberSaveable { mutableStateOf(initial?.match ?: RouteMatch.SUFFIX) }
    var target by rememberSaveable { mutableStateOf(initial?.target ?: RouteTarget.SERVER) }
    var domain by rememberSaveable { mutableStateOf(initial?.takeIf { it.match in setOf(RouteMatch.EXACT, RouteMatch.SUFFIX) }?.value.orEmpty()) }
    var app by rememberSaveable { mutableStateOf(initial?.takeIf { it.match == RouteMatch.APPLICATION }?.value.orEmpty()) }
    var hops by rememberSaveable { mutableStateOf<List<String>>(initial?.hops.orEmpty()) }
    var picker by rememberSaveable { mutableStateOf<Picker?>(null) }
    var hopIndex by rememberSaveable { mutableIntStateOf(-1) }
    val catalog = profile.catalog
    val selectedApp = state.installedApps.firstOrNull { it.packageName == app }
    val value = when (match) {
        RouteMatch.APPLICATION -> app
        RouteMatch.ALL -> ""
        else -> routeDomain(domain).orEmpty()
    }
    val draft = ProfileRoute(match, value, target, hops, initial?.enabled ?: true)
    val available = target in setOf(RouteTarget.DIRECT, RouteTarget.REJECT) || catalog?.available(draft) == true
    val validApp = match != RouteMatch.APPLICATION || selectedApp != null && state.settings.capturesApp(selectedApp.uid)
    // AppNavGraph already applies the scaffold’s safeDrawing padding, including the IME.
    Column(Modifier.fillMaxSize().padding(horizontal = D2.ScreenH)) {
        D2BackHeader(stringResource(if (initial == null || copy) R.string.route_new else R.string.route_edit),
            stringResource(R.string.cd_back), cancel, Modifier.padding(top = 12.dp))
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(D2.BlockGap)) {
            item {
                D2Panel(Modifier.fillMaxWidth()) {
                    Choice(R.string.route_match, stringResource(match.label())) { picker = Picker.MATCH }
                    when (match) {
                        RouteMatch.SUFFIX, RouteMatch.EXACT -> {
                            val invalid = domain.isNotBlank() && value.isEmpty()
                            TextField(domain, { domain = it }, Modifier.fillMaxWidth(), singleLine = true,
                                label = { Text(stringResource(R.string.routing_user_rules_add_hint)) }, shape = D2.Inner, isError = invalid)
                            if (invalid) RouteWarning(R.string.routing_user_rules_invalid)
                            else if (value.isNotEmpty() && value != domain) D2Caption(value)
                        }
                        RouteMatch.APPLICATION -> {
                            Choice(R.string.route_pick_app, selectedApp?.label ?: app) { picker = Picker.APP }
                            if (app.isNotEmpty()) D2Caption(app)
                            AppRouteHint(app, state)
                            D2Caption(stringResource(R.string.route_android_hint), Modifier.padding(top = 6.dp))
                            if (!state.settings.isRootMode && state.settings.vpnHttpProxy) RouteWarning(R.string.route_http_proxy_hint)
                        }
                        RouteMatch.ALL -> Unit
                    }
                }
            }
            item {
                D2Panel(Modifier.fillMaxWidth()) {
                    Choice(R.string.route_target, stringResource(target.label())) { picker = Picker.TARGET }
                    when (target) {
                        RouteTarget.SERVER -> Choice(R.string.route_pick_server, hops.firstOrNull().orEmpty()) { picker = Picker.SERVER }
                        RouteTarget.GROUP -> Choice(R.string.route_pick_group, hops.firstOrNull().orEmpty()) { picker = Picker.GROUP }
                        RouteTarget.CHAIN -> D2Caption(stringResource(R.string.route_hops))
                        else -> Unit
                    }
                    if (!available && hops.isNotEmpty()) RouteWarning(R.string.route_unavailable)
                }
            }
            if (target == RouteTarget.CHAIN) {
                itemsIndexed(hops, key = { _, name -> name }) { index, name ->
                    D2Panel(Modifier.fillMaxWidth(), contentPadding = PaddingValues(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f).clickable { hopIndex = index; picker = Picker.HOP }.padding(4.dp)) {
                                D2Caption(stringResource(R.string.route_hop_index, index + 1))
                                Text(name, color = if (catalog?.chainable?.contains(name) == true) MaterialTheme.colorScheme.onSurface
                                    else MaterialTheme.colorScheme.error)
                            }
                            OrderButtons(index, hops.size) { hops = hops.move(index, it) }
                            IconButton({ hops = hops - name }) {
                                Icon(Icons.Default.Close, stringResource(R.string.cd_delete))
                            }
                        }
                    }
                }
                item {
                    FilledTonalButton({ hopIndex = -1; picker = Picker.HOP }, Modifier.fillMaxWidth()) {
                        Icon(Icons.Default.Add, null)
                        Text(stringResource(R.string.route_add_hop))
                    }
                    if (hops.size > 1) D2Caption(draft.description(), Modifier.padding(8.dp))
                }
            }
        }
        Button({ save(draft) }, Modifier.fillMaxWidth().padding(bottom = 12.dp),
            enabled = draft.valid() && validApp && available) { Text(stringResource(R.string.action_save)) }
    }
    picker?.let { open ->
        val choices = when (open) {
            Picker.MATCH -> RouteMatch.entries.map { Option(it.name, stringResource(it.label())) }
            Picker.TARGET -> RouteTarget.entries.map { Option(it.name, stringResource(it.label())) }
            Picker.APP -> remember(state.installedApps) {
                state.installedApps.filter { it.uid > 0 && it.uid != Process.myUid() }
                    .map { Option(it.packageName, it.label, it.packageName) }
            }
            Picker.GROUP -> catalog?.groups.orEmpty().map { Option(it.key, it.key, it.value) }
            Picker.SERVER, Picker.HOP -> remember(catalog, hops, open, hopIndex) {
                catalog?.servers.orEmpty().filterKeys { key ->
                    open != Picker.HOP || key in catalog?.chainable.orEmpty() && (key !in hops || key == hops.getOrNull(hopIndex))
                }.map { Option(it.key, it.key, it.value.uppercase()) }
            }
        }
        PickValue(open, choices, { picker = null }) { selected ->
            when (open) {
                Picker.MATCH -> match = RouteMatch.valueOf(selected)
                Picker.TARGET -> {
                    val next = RouteTarget.valueOf(selected)
                    if (next != target) {
                        val keepFirst = target == RouteTarget.SERVER && next == RouteTarget.CHAIN &&
                            hops.firstOrNull() in catalog?.chainable.orEmpty()
                        if (!keepFirst) hops = emptyList()
                        target = next
                    }
                }
                Picker.APP -> app = selected
                Picker.SERVER, Picker.GROUP -> hops = listOf(selected)
                Picker.HOP -> hops = if (hopIndex in hops.indices) {
                    hops.mapIndexed { index, name -> if (index == hopIndex) selected else name }
                } else hops + selected
            }
            picker = null
        }
    }
}

@Composable
private fun Choice(label: Int, value: String, onClick: () -> Unit) {
    Surface(Modifier.fillMaxWidth().padding(bottom = 8.dp), shape = D2.Inner, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Row(Modifier.clickable(onClick = onClick).padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                D2Caption(stringResource(label))
                if (value.isNotEmpty()) Text(value, style = MaterialTheme.typography.titleMedium)
            }
            Icon(Icons.Default.ExpandMore, null)
        }
    }
}

private data class Option(val id: String, val title: String, val subtitle: String = "")

@Composable
private fun PickValue(picker: Picker, options: List<Option>, dismiss: () -> Unit, choose: (String) -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    val filtered = remember(options, query) { options.filter { it.title.contains(query, true) || it.subtitle.contains(query, true) } }
    val label = when (picker) {
        Picker.MATCH -> R.string.route_match
        Picker.TARGET -> R.string.route_target
        Picker.APP -> R.string.route_pick_app
        Picker.GROUP -> R.string.route_pick_group
        else -> R.string.route_pick_server
    }
    AlertDialog(onDismissRequest = dismiss, title = { Text(stringResource(label)) }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (picker != Picker.MATCH && picker != Picker.TARGET) {
                SearchPill(query, { query = it }, if (picker == Picker.APP) R.string.routing_search_hint else R.string.route_search)
            }
            if (filtered.isEmpty()) D2Caption(stringResource(when {
                query.isNotEmpty() || picker == Picker.APP -> R.string.route_empty_search
                picker == Picker.GROUP -> R.string.route_no_groups
                else -> R.string.route_no_servers
            }))
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 400.dp)) {
                items(filtered, key = { it.id }) { option ->
                    Column(Modifier.fillMaxWidth().clickable { choose(option.id) }.padding(vertical = 14.dp)) {
                        Text(option.title, style = MaterialTheme.typography.titleMedium)
                        if (option.subtitle.isNotEmpty()) D2Caption(option.subtitle)
                    }
                }
            }
        }
    }, confirmButton = { TextButton(dismiss) { Text(stringResource(R.string.action_cancel)) } })
}
