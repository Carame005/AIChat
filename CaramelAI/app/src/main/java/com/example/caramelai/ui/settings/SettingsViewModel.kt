package com.example.caramelai.ui.settings

import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.caramelai.core.logging.AppLogger
import com.example.caramelai.core.logging.LogCategory
import com.example.caramelai.data.remote.KnownLlmModel
import com.example.caramelai.data.remote.LlmClient
import com.example.caramelai.data.remote.LlmModels
import com.example.caramelai.data.settings.AppLanguage
import com.example.caramelai.data.settings.AppSettings
import com.example.caramelai.data.settings.SettingsRepository
import com.example.caramelai.domain.ConnectionChecker
import com.example.caramelai.domain.ConnectionResult
import com.example.caramelai.domain.ReplyLength
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

data class SettingsTextState(
    val baseUrl: String = "",
    val apiKey: String = "",
    val userName: String = "",
    val globalBehavior: String = "",
    val intenseSystemPrefix: String = "",
    val intensePostHistory: String = "",
    val seeded: Boolean = false,
)

data class ModelOptionUi(
    val model: KnownLlmModel,
    val availableOnServer: Boolean,
)

class SettingsViewModel(
    private val settingsRepository: SettingsRepository,
    private val connectionChecker: ConnectionChecker,
    private val llmClient: LlmClient,
    private val logger: AppLogger = AppLogger.noop(),
) : ViewModel() {
    val settings: StateFlow<AppSettings> = settingsRepository.settings
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), AppSettings())

    private val _text = MutableStateFlow(SettingsTextState())
    val text: StateFlow<SettingsTextState> = _text.asStateFlow()

    private val _testing = MutableStateFlow(false)
    val testing: StateFlow<Boolean> = _testing.asStateFlow()

    private val _refreshingModels = MutableStateFlow(false)
    val refreshingModels: StateFlow<Boolean> = _refreshingModels.asStateFlow()

    private val _modelOptions = MutableStateFlow(
        LlmModels.known.map { ModelOptionUi(it, availableOnServer = false) },
    )
    val modelOptions: StateFlow<List<ModelOptionUi>> = _modelOptions.asStateFlow()

    private val _serverModelIds = MutableStateFlow<Set<String>?>(null)
    val serverModelIds: StateFlow<Set<String>?> = _serverModelIds.asStateFlow()

    private val _events = MutableSharedFlow<SettingsEvent>()
    val events: SharedFlow<SettingsEvent> = _events.asSharedFlow()

    private var textPersistJob: Job? = null

    init {
        viewModelScope.launch {
            // Read from DataStore directly — never seed from stateIn's placeholder defaults.
            val current = settingsRepository.settings.first()
            _text.update { existing ->
                if (existing.seeded) {
                    existing
                } else {
                    SettingsTextState(
                        baseUrl = current.baseUrl,
                        apiKey = current.apiKey,
                        userName = current.userName,
                        globalBehavior = current.globalBehavior,
                        intenseSystemPrefix = current.intenseSystemPrefix,
                        intensePostHistory = current.intensePostHistory,
                        seeded = true,
                    )
                }
            }
            refreshAvailableModels()
        }
    }

    fun updateBaseUrl(value: String) = updateText { it.copy(baseUrl = value) }
    fun updateApiKey(value: String) = updateText { it.copy(apiKey = value) }
    fun updateUserName(value: String) = updateText { it.copy(userName = value) }
    fun updateGlobalBehavior(value: String) = updateText { it.copy(globalBehavior = value) }
    fun updateIntenseSystemPrefix(value: String) =
        updateText { it.copy(intenseSystemPrefix = value) }
    fun updateIntensePostHistory(value: String) =
        updateText { it.copy(intensePostHistory = value) }

    fun selectModel(modelId: String) {
        viewModelScope.launch {
            settingsRepository.update { it.copy(modelId = modelId) }
        }
    }

    fun setLanguage(language: AppLanguage) {
        viewModelScope.launch {
            settingsRepository.update { it.copy(language = language) }
            // AppCompat recreates the Activity once with the new locale.
            AppLanguage.apply(language)
        }
    }

    /** Sets the reply-length preset and syncs [AppSettings.maxTokens] to its default. */
    fun setReplyLength(length: ReplyLength) {
        viewModelScope.launch {
            settingsRepository.update {
                it.copy(replyLength = length, maxTokens = length.maxTokens)
            }
        }
    }

    fun refreshAvailableModels() {
        viewModelScope.launch { refreshAvailableModelsInternal() }
    }

    private suspend fun refreshAvailableModelsInternal() {
        textPersistJob?.cancel()
        persistTextDraft()
        _refreshingModels.value = true
        val draft = _text.value
        val baseUrl = draft.baseUrl.ifBlank { settings.value.baseUrl }
        val apiKey = draft.apiKey.ifBlank { settings.value.apiKey }
        val result = llmClient.listModels(baseUrl, apiKey)
        result
            .onSuccess { ids ->
                val idSet = ids.toSet()
                _serverModelIds.value = idSet
                val options = LlmModels.known.map { known ->
                    val remoteId = idSet.firstOrNull { remote -> matchesModelId(known.id, remote) }
                    ModelOptionUi(
                        model = if (remoteId != null) known.copy(id = LlmModels.normalizeId(remoteId)) else known,
                        availableOnServer = remoteId != null,
                    )
                }
                _modelOptions.value = options
                val selected = LlmModels.normalizeId(settingsRepository.settings.first().modelId)
                val selectedAvailable = options.any { it.model.id == selected && it.availableOnServer }
                if (!selectedAvailable) {
                    options.firstOrNull { it.availableOnServer }?.let { fallback ->
                        settingsRepository.update { it.copy(modelId = fallback.model.id) }
                    }
                } else if (selected != settingsRepository.settings.first().modelId) {
                    // Migrate stored "*.gguf" ids to router stems.
                    settingsRepository.update { it.copy(modelId = selected) }
                }
            }
            .onFailure {
                _serverModelIds.value = emptySet()
                _modelOptions.value = LlmModels.known.map {
                    ModelOptionUi(it, availableOnServer = false)
                }
            }
        _refreshingModels.value = false
    }

    private fun matchesModelId(knownId: String, remoteId: String): Boolean {
        val knownStem = knownId.substringAfterLast('/').removeSuffix(".gguf")
        val remoteStem = remoteId.substringAfterLast('/').removeSuffix(".gguf")
        return knownStem == remoteStem
    }

    private fun updateText(transform: (SettingsTextState) -> SettingsTextState) {
        _text.update { transform(it).copy(seeded = true) }
        textPersistJob?.cancel()
        textPersistJob = viewModelScope.launch {
            delay(250)
            persistTextDraft()
        }
    }

    private suspend fun persistTextDraft() {
        val draft = _text.value
        if (!draft.seeded) return
        settingsRepository.update {
            it.copy(
                baseUrl = draft.baseUrl,
                apiKey = draft.apiKey,
                userName = draft.userName,
                globalBehavior = draft.globalBehavior,
                intenseSystemPrefix = draft.intenseSystemPrefix,
                intensePostHistory = draft.intensePostHistory,
            )
        }
    }

    fun update(transform: (AppSettings) -> AppSettings) {
        viewModelScope.launch {
            settingsRepository.update(transform)
        }
    }

    fun resetGenerationDefaults() {
        viewModelScope.launch {
            val defaults = AppSettings.defaults()
            settingsRepository.update {
                it.copy(
                    temperature = defaults.temperature,
                    topP = defaults.topP,
                    topK = defaults.topK,
                    minP = defaults.minP,
                    repeatPenalty = defaults.repeatPenalty,
                    dryMultiplier = defaults.dryMultiplier,
                    dryBase = defaults.dryBase,
                    dryAllowedLength = defaults.dryAllowedLength,
                    dryPenaltyLastN = defaults.dryPenaltyLastN,
                    xtcProbability = defaults.xtcProbability,
                    xtcThreshold = defaults.xtcThreshold,
                    repeatLastN = defaults.repeatLastN,
                    replyLength = defaults.replyLength,
                    maxTokens = defaults.maxTokens,
                    contextSize = defaults.contextSize,
                )
            }
        }
    }

    fun testConnection() {
        viewModelScope.launch {
            textPersistJob?.cancel()
            persistTextDraft()
            _testing.value = true
            when (val result = connectionChecker.check()) {
                is ConnectionResult.Ok -> {
                    refreshAvailableModelsInternal()
                    _events.emit(SettingsEvent.ConnectionOk(result.detail))
                }
                is ConnectionResult.Failed ->
                    _events.emit(SettingsEvent.ConnectionFailed(result.message))
            }
            _testing.value = false
        }
    }

    override fun onCleared() {
        textPersistJob?.cancel()
        val startedAt = SystemClock.elapsedRealtime()
        runBlocking {
            withContext(Dispatchers.IO) {
                persistTextDraft()
            }
        }
        val elapsedMs = SystemClock.elapsedRealtime() - startedAt
        logger.d(LogCategory.UI, "onCleared", fields = mapOf("ms" to elapsedMs))
        if (elapsedMs > SLOW_CLEAR_MS) {
            logger.w(LogCategory.UI, "onCleared.blocked", fields = mapOf("ms" to elapsedMs))
        }
        super.onCleared()
    }

    sealed interface SettingsEvent {
        data class ConnectionOk(val detail: String) : SettingsEvent
        data class ConnectionFailed(val message: String) : SettingsEvent
    }
}

private const val SLOW_CLEAR_MS = 50L
