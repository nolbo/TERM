@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)
package dev.terminal.app

import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import android.content.Intent
import android.os.Bundle
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.terminal.app.ui.LIST_FILTER_THRESHOLD
import dev.terminal.app.ui.SettingsChevron
import dev.terminal.app.ui.ListFilterField
import dev.terminal.app.ui.SettingsPageScaffold
import dev.terminal.app.ui.LocalSettingsToolbarInset
import dev.terminal.app.ui.scrollViewport
import dev.terminal.app.ui.SettingsSectionTitle
import dev.terminal.app.ui.TerminalActivity
import dev.terminal.app.ui.matchesListFilter
import dev.terminal.app.ui.runtimeTitleResource
import dev.terminal.app.ui.terminalSettingsListItemColors
import dev.terminal.app.ui.terminalListItemShapes
import dev.terminal.runtime.session.SessionProfile
import dev.terminal.runtime.session.SessionRuntime

class ProfilesActivity : TerminalActivity() {
    private var revision by mutableStateOf(0)
    override fun onResume() { super.onResume(); revision++ }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val store = SessionProfiles(this)
        compose {
            var profiles by remember(revision) { mutableStateOf(store.all()) }
            var editing by rememberSaveable { mutableStateOf(false) }
            var query by rememberSaveable { mutableStateOf("") }
            val scroll = rememberScrollState()
            var viewport by remember { mutableStateOf<Rect?>(null) }
            val runtimeTitles = SessionRuntime.entries.associateWith { stringResource(runtimeTitleResource(it.wireName)) }
            // Reordering needs the whole list, so edit mode clears the filter.
            val filtering = !editing && query.isNotBlank()
            val shown = if (!filtering) profiles else profiles.filter {
                matchesListFilter(query, it.name, runtimeTitles[it.runtime], it.shell, it.ssh?.destination)
            }
            SettingsPageScaffold(stringResource(R.string.profiles), { finish() }, floatingActionButton = {
                if (profiles.isNotEmpty()) SettingsEditFab(editing, { editing = it; if (it) query = "" })
            }) { padding ->
                // Scrolled content reserves the Edit button so rows stay visible around it.
                Column(Modifier.fillMaxSize().padding(padding.scrollViewport()).onGloballyPositioned { viewport = it.boundsInRoot() }
                    .verticalScroll(scroll).padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp + LocalSettingsToolbarInset.current),
                    verticalArrangement = Arrangement.spacedBy(20.dp)) {
                    Text(stringResource(if (editing) R.string.profiles_edit_summary else R.string.profiles_summary), modifier = Modifier.padding(horizontal = 4.dp),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    ProfileSection(R.string.profiles) {
                        ListItem(onClick = { startActivity(Intent(this@ProfilesActivity, ProfileEditActivity::class.java)) },
                            leadingContent = { Icon(painterResource(R.drawable.ic_term_add), null) },
                            trailingContent = { SettingsChevron() },
                            shapes = terminalListItemShapes(), colors = terminalSettingsListItemColors(),
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text(stringResource(R.string.add_profile)) }
                    }
                    if (profiles.isEmpty()) Text(stringResource(R.string.profiles_empty))
                    if (profiles.isNotEmpty()) Column(Modifier.fillMaxWidth()) {
                        SettingsSectionTitle(R.string.profile_list)
                        EditModeVisibility(!editing && (profiles.size > LIST_FILTER_THRESHOLD || query.isNotEmpty())) {
                            ListFilterField(query, { query = it }, stringResource(R.string.profile_filter),
                                Modifier.padding(bottom = 12.dp))
                        }
                        if (shown.isEmpty()) Text(stringResource(R.string.profile_filter_empty),
                            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 24.dp)
                                .semantics { liveRegion = LiveRegionMode.Polite },
                            style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        else ProfileReorderList(shown, editing, scroll, { viewport }, onReorder = { ids ->
                            store.reorder(ids)
                            profiles = store.all()
                        }, onEdit = ::edit)
                    }
                }
            }
        }
    }
    private fun edit(profile: SessionProfile) {
        startActivity(Intent(this, ProfileEditActivity::class.java).putExtra("profileId", profile.id))
    }
}
