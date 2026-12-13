package com.example.caramelai.ui.characters

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.caramelai.R
import com.example.caramelai.data.db.CharacterEntity
import com.example.caramelai.data.db.CharacterWithActivity
import com.example.caramelai.data.settings.AppSettings
import com.example.caramelai.data.settings.BotListLayout
import com.example.caramelai.data.settings.SettingsRepository
import com.example.caramelai.domain.CharacterRepository
import com.example.caramelai.domain.ChatRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.Normalizer
import java.util.regex.Pattern

class CharacterListViewModel(
    application: Application,
    private val characterRepository: CharacterRepository,
    private val chatRepository: ChatRepository,
    private val settingsRepository: SettingsRepository,
) : AndroidViewModel(application) {
    private val allCharacters: StateFlow<List<CharacterWithActivity>> =
        characterRepository.observeAllByActivity()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _searchActive = MutableStateFlow(false)
    val searchActive: StateFlow<Boolean> = _searchActive.asStateFlow()

    val characters: StateFlow<List<CharacterWithActivity>> =
        combine(allCharacters, _searchQuery) { list, query ->
            val normalized = normalizeForSearch(query)
            if (normalized.isEmpty()) list
            else list.filter { normalizeForSearch(it.name).contains(normalized) }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val settings: StateFlow<AppSettings> = settingsRepository.settings
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), AppSettings())

    private val _events = MutableSharedFlow<ListEvent>()
    val events: SharedFlow<ListEvent> = _events.asSharedFlow()

    fun setSearchActive(active: Boolean) {
        _searchActive.value = active
        if (!active) _searchQuery.value = ""
    }

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun createCharacter() {
        viewModelScope.launch {
            val created = characterRepository.createBlank()
            _events.emit(ListEvent.OpenEditor(created.id))
        }
    }

    fun deleteCharacter(id: String) {
        viewModelScope.launch {
            characterRepository.delete(id)
        }
    }

    fun importFromUri(uri: Uri) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val app = getApplication<Application>()
                    val resolver = app.contentResolver
                    val size = resolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L
                    if (size > MAX_IMPORT_BYTES) {
                        error(app.getString(R.string.characters_import_too_large))
                    }
                    val raw = resolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                        ?: error(app.getString(R.string.characters_import_read_failed))
                    if (raw.length > MAX_IMPORT_BYTES) {
                        error(app.getString(R.string.characters_import_too_large))
                    }
                    raw
                }
            }
            result
                .onSuccess { importJson(it) }
                .onFailure {
                    _events.emit(
                        ListEvent.Error(
                            it.message
                                ?: getApplication<Application>().getString(R.string.characters_import_read_failed),
                        ),
                    )
                }
        }
    }

    fun importJson(raw: String) {
        viewModelScope.launch {
            if (raw.isBlank()) {
                _events.emit(
                    ListEvent.Error(
                        getApplication<Application>().getString(R.string.characters_import_read_failed),
                    ),
                )
                return@launch
            }
            runCatching { characterRepository.importJson(raw) }
                .onSuccess { _events.emit(ListEvent.Imported(it.name)) }
                .onFailure {
                    _events.emit(
                        ListEvent.Error(
                            it.message
                                ?: getApplication<Application>().getString(R.string.characters_import_failed),
                        ),
                    )
                }
        }
    }

    fun setLayout(layout: BotListLayout) {
        viewModelScope.launch {
            settingsRepository.update { it.copy(botListLayout = layout) }
        }
    }

    fun openLatestChat(characterId: String) {
        viewModelScope.launch {
            val settings = settings.value
            val conversation = chatRepository.findOrCreateLatestConversation(
                characterId = characterId,
                defaultPersonaId = settings.defaultPersonaId,
                useDarkPreset = settings.darkPresetDefault,
            )
            _events.emit(ListEvent.OpenChat(characterId, conversation.id))
        }
    }

    sealed interface ListEvent {
        data class OpenEditor(val characterId: String) : ListEvent
        data class OpenChat(val characterId: String, val conversationId: String) : ListEvent
        data class Imported(val name: String) : ListEvent
        data class Error(val message: String) : ListEvent
    }

    companion object {
        private const val MAX_IMPORT_BYTES = 5L * 1024L * 1024L

        fun normalizeForSearch(text: String): String {
            val lower = text.trim().lowercase()
            if (lower.isEmpty()) return ""
            val normalized = Normalizer.normalize(lower, Normalizer.Form.NFD)
            return DIACRITICS.matcher(normalized).replaceAll("")
        }

        private val DIACRITICS: Pattern = Pattern.compile("\\p{M}+")
    }
}

fun CharacterWithActivity.toEntity() = CharacterEntity(
    id = id,
    name = name,
    avatarUri = avatarUri,
    description = description,
    personality = personality,
    scenario = scenario,
    greeting = greeting,
    alternateGreetingsJson = alternateGreetingsJson,
    exampleDialogue = exampleDialogue,
    systemPrompt = systemPrompt,
    createdAt = createdAt,
    updatedAt = updatedAt,
)
