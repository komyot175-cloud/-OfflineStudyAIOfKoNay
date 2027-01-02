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
import kotlinx.coroutines.withTimeoutOrNull
import org.nehuatl.llamacpp.LlamaHelper

class LocalAiEngine(private val context: Context) {

    data class SavedModel(val name: String, val uri: String)

    private val prefs = context.getSharedPreferences("offline_studyai_prefs", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val llmFlow = MutableSharedFlow<LlamaHelper.LLMEvent>(
        extraBufferCapacity = 128,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    private val llamaHelper = LlamaHelper(context.contentResolver, scope, llmFlow)

    private val _status = MutableStateFlow("No model selected")
    val status: StateFlow<String> = _status

    private val _isReady = MutableStateFlow(false)
    val isReady: StateFlow<Boolean> = _isReady

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading

    private val _savedModels = MutableStateFlow(loadModelList())
    val savedModels: StateFlow<List<SavedModel>> = _savedModels

    private var activeDeferred: CompletableDeferred<String>? = null
    private var activeOnToken: ((String) -> Unit)? = null
    private val outputBuffer = StringBuilder()

    init {
        scope.launch {
            llmFlow.collect { event ->
                when (event) {
                    is LlamaHelper.LLMEvent.Ongoing -> {
                        outputBuffer.append(event.word)
                        activeOnToken?.invoke(cleanOutput(outputBuffer.toString()))
                    }
                    is LlamaHelper.LLMEvent.Done -> {
                        val finalText = cleanOutput(outputBuffer.toString())
                        activeDeferred?.complete(finalText.ifBlank { "(No response — try again)" })
                        activeDeferred = null
                        activeOnToken = null
                    }
                    is LlamaHelper.LLMEvent.Error -> {
                        activeDeferred?.complete("AI Error: ${event.message}")
                        activeDeferred = null
                        activeOnToken = null
                    }
                    else -> {}
                }
            }
        }
        // Auto-reload last active model on app start
        if (savedModelUri().isNotBlank()) {
            loadSavedModel()
        }
    }

    private fun loadModelList(): List<SavedModel> {
        val raw = prefs.getString("saved_models_list", "") ?: ""
        if (raw.isBlank()) return emptyList()
        return raw.split("\n").mapNotNull { line ->
            val parts = line.split("|||", limit = 2)
            if (parts.size == 2 && parts[1].isNotBlank()) SavedModel(parts[0], parts[1]) else null
        }
    }

    private fun persistModelList(list: List<SavedModel>) {
        val serialized = list.joinToString("\n") { "${it.name}|||${it.uri}" }
        prefs.edit().putString("saved_models_list", serialized).apply()
        _savedModels.value = list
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
        val uriStr = uri.toString()
        val current = _savedModels.value.toMutableList()
        if (current.none { it.uri == uriStr || it.name == displayName }) {
            current.add(SavedModel(displayName, uriStr))
            persistModelList(current)
        }
        prefs.edit()
            .putString("model_uri", uriStr)
            .putString("model_name", displayName)
            .apply()
        loadSavedModel()
    }

    fun switchToSavedModel(model: SavedModel) {
        prefs.edit()
            .putString("model_uri", model.uri)
            .putString("model_name", model.name)
            .apply()
        loadSavedModel()
    }

    fun removeSavedModel(model: SavedModel) {
        val next = _savedModels.value.filterNot { it.uri == model.uri }
        persistModelList(next)
    }

    fun loadSavedModel() {
        val uriString = savedModelUri()
        val name = savedModelName()
        if (uriString.isBlank()) {
            _status.value = "No model selected"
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

    private fun wrapWithChatTemplate(prompt: String): String {
        val name = savedModelName().lowercase()
        return when {
            name.contains("gemma") ->
                "<start_of_turn>user\n$prompt<end_of_turn>\n<start_of_turn>model\n"
            name.contains("qwen") ->
                "<|im_start|>user\n$prompt<|im_end|>\n<|im_start|>assistant\n"
            else ->
                "User: $prompt\nAssistant: "
        }
    }

    private fun cleanOutput(raw: String): String {
        return raw
            .replace("<end_of_turn>", "")
            .replace("<|im_end|>", "")
            .replace("<|endoftext|>", "")
            .trim()
    }

    suspend fun ask(
        prompt: String,
        onToken: (String) -> Unit = {}
    ): String {
        if (!_isReady.value) return "Model is not loaded yet (Settings → Select .gguf Model)."
        outputBuffer.clear()
        val deferred = CompletableDeferred<String>()
        activeDeferred = deferred
        activeOnToken = onToken
        llamaHelper.predict(wrapWithChatTemplate(prompt))
        val result = withTimeoutOrNull(45_000L) {
            deferred.await()
        }
        activeDeferred = null
        activeOnToken = null
        return result ?: cleanOutput(outputBuffer.toString())
            .ifBlank { "Timed out (45s). Please try a shorter question or Qwen 3.5 4B." }
    }
}
