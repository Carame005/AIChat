package com.example.caramelai.ui.characters

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material.icons.filled.ViewList
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.caramelai.R
import com.example.caramelai.data.db.CharacterWithActivity
import com.example.caramelai.data.settings.BotListLayout
import com.example.caramelai.ui.components.Avatar
import com.example.caramelai.ui.components.CaramelIconButton
import com.example.caramelai.ui.components.CaramelTextField
import com.example.caramelai.ui.components.CaramelTopBar
import com.example.caramelai.ui.theme.LocalCaramelColors

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun CharacterListScreen(
    viewModel: CharacterListViewModel,
    onOpenCharacter: (characterId: String, conversationId: String) -> Unit,
    onEditCharacter: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val characters by viewModel.characters.collectAsStateWithLifecycle()
    val searchQuery by viewModel.searchQuery.collectAsStateWithLifecycle()
    val searchActive by viewModel.searchActive.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    var pendingDelete by remember { mutableStateOf<CharacterWithActivity?>(null) }
    val colors = LocalCaramelColors.current
    val layout = settings.botListLayout
    val importedFmt = stringResource(R.string.characters_imported)
    val searchFocus = remember { FocusRequester() }

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        viewModel.importFromUri(uri)
    }

    BackHandler(enabled = searchActive) {
        viewModel.setSearchActive(false)
    }

    LaunchedEffect(searchActive) {
        if (searchActive) {
            runCatching { searchFocus.requestFocus() }
        }
    }

    LaunchedEffect(viewModel) {
        viewModel.events.collect { event ->
            when (event) {
                is CharacterListViewModel.ListEvent.OpenEditor -> onEditCharacter(event.characterId)
                is CharacterListViewModel.ListEvent.OpenChat ->
                    onOpenCharacter(event.characterId, event.conversationId)
                is CharacterListViewModel.ListEvent.Imported ->
                    snackbar.showSnackbar(importedFmt.format(event.name))
                is CharacterListViewModel.ListEvent.Error ->
                    snackbar.showSnackbar(event.message)
            }
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            CaramelTopBar(
                title = stringResource(R.string.app_name),
                actions = {
                    CaramelIconButton(onClick = { viewModel.setSearchActive(!searchActive) }) {
                        Icon(
                            Icons.Default.Search,
                            contentDescription = stringResource(R.string.cd_search_characters),
                        )
                    }
                    CaramelIconButton(
                        onClick = {
                            viewModel.setLayout(
                                if (layout == BotListLayout.GRID) BotListLayout.LIST
                                else BotListLayout.GRID,
                            )
                        },
                    ) {
                        Icon(
                            if (layout == BotListLayout.GRID) Icons.Default.ViewList
                            else Icons.Default.GridView,
                            contentDescription = stringResource(R.string.cd_toggle_layout),
                        )
                    }
                    CaramelIconButton(onClick = {
                        importLauncher.launch(arrayOf("application/json", "text/*", "*/*"))
                    }) {
                        Icon(Icons.Default.UploadFile, contentDescription = stringResource(R.string.cd_import))
                    }
                },
            )

            if (searchActive) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    CaramelTextField(
                        value = searchQuery,
                        onValueChange = viewModel::setSearchQuery,
                        placeholder = stringResource(R.string.characters_search_placeholder),
                        singleLine = true,
                        focusRequester = searchFocus,
                        modifier = Modifier.weight(1f),
                    )
                    CaramelIconButton(onClick = { viewModel.setSearchActive(false) }) {
                        Icon(
                            Icons.Default.Close,
                            contentDescription = stringResource(R.string.cd_clear_search),
                        )
                    }
                }
            }

            when {
                characters.isEmpty() && searchQuery.isNotBlank() -> {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = stringResource(R.string.characters_search_empty, searchQuery),
                            style = MaterialTheme.typography.bodyLarge,
                            color = colors.muted,
                            modifier = Modifier.padding(24.dp),
                        )
                    }
                }
                characters.isEmpty() -> {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = stringResource(R.string.characters_empty),
                            style = MaterialTheme.typography.bodyLarge,
                            color = colors.muted,
                        )
                    }
                }
                layout == BotListLayout.GRID -> {
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(2),
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(16.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        items(
                            characters,
                            key = { it.id },
                            contentType = { "bot_grid" },
                        ) { character ->
                            BotGridCard(
                                character = character,
                                onClick = { viewModel.openLatestChat(character.id) },
                                onLongClick = { pendingDelete = character },
                                onEdit = { onEditCharacter(character.id) },
                            )
                        }
                    }
                }
                else -> {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(
                            characters,
                            key = { it.id },
                            contentType = { "bot_row" },
                        ) { character ->
                            BotListRow(
                                character = character,
                                onClick = { viewModel.openLatestChat(character.id) },
                                onLongClick = { pendingDelete = character },
                            )
                        }
                    }
                }
            }
        }

        FloatingActionButton(
            onClick = viewModel::createCharacter,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(16.dp),
            containerColor = colors.accentStart,
        ) {
            Icon(
                Icons.Default.Add,
                contentDescription = stringResource(R.string.cd_new_character),
                tint = MaterialTheme.colorScheme.onPrimary,
            )
        }

        SnackbarHost(
            hostState = snackbar,
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }

    pendingDelete?.let { character ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text(stringResource(R.string.characters_delete_title, character.name)) },
            text = { Text(stringResource(R.string.characters_delete_body)) },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.deleteCharacter(character.id)
                    pendingDelete = null
                }) { Text(stringResource(R.string.action_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun BotGridCard(
    character: CharacterWithActivity,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onEdit: () -> Unit,
) {
    val colors = LocalCaramelColors.current
    val editLabel = stringResource(R.string.action_edit)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(onClick = onClick, onLongClick = onLongClick),
    ) {
        Avatar(
            uri = character.avatarUri,
            contentDescription = character.name,
            size = null,
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f),
        )
        Text(
            text = character.name,
            style = MaterialTheme.typography.titleMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 8.dp),
        )
        if (character.description.isNotBlank()) {
            Text(
                text = character.description,
                style = MaterialTheme.typography.bodySmall,
                color = colors.muted,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            text = editLabel,
            color = colors.accentStart,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier
                .padding(top = 4.dp)
                .clickable(onClick = onEdit),
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun BotListRow(
    character: CharacterWithActivity,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(LocalCaramelColors.current.card)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Avatar(
            uri = character.avatarUri,
            contentDescription = character.name,
            size = 52.dp,
        )
        Text(
            text = character.name,
            style = MaterialTheme.typography.titleMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
