package com.omnilive.app.core

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.omnilive.app.model.AppConfigStore
import com.omnilive.app.model.ConversationHistoryStore
import com.omnilive.app.model.ProviderCatalog
import com.omnilive.app.model.QuickPresetStore
import com.omnilive.app.model.UserMemoryStore
import com.omnilive.app.model.VoiceItem
import com.omnilive.app.providers.MossLiveAdapter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Clean MVVM ViewModel for OmniLive v3.1.0:
 * Survives configuration changes and centralizes stores, SessionCoordinator (UDF),
 * dynamic voice list StateFlow, and protocol debug log buffer.
 */
class OmniViewModel(app: Application) : AndroidViewModel(app) {

    val configStore = AppConfigStore(app)
    val historyStore = ConversationHistoryStore(app)
    val presetStore = QuickPresetStore(app)
    val memoryStore = UserMemoryStore(app)

    val coordinator = SessionCoordinator(
        onPersistSession = { session -> historyStore.saveOrUpdate(session) }
    )

    val uiState: StateFlow<OmniCallUiState> = coordinator.state
    val effects: SharedFlow<UiEffect> = coordinator.effects

    private val _mossVoices = MutableStateFlow(ProviderCatalog.byId("moss_live").defaultVoices)
    val mossVoices: StateFlow<List<VoiceItem>> = _mossVoices.asStateFlow()

    val debugLogs = mutableListOf<String>()

    init {
        syncProviderFromStore()
        refreshMossVoices(silent = true)
    }

    fun syncProviderFromStore() {
        val pid = configStore.activeProviderId
        val cfg = configStore.getSettings(pid)
        coordinator.syncProvider(pid, cfg.model, configStore.phoneControlEnabled)
    }

    fun updateMossVoices(voices: List<VoiceItem>) {
        if (voices.isNotEmpty()) _mossVoices.value = voices
    }

    fun refreshMossVoices(silent: Boolean, onDone: ((Int) -> Unit)? = null) {
        val cfg = configStore.getSettings("moss_live")
        viewModelScope.launch(Dispatchers.IO) {
            val fetched = MossLiveAdapter.fetchVoices(cfg.apiBaseUrl, cfg.apiKey)
            withContext(Dispatchers.Main) {
                if (fetched.isNotEmpty()) _mossVoices.value = fetched
                if (!silent) onDone?.invoke(fetched.size)
            }
        }
    }

    fun appendLog(dir: String, event: String, summary: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val line = "[$ts] ${dir.uppercase()} $event: ${summary.take(180)}"
        Log.i("OmniLive", line)
        synchronized(debugLogs) {
            debugLogs.add(line)
            if (debugLogs.size > 240) debugLogs.removeAt(0)
        }
    }
}
