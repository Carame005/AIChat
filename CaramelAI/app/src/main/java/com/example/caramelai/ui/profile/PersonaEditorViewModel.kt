package com.example.caramelai.ui.profile

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.caramelai.R
import com.example.caramelai.data.db.PersonaEntity
import com.example.caramelai.data.settings.SettingsRepository
import com.example.caramelai.domain.PersonaRepository
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class PersonaEditorUiState(
    val id: String = "",
    val name: String = "",
    val avatarUri: String? = null,
    val description: String = "",
    val isDefault: Boolean = false,
    val loaded: Boolean = false,
    val isDirty: Boolean = false,
)

class PersonaEditorViewModel(
    application: Application,
    private val personaId: String,
    private val personaRepository: PersonaRepository,
    private val settingsRepository: SettingsRepository,
) : AndroidViewModel(application) {
    private val _uiState = MutableStateFlow(PersonaEditorUiState(id = personaId))
    val uiState: StateFlow<PersonaEditorUiState> = _uiState.asStateFlow()

    private var savedSnapshot: PersonaEditorUiState? = null
    private var hydrateFromDb = true

    private val _events = MutableSharedFlow<EditorEvent>()
    val events: SharedFlow<EditorEvent> = _events.asSharedFlow()

    val settings = settingsRepository.settings
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    init {
        viewModelScope.launch {
            val defaultId = settingsRepository.settings.first().defaultPersonaId
            personaRepository.observeById(personaId).collect { persona ->
                if (persona != null && hydrateFromDb) {
                    val mapped = PersonaEditorUiState(
                        id = persona.id,
                        name = persona.name,
                        avatarUri = persona.avatarUri,
                        description = persona.description,
                        isDefault = defaultId == persona.id,
                        loaded = true,
                        isDirty = false,
                    )
                    savedSnapshot = mapped
                    _uiState.value = mapped
                }
            }
        }
    }

    fun updateName(value: String) = edit { it.copy(name = value.take(20)) }
    fun updateAvatarUri(value: String?) = edit { it.copy(avatarUri = value) }
    fun updateDescription(value: String) = edit { it.copy(description = value.take(750)) }
    fun updateDefault(value: Boolean) = edit { it.copy(isDefault = value) }

    fun appendChip(text: String) {
        edit {
            val spacer = if (it.description.isBlank() || it.description.endsWith(" ")) "" else " "
            it.copy(description = (it.description + spacer + text).take(750))
        }
    }

    fun save() {
        viewModelScope.launch {
            val state = _uiState.value
            if (state.name.isBlank()) {
                _events.emit(
                    EditorEvent.Error(
                        getApplication<Application>().getString(R.string.editor_name_required),
                    ),
                )
                return@launch
            }
            hydrateFromDb = false
            personaRepository.save(
                PersonaEntity(
                    id = state.id,
                    name = state.name.trim(),
                    avatarUri = state.avatarUri,
                    description = state.description.trim(),
                ),
            )
            val currentDefault = settingsRepository.settings.first().defaultPersonaId
            when {
                state.isDefault -> settingsRepository.update { it.copy(defaultPersonaId = state.id) }
                currentDefault == state.id && !state.isDefault ->
                    settingsRepository.update { it.copy(defaultPersonaId = null) }
            }
            savedSnapshot = state.copy(isDirty = false, loaded = true)
            _uiState.update { it.copy(isDirty = false) }
            hydrateFromDb = true
            _events.emit(EditorEvent.Saved)
        }
    }

    fun delete() {
        viewModelScope.launch {
            personaRepository.delete(personaId)
            val currentDefault = settingsRepository.settings.first().defaultPersonaId
            if (currentDefault == personaId) {
                settingsRepository.update { it.copy(defaultPersonaId = null) }
            }
            _events.emit(EditorEvent.Deleted)
        }
    }

    private fun edit(transform: (PersonaEditorUiState) -> PersonaEditorUiState) {
        _uiState.update { current ->
            val next = transform(current)
            next.copy(isDirty = savedSnapshot?.contentEquals(next) != true)
        }
    }

    private fun PersonaEditorUiState.contentEquals(other: PersonaEditorUiState): Boolean =
        name == other.name &&
            avatarUri == other.avatarUri &&
            description == other.description &&
            isDefault == other.isDefault

    sealed interface EditorEvent {
        data object Saved : EditorEvent
        data object Deleted : EditorEvent
        data class Error(val message: String) : EditorEvent
    }
}
