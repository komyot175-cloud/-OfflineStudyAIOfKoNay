package com.offline.studyai

import android.content.Context
import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.nehuatl.llamacpp.LlamaHelper

class LocalAiEngine(private val context: Context) {

    private val prefs = context.getSharedPreferences("offline_studyai_prefs", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val llmFlow = MutableSharedFlow<LlamaHelper.LLMEvent>(
        extraBufferCapacity = 128,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    private val llamaHelper = LlamaHelper(context.contentResolver, scope, llmFlow)

    private val _status = MutableStateFlow("Model မရွေးရသေးပါ")
    val status: StateFlow<String> = _status

    private val _isReady = MutableStateFlow(false)
    val isReady: StateFlow<Boolean> = _isReady

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading

    private var activeDeferred: CompletableDeferred<String>? = null
    private val outputBuffer = StringBuilder()

    init {
        scope.launch {
            llmFlow.collect { event ->
                when (event) {
                    is LlamaHelper.LLMEvent.Ongoing -> {
                        outputBuffer.append(event.word)
                    }
                    is LlamaHelper.LLMEvent.Done -> {
                        activeDeferred?.complete(outputBuffer.toString().trim())
                        activeDeferred = null
                    }
                    is LlamaHelper.LLMEvent.Error -> {
                        activeDeferred?.complete("AI Error: ${event.message}")
                        activeDeferred = null
                    }
                    else -> {}
                }
            }
        }
    }

    fun savedModelName(): String = prefs.getString("model_name", "") ?: ""
    fun savedModelUri(): String = prefs.getString("model_uri", "") ?: ""

    fun saveAndLoadModel(uri: Uri, displayName: String) {
        try {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (_: Exception) {
        }
        prefs.edit()
            .putString("model_uri", uri.toString())
            .putString("model_name", displayName)
            .apply()
        loadSavedModel()
    }

    fun loadSavedModel() {
        val uriString = savedModelUri()
        val name = savedModelName()
        if (uriString.isBlank()) {
            _status.value = "Model မရွေးရသေးပါ"
            _isReady.value = false
            return
        }
        if (_isLoading.value) return

        _isLoading.value = true
        _isReady.value = false
        _status.value = "Loading $name..."

        scope.launch {
            tryLoad(uriString, name, useMmap = false)
        }
    }

    private fun tryLoad(uriString: String, name: String, useMmap: Boolean) {
        llamaHelper.load(
            path = uriString,
            contextLength = 2048,
            useMmap = useMmap,
            loaded = {
                _isLoading.value = false
                _isReady.value = true
                _status.value = "✅ Ready: $name"
            },
            failed = { reason ->
                if (!useMmap) {
                    tryLoad(uriString, name, useMmap = true)
                } else {
                    _isLoading.value = false
                    _isReady.value = false
                    _status.value = "❌ Load failed: $reason"
                }
            }
        )
    }

    suspend fun ask(prompt: String): String {
        if (!_isReady.value) return "Model မဖွင့်ရသေးပါ (Settings → Select .gguf Model)"
        outputBuffer.clear()
        val deferred = CompletableDeferred<String>()
        activeDeferred = deferred
        llamaHelper.predict(prompt)
        return deferred.await()
    }
}
