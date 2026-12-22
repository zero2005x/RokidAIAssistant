// SPDX-License-Identifier: Apache-2.0
package com.example.rokidglasses.viewmodel

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import android.util.Log
import androidx.core.app.ActivityCompat
import androidx.core.content.edit
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.rokidcommon.Constants
import com.example.rokidcommon.protocol.AiStreamPayload
import com.example.rokidcommon.protocol.ConnectionState
import com.example.rokidcommon.protocol.MarkdownCleaner
import com.example.rokidcommon.protocol.Message
import com.example.rokidcommon.protocol.MessageType
import com.example.rokidcommon.protocol.GlassesDisplayConfig
import com.example.rokidglasses.R
import com.example.rokidglasses.sdk.CameraMode
import com.example.rokidglasses.sdk.CxrServiceManager
import com.example.rokidglasses.sdk.UnifiedCameraManager
import com.example.rokidglasses.service.BluetoothClientState
import com.example.rokidglasses.service.BluetoothSppClient
import com.example.rokidglasses.service.photo.GlassesCameraManager
import com.example.rokidglasses.service.photo.ImageCompressor
import com.example.rokidglasses.service.photo.PhotoTransferProtocol
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.ByteArrayOutputStream
import java.io.IOException

data class GlassesUiState(
    val displayConfig: GlassesDisplayConfig = GlassesDisplayConfig(),
    val isConnected: Boolean = false,
    val isListening: Boolean = false,
    val isProcessing: Boolean = false,
    val displayText: String = "",
    val hintText: String = "",
    val connectionState: ConnectionState = ConnectionState.DISCONNECTED,
    val userTranscript: String = "",
    val aiResponse: String = "",
    // Pagination for long text
    val currentPage: Int = 0,
    val totalPages: Int = 1,
    val isPaginated: Boolean = false,
    // More of the answer is still arriving
    val isStreaming: Boolean = false,
    // The answer on screen grew line by line, so it is anchored to the top instead of centred
    val isStreamedAnswer: Boolean = false,
    // Streamed answer whose first text still has to be drawn, see GlassesViewModel.onAnswerDrawn
    val undrawnStreamId: String? = null,
    // Bluetooth related
    val bluetoothState: BluetoothClientState = BluetoothClientState.DISCONNECTED,
    val connectedDeviceName: String? = null,
    val availableDevices: List<BluetoothDevice> = emptyList(),
    // CXR connected phone name (to help identify correct SPP device)
    val cxrConnectedPhoneName: String? = null,
    // Photo capture state
    val isCapturingPhoto: Boolean = false,
    val photoTransferProgress: Float = 0f,
    // Gemini Live mode state
    val isLiveModeActive: Boolean = false,
    val liveTranscription: String = ""
)

/**
 * Glasses ViewModel
 * 
 * New Architecture:
 * 1. Glasses record -> Collect PCM data
 * 2. Recording ends -> Send via Bluetooth SPP to phone
 * 3. Phone processes AI -> Returns result
 * 4. Glasses display result
 */
class GlassesViewModel(
    private val context: Context
) : ViewModel() {
    
    companion object {
        private const val TAG = "GlassesViewModel"
        // Max characters per page for glasses display
        private const val MAX_CHARS_PER_PAGE = 120
        private const val MAX_AUDIO_BUFFER_BYTES = 4 * 1024 * 1024
    }
    
    private val displayPrefs = context.getSharedPreferences("glasses_display", Context.MODE_PRIVATE)
    private val _uiState = MutableStateFlow(GlassesUiState(
        displayConfig = GlassesDisplayConfig.fromJson(displayPrefs.getString("config", null))
            ?: GlassesDisplayConfig(),
        displayText = context.getString(R.string.say_hey_rokid),
        hintText = context.getString(R.string.tap_touchpad_record)
    ))
    val uiState: StateFlow<GlassesUiState> = _uiState.asStateFlow()
    
    // Store full AI response for pagination
    private var fullAiResponse: String = ""
    private var responsePages: List<String> = emptyList()
    private var measuredPagination: ((String) -> List<String>)? = null

    /** An answer that is arriving as [MessageType.AI_STREAM_DELTA]s. */
    private class AnswerStream(val id: String) {
        val raw = StringBuilder()
        var nextSeq = 0
        var shown = false
    }

    private var answerStream: AnswerStream? = null
    // The wearer moved on from this stream; whatever else it sends is not shown.
    private var dismissedStreamId: String? = null

    /** The first text of an answer, from the moment it is in the UI state until it is drawn. */
    private class UndrawnAnswer(val streamId: String, val seq: Int, val recordingEndedAt: Long)

    // When the wearer finished asking; used up by the first text of the answer.
    private var recordingEndedAt: Long? = null
    private var undrawnAnswer: UndrawnAnswer? = null

    /** The renderer reports its actual remaining size after status and hint rows are laid out. */
    fun updateTextLayout(paginate: (String) -> List<String>) {
        measuredPagination = paginate
        if (fullAiResponse.isEmpty() || _uiState.value.isProcessing ||
            _uiState.value.displayText !in responsePages) return
        val oldOffset = responsePages.take(_uiState.value.currentPage).sumOf { it.length }
        responsePages = paginate(fullAiResponse)
        val page = pageAt(oldOffset)
        _uiState.update { it.copy(currentPage = page, totalPages = responsePages.size,
            isPaginated = responsePages.size > 1, displayText = responsePages[page],
            hintText = pageHint(page, it.isStreaming)) }
    }

    /** The page that contains the character at [offset], or the last page if the text is shorter. */
    private fun pageAt(offset: Int): Int {
        var end = 0
        val page = responsePages.indexOfFirst { part ->
            end += part.length
            end > offset
        }
        return if (page >= 0) page else responsePages.lastIndex
    }

    private fun pageHint(page: Int, streaming: Boolean): String {
        val hasMore = page < responsePages.lastIndex
        return context.getString(when {
            streaming && hasMore -> R.string.more_marker
            streaming -> R.string.ai_thinking
            hasMore -> R.string.swipe_for_more
            else -> R.string.tap_continue
        })
    }
    
    private var audioRecord: AudioRecord? = null
    private var recordingJob: Job? = null
    
    // Bluetooth SPP client - connects to phone
    private val bluetoothClient = BluetoothSppClient(context, viewModelScope)
    
    // Camera manager for photo capture
    // Glasses use Camera2 API to directly access local camera (no longer using CXR-M SDK)
    // CXR-M SDK is for phone side to remotely control glasses camera
    private var cameraManager: UnifiedCameraManager? = null
    
    // CXR-S SDK service manager (for communication with phone)
    private var cxrServiceManager: CxrServiceManager? = null
    
    // Photo transfer protocol
    private var photoTransferProtocol: PhotoTransferProtocol? = null
    
    // Audio buffer - collects recording data
    private val audioBuffer = ByteArrayOutputStream()
    
    // ========== Gemini Live Mode Related ==========
    
    // Live mode activation status (notified by phone)
    private var isLiveModeActive = false
    
    // Real-time video streaming job (~1fps camera frame capture and send to phone)
    private var videoStreamingJob: Job? = null
    
    // Video streaming frame rate control (milliseconds)
    private val videoFrameIntervalMs = 1000L  // ~1fps
    
    // Video streaming JPEG compression quality (0-100)
    private val videoFrameQuality = 50
    
    init {
        initializeBluetooth()
        initializeCamera()
        initializeCxrService()
    }
    
    /**
     * Initialize CXR-S SDK service (Glasses Side)
     * Used to receive messages and commands from phone side
     */
    private fun initializeCxrService() {
        try {
            initializeCxrServiceOrThrow()
        } catch (e: Exception) {
            Log.e(TAG, "CXR-S service could not be initialized", e)
        } catch (e: LinkageError) {
            // The SDK's native library is missing on this device; the glasses app
            // still works over Bluetooth SPP, so degrade instead of crashing init.
            Log.e(TAG, "CXR-S SDK native library unavailable", e)
        }
    }

    private fun initializeCxrServiceOrThrow() {
        if (CxrServiceManager.isSdkAvailable()) {
            cxrServiceManager = CxrServiceManager.getInstance()
            val initialized = cxrServiceManager?.initialize() == true
            Log.d(TAG, "CXR-S Service initialized: $initialized")
            
            if (initialized) {
                // Listen for connection state
                viewModelScope.launch {
                    cxrServiceManager?.connectionState?.collect { state ->
                        when (state) {
                            is CxrServiceManager.ConnectionState.Connected -> {
                                Log.d(TAG, "CXR connected to: ${state.deviceName}")
                                // Store CXR-connected phone name for SPP device selection
                                _uiState.update { it.copy(cxrConnectedPhoneName = state.deviceName) }
                            }
                            is CxrServiceManager.ConnectionState.Disconnected -> {
                                Log.d(TAG, "CXR disconnected")
                                _uiState.update { it.copy(cxrConnectedPhoneName = null) }
                            }
                        }
                    }
                }
            }
        } else {
            Log.w(TAG, "CXR-S SDK not available")
        }
    }
    
    private fun initializeCamera() {
        viewModelScope.launch {
            // Glasses directly use Camera2 API (no longer depends on CXR-M SDK)
            // CXR-M SDK camera functionality is for phone side to remotely control glasses camera
            cameraManager = UnifiedCameraManager(
                context = context,
                preferredMode = CameraMode.CAMERA2  // Use local Camera2 API directly
            )
            
            val result = cameraManager?.initialize()
            
            if (result?.isSuccess == true) {
                val cameraType = cameraManager?.getCameraTypeName() ?: "Unknown"
                Log.d(TAG, "Camera manager initialized: $cameraType")
            } else {
                Log.w(TAG, "Camera manager initialization failed: ${result?.exceptionOrNull()?.message}")
            }
        }
    }
    
    private var displayMetrics: com.example.rokidcommon.protocol.GlassesDisplayMetrics? = null

    fun updateDisplayMetrics(metrics: com.example.rokidcommon.protocol.GlassesDisplayMetrics) {
        displayMetrics = metrics
        sendDisplayMetrics()
    }

    private fun sendDisplayMetrics() {
        val metrics = displayMetrics ?: return
        if (_uiState.value.isConnected) viewModelScope.launch {
            bluetoothClient.sendMessage(Message(type = MessageType.DISPLAY_METRICS, payload = metrics.toJson()))
        }
    }

    private fun initializeBluetooth() {
        // Listen to Bluetooth connection state
        viewModelScope.launch {
            bluetoothClient.connectionState.collect { state ->
                Log.d(TAG, "Bluetooth state changed: $state")
                val connectionState = when (state) {
                    BluetoothClientState.DISCONNECTED -> ConnectionState.DISCONNECTED
                    BluetoothClientState.CONNECTING -> ConnectionState.CONNECTING
                    BluetoothClientState.CONNECTED -> ConnectionState.CONNECTED
                }
                
                _uiState.update { it.copy(
                    bluetoothState = state,
                    connectionState = connectionState,
                    isConnected = state == BluetoothClientState.CONNECTED,
                    displayText = when (state) {
                        BluetoothClientState.DISCONNECTED -> context.getString(R.string.not_connected)
                        BluetoothClientState.CONNECTING -> context.getString(R.string.connecting_status)
                        BluetoothClientState.CONNECTED -> context.getString(R.string.connected_ready)
                    },
                    hintText = when (state) {
                        BluetoothClientState.DISCONNECTED -> context.getString(R.string.please_connect_phone)
                        BluetoothClientState.CONNECTING -> context.getString(R.string.please_wait)
                        BluetoothClientState.CONNECTED -> context.getString(R.string.tap_touchpad_start)
                    }
                ) }
                if (state == BluetoothClientState.CONNECTED) sendDisplayMetrics() else discardPartialAnswer()
            }
        }
        
        // Listen to connected device name
        viewModelScope.launch {
            bluetoothClient.connectedDeviceName.collect { name ->
                _uiState.update { it.copy(connectedDeviceName = name) }
            }
        }
        
        // Listen to messages from phone
        viewModelScope.launch {
            bluetoothClient.messageFlow.collect { message ->
                handlePhoneMessage(message)
            }
        }
        
        // Get paired devices
        refreshPairedDevices()
    }
    
    /**
     * Refresh paired devices list
     */
    fun refreshPairedDevices() {
        val devices = bluetoothClient.getPairedDevices()
        _uiState.update { it.copy(availableDevices = devices) }
        Log.d(TAG, "Found ${devices.size} paired devices")
    }
    
    /**
     * Connect to specified device
     */
    fun connectToDevice(device: BluetoothDevice) {
        Log.d(TAG, "Connecting to device: ${device.name}")
        bluetoothClient.connect(device)
    }
    
    /**
     * Disconnect Bluetooth connection
     */
    fun disconnectBluetooth() {
        bluetoothClient.disconnect()
    }
    
    fun startRecording() {
        // Check if connected
        if (_uiState.value.bluetoothState != BluetoothClientState.CONNECTED) {
            _uiState.update { it.copy(
                displayText = context.getString(R.string.please_connect_phone),
                hintText = context.getString(R.string.select_paired_device)
            ) }
            return
        }
        
        if (_uiState.value.isListening) return
        
        // Clear audio buffer and reset pagination
        synchronized(audioBuffer) { audioBuffer.reset() }
        dismissAnswerStream()
        resetPagination()
        
        _uiState.update { it.copy(
            isListening = true,
            displayText = context.getString(R.string.listening),
            hintText = context.getString(R.string.tap_stop_recording),
            userTranscript = "",
            aiResponse = ""
        ) }
        
        Log.d(TAG, "Start recording")
        
        // Check RECORD_AUDIO permission before proceeding
        if (ActivityCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            Log.e(TAG, "RECORD_AUDIO permission not granted")
            _uiState.update { it.copy(
                displayText = context.getString(R.string.mic_permission_required),
                isListening = false
            ) }
            return
        }
        
        // Notify phone that recording started
        viewModelScope.launch {
            bluetoothClient.sendVoiceStart()
        }
        
        // Start recording
        recordingJob = viewModelScope.launch(Dispatchers.IO) {
            var localRecorder: AudioRecord? = null
            try {
                val bufferSize = AudioRecord.getMinBufferSize(
                    Constants.AUDIO_SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                
                // Verify permission again before AudioRecord initialization
                if (ActivityCompat.checkSelfPermission(
                        context,
                        Manifest.permission.RECORD_AUDIO
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    Log.e(TAG, "RECORD_AUDIO permission lost during initialization")
                    withContext(Dispatchers.Main) {
                        _uiState.update { it.copy(
                            displayText = context.getString(R.string.mic_permission_required),
                            isListening = false
                        ) }
                    }
                    return@launch
                }
                
                val recorder = AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    Constants.AUDIO_SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSize
                )
                localRecorder = recorder
                audioRecord = recorder
                
                // Verify AudioRecord was initialized successfully
                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    Log.e(TAG, "AudioRecord initialization failed")
                    withContext(Dispatchers.Main) {
                        _uiState.update { it.copy(
                            displayText = "Failed to initialize microphone",
                            isListening = false
                        ) }
                    }
                    return@launch
                }
                
                recorder.startRecording()
                Log.d(TAG, "AudioRecord started recording")
                
                val buffer = ByteArray(Constants.AUDIO_BUFFER_SIZE)
                
                while (isActive && _uiState.value.isListening) {
                    val readSize = recorder.read(buffer, 0, buffer.size)
                    if (readSize > 0) {
                        synchronized(audioBuffer) {
                            if (audioBuffer.size() <= MAX_AUDIO_BUFFER_BYTES - readSize) {
                                audioBuffer.write(buffer, 0, readSize)
                            } else {
                                throw IOException("Recording exceeded the maximum duration")
                            }
                        }
                    }
                }
                
                Log.d(TAG, "Recording ended, collected ${audioBuffer.size()} bytes")
                
            } catch (e: SecurityException) {
                Log.e(TAG, "Microphone permission error", e)
                withContext(Dispatchers.Main) {
                    _uiState.update { it.copy(
                        displayText = context.getString(R.string.mic_permission_required),
                        isListening = false
                    ) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Recording failed", e)
                withContext(Dispatchers.Main) {
                    _uiState.update { it.copy(
                        displayText = context.getString(R.string.error_prefix, e.message ?: ""),
                        isListening = false
                    ) }
                }
            } finally {
                if (audioRecord === localRecorder) audioRecord = null
                try {
                    if (localRecorder?.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        localRecorder?.stop()
                    }
                } catch (e: IllegalStateException) {
                    Log.w(TAG, "AudioRecord stop failed (already stopped or invalid state)", e)
                }
                try {
                    localRecorder?.release()
                } catch (e: Exception) {
                    Log.w(TAG, "AudioRecord release failed", e)
                }
            }
        }
    }
    
    fun stopRecording() {
        recordingEndedAt = SystemClock.elapsedRealtime()
        _uiState.update { it.copy(
            isListening = false,
            isProcessing = true,
            displayText = context.getString(R.string.sending_audio),
            hintText = context.getString(R.string.please_wait)
        ) }
        
        Log.d(TAG, "Stop recording, sending audio to phone")
        
        // Send audio via Bluetooth to phone for processing
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val activeRecording = recordingJob
                recordingJob = null
                activeRecording?.cancelAndJoin()

                // Get recording data
                val audioData: ByteArray
                synchronized(audioBuffer) {
                    audioData = audioBuffer.toByteArray()
                    audioBuffer.reset()
                }
                
                Log.d(TAG, "Audio data size: ${audioData.size} bytes")
                
                if (audioData.isEmpty()) {
                    withContext(Dispatchers.Main) {
                        _uiState.update { it.copy(
                            isProcessing = false,
                            displayText = context.getString(R.string.no_voice_detected),
                            hintText = context.getString(R.string.please_try_again)
                        ) }
                    }
                    return@launch
                }
                
                // Send audio data to phone
                withContext(Dispatchers.Main) {
                    _uiState.update { it.copy(displayText = context.getString(R.string.sending)) }
                }
                
                val success = bluetoothClient.sendVoiceEnd(audioData)
                
                if (!success) {
                    withContext(Dispatchers.Main) {
                        _uiState.update { it.copy(
                            isProcessing = false,
                            displayText = context.getString(R.string.send_failed),
                            hintText = context.getString(R.string.reconnect_try_again)
                        ) }
                    }
                    return@launch
                }
                
                Log.d(TAG, "Audio sent to phone, waiting for processing result")
                
                // Update UI state, waiting for phone response
                withContext(Dispatchers.Main) {
                    _uiState.update { it.copy(
                        displayText = context.getString(R.string.waiting_phone),
                        hintText = context.getString(R.string.ai_thinking)
                    ) }
                }
                
                // Phone will update UI via handlePhoneMessage callback when done
                
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Error sending audio", e)
                withContext(Dispatchers.Main) {
                    _uiState.update { it.copy(
                        isProcessing = false,
                        displayText = context.getString(R.string.error_prefix, e.message ?: ""),
                        hintText = context.getString(R.string.please_try_again)
                    ) }
                }
            }
        }
    }
    
    fun toggleRecording() {
        if (_uiState.value.isListening) {
            stopRecording()
        } else {
            startRecording()
        }
    }
    
    /**
     * Handle message from phone
     */
    private fun handlePhoneMessage(message: Message) {
        Log.d(TAG, "Received from phone: ${message.type}, payload size: ${message.payload.orEmpty().length}")
        
        when (message.type) {
            MessageType.DISPLAY_METRICS -> sendDisplayMetrics()
            MessageType.SYSTEM_CONFIG -> {
                val config = GlassesDisplayConfig.fromJson(message.payload)
                if (config != null) {
                    displayPrefs.edit { putString("config", config.toJson()) }
                    _uiState.update { it.copy(displayConfig = config) }
                    measuredPagination = null
                    if (fullAiResponse.isNotEmpty() && _uiState.value.displayText in responsePages &&
                        !_uiState.value.isProcessing && !_uiState.value.isListening) {
                        responsePages = paginateText(fullAiResponse)
                        _uiState.update { it.copy(
                            currentPage = 0,
                            totalPages = responsePages.size,
                            isPaginated = responsePages.size > 1,
                            displayText = responsePages.firstOrNull().orEmpty()
                        ) }
                    }
                }
            }
            MessageType.AI_PROCESSING -> {
                _uiState.update { it.copy(
                    isProcessing = true,
                    displayText = message.payload ?: context.getString(R.string.processing)
                ) }
            }
            
            MessageType.USER_TRANSCRIPT -> {
                // User's speech recognized by phone
                _uiState.update { it.copy(
                    userTranscript = message.payload ?: "",
                    displayText = context.getString(R.string.you_said, message.payload ?: "")
                ) }
            }
            
            MessageType.AI_RESPONSE_TEXT -> {
                handleAiResponseText(message)
            }

            MessageType.AI_STREAM_DELTA -> {
                AiStreamPayload.fromJson(message.payload)?.let { handleStreamDelta(it) }
            }

            MessageType.AI_STREAM_END -> {
                AiStreamPayload.fromJson(message.payload)?.let { handleStreamEnd(it) }
            }
            
            MessageType.AI_RESPONSE_TTS -> {
                // Play AI voice
                message.binaryData?.let { audioData ->
                    playAudio(audioData)
                }
            }
            
            MessageType.AI_ERROR -> {
                // A failed answer is not an answer: none of it stays readable (ADR 0006).
                discardPartialAnswer()
                _uiState.update { it.copy(
                    isProcessing = false,
                    displayText = context.getString(R.string.error_prefix, message.payload ?: ""),
                    hintText = context.getString(R.string.please_try_again)
                ) }
            }
            
            MessageType.DISPLAY_TEXT -> {
                _uiState.update { it.copy(
                    displayText = message.payload ?: ""
                ) }
            }
            
            MessageType.DISPLAY_CLEAR -> {
                _uiState.update { it.copy(
                    displayText = "",
                    hintText = context.getString(R.string.tap_touchpad_start)
                ) }
            }
            
            MessageType.HEARTBEAT -> {
                viewModelScope.launch {
                    bluetoothClient.sendMessage(
                        Message(type = MessageType.HEARTBEAT_ACK)
                    )
                }
            }
            
            MessageType.CAPTURE_PHOTO -> {
                // Phone requested to capture photo
                Log.d(TAG, "Phone requested photo capture")
                captureAndSendPhoto()
            }
            
            // ========== Gemini Live Mode Message Handling ==========
            
            MessageType.LIVE_SESSION_START -> {
                // Phone started Live mode
                Log.d(TAG, "Live session started by phone")
                isLiveModeActive = true
                _uiState.update { it.copy(
                    isLiveModeActive = true,
                    displayText = "🎙️ Live mode activated",
                    hintText = "Real-time voice conversation...",
                    liveTranscription = ""
                ) }
                // Start real-time video streaming to phone
                startVideoStreaming()
            }
            
            MessageType.LIVE_SESSION_END -> {
                // Phone ended Live mode
                Log.d(TAG, "Live session ended by phone")
                isLiveModeActive = false
                stopVideoStreaming()
                _uiState.update { it.copy(
                    isLiveModeActive = false,
                    displayText = "Live mode ended",
                    hintText = context.getString(R.string.tap_touchpad_start),
                    liveTranscription = ""
                ) }
            }
            
            MessageType.LIVE_TRANSCRIPTION -> {
                // Real-time transcription text (user voice or AI response)
                val text = message.payload ?: ""
                Log.d(TAG, "Live transcription: $text")
                _uiState.update { it.copy(
                    liveTranscription = text,
                    displayText = text
                ) }
            }
            
            MessageType.PHOTO_ANALYSIS_RESULT -> {
                // Received photo analysis result from phone
                Log.d(TAG, "Photo analysis result: ${message.payload}")
                val analysisText = message.payload ?: context.getString(R.string.photo_analysis_no_result)
                
                // Clear capturing state and show result
                _uiState.update { it.copy(
                    isCapturingPhoto = false,
                    photoTransferProgress = 0f,
                    isProcessing = false
                ) }
                
                // Display the analysis result (with pagination)
                answerStream = null
                fullAiResponse = analysisText
                responsePages = paginateText(analysisText)
                val isPaginated = responsePages.size > 1
                val hintText = if (isPaginated) 
                    context.getString(R.string.swipe_left_right_pages)
                else 
                    context.getString(R.string.tap_touchpad_start)
                
                _uiState.update { it.copy(
                    displayText = responsePages[0],
                    hintText = hintText,
                    currentPage = 0,
                    totalPages = responsePages.size,
                    isPaginated = isPaginated,
                    isStreaming = false,
                    isStreamedAnswer = false
                ) }
            }
            
            MessageType.REMOTE_RECORD_START -> {
                // Phone requested glasses to start recording
                Log.d(TAG, "Remote recording start command from phone")
                if (!_uiState.value.isListening) {
                    startRecording()
                } else {
                    Log.d(TAG, "Already recording, ignoring remote start command")
                }
            }
            
            MessageType.REMOTE_RECORD_STOP -> {
                // Phone requested glasses to stop recording
                Log.d(TAG, "Remote recording stop command from phone")
                if (_uiState.value.isListening) {
                    stopRecording()
                } else {
                    Log.d(TAG, "Not recording, ignoring remote stop command")
                }
            }
            
            // HEARTBEAT_ACK is handled internally by BluetoothSppClient
            MessageType.HEARTBEAT_ACK -> { /* no-op */ }
            
            else -> { 
                Log.d(TAG, "Unhandled message type: ${message.type}")
            }
        }
    }
    
    /**
     * Handle AI response text message with pagination support
     */
    private fun handleAiResponseText(message: Message) {
        val responseText = message.payload ?: ""
        // A whole answer replaces a partial one; that one comes back complete with its end marker.
        answerStream = null
        fullAiResponse = responseText
        responsePages = paginateText(responseText)
        
        val isPaginated = responsePages.size > 1
        val displayText = if (responsePages.isNotEmpty()) responsePages[0] else responseText
        val hintText = if (isPaginated) {
            context.getString(R.string.swipe_for_more)
        } else {
            context.getString(R.string.tap_continue)
        }
        
        _uiState.update { it.copy(
            isProcessing = false,
            aiResponse = responseText,
            displayText = displayText,
            hintText = hintText,
            currentPage = 0,
            totalPages = responsePages.size,
            isPaginated = isPaginated,
            isStreaming = false,
            isStreamedAnswer = false
        ) }
    }

    /**
     * Adds a streamed chunk to the answer. The wearer stays on the page they are reading, and that
     * page only changes while it is the one being filled.
     */
    private fun handleStreamDelta(delta: AiStreamPayload) {
        if (isStreamDismissed(delta)) return
        if (delta.seq == 0 && answerStream?.id != delta.streamId) {
            resetPagination()
            answerStream = AnswerStream(delta.streamId)
        }
        // After a missing chunk the text would have a hole; the end marker carries all of it.
        val stream = answerStream?.takeIf { it.id == delta.streamId && it.nextSeq == delta.seq } ?: return
        stream.nextSeq++
        stream.raw.append(delta.text)

        val text = MarkdownCleaner.cleanPartial(stream.raw.toString())
        if (text.isEmpty() || _uiState.value.isCapturingPhoto) return
        // Something else took over the screen: leave it there until the answer is complete.
        if (stream.shown && !isAnswerOnScreen()) return

        responsePages = paginateGrowing(text)
        fullAiResponse = text
        stream.shown = true
        val page = _uiState.value.currentPage.coerceAtMost(responsePages.lastIndex)
        _uiState.update { it.copy(
            isProcessing = false,
            isStreaming = true,
            isStreamedAnswer = true,
            displayText = responsePages[page],
            hintText = pageHint(page, streaming = true),
            currentPage = page,
            totalPages = responsePages.size,
            isPaginated = responsePages.size > 1
        ) }
        awaitFirstDraw(delta)
    }

    /**
     * Has the renderer confirm when the first text of the answer to the last recording is on the
     * display. Later chunks, and answers nobody recorded a question for, are not timed.
     */
    private fun awaitFirstDraw(chunk: AiStreamPayload) {
        val endedAt = recordingEndedAt ?: return
        recordingEndedAt = null
        undrawnAnswer = UndrawnAnswer(chunk.streamId, chunk.seq, endedAt)
        _uiState.update { it.copy(undrawnStreamId = chunk.streamId) }
    }

    /** The renderer drew the first text of [streamId]; the phone keeps the time it took as a metric. */
    fun onAnswerDrawn(streamId: String) {
        val drawn = undrawnAnswer?.takeIf { it.streamId == streamId } ?: return
        val elapsedMs = SystemClock.elapsedRealtime() - drawn.recordingEndedAt
        undrawnAnswer = null
        _uiState.update { it.copy(undrawnStreamId = null) }
        viewModelScope.launch {
            bluetoothClient.sendMessage(Message.aiStreamShown(streamId, drawn.seq, elapsedMs))
        }
    }

    /** Replaces the streamed text with the complete answer, keeping the reading position. */
    private fun handleStreamEnd(end: AiStreamPayload) {
        if (isStreamDismissed(end)) return
        val stream = answerStream
        if (stream?.id != end.streamId || !stream.shown || !isAnswerOnScreen()) {
            handleAiResponseText(Message.aiResponseText(end.text))
            awaitFirstDraw(end)
            return
        }
        answerStream = null
        val offset = responsePages.take(_uiState.value.currentPage).sumOf { it.length }
        fullAiResponse = end.text
        responsePages = paginateText(end.text)
        val page = pageAt(offset)
        _uiState.update { it.copy(
            isStreaming = false,
            aiResponse = end.text,
            displayText = responsePages[page],
            // The marker stays until the wearer swipes: a longer hint could wrap and reflow the page.
            hintText = if (page < responsePages.lastIndex) context.getString(R.string.more_marker)
                else pageHint(page, streaming = false),
            currentPage = page,
            totalPages = responsePages.size,
            isPaginated = responsePages.size > 1
        ) }
    }

    private fun isStreamDismissed(chunk: AiStreamPayload): Boolean {
        // An answer to the previous question must not cover up the recording of the next one.
        if (_uiState.value.isListening) dismissedStreamId = chunk.streamId
        return chunk.streamId == dismissedStreamId
    }

    private fun isAnswerOnScreen(): Boolean = _uiState.value.let {
        !it.isProcessing && it.displayText == responsePages.getOrNull(it.currentPage)
    }

    /** The wearer moved on: the rest of the answer that is still arriving is ignored. */
    private fun dismissAnswerStream() {
        answerStream?.let { dismissedStreamId = it.id }
        answerStream = null
    }

    /** The answer will not be completed, so the part that arrived is removed. */
    private fun discardPartialAnswer() {
        if (answerStream == null) return
        answerStream = null
        resetPagination()
    }

    /**
     * Paginates text that only grows at its end. Full pages are settled and kept as they are, so
     * they cannot flicker and are not measured again for every chunk.
     */
    private fun paginateGrowing(text: String): List<String> {
        val settled = responsePages.dropLast(1)
        val settledText = settled.joinToString("")
        if (settled.isEmpty() || !text.startsWith(settledText)) return paginateText(text)
        val rest = text.substring(settledText.length)
        return if (rest.isEmpty()) settled else settled + paginateText(rest)
    }

    private fun playAudio(audioData: ByteArray) {
        // TODO: Use AudioTrack to play audio
        Log.d(TAG, "Playing audio: ${audioData.size} bytes")
    }
    
    /** Paginate conservatively for the chosen viewport without dropping punctuation. */
    private fun paginateText(text: String): List<String> {
        if (text.isEmpty()) return listOf("")
        measuredPagination?.let { return it(text) }
        val config = _uiState.value.displayConfig.normalized()
        val areaRatio = (config.widthPercent / 88f) * (config.heightPercent / 78f)
        val fontRatio = 22f / config.fontSizeSp
        val maxChars = (MAX_CHARS_PER_PAGE * areaRatio * fontRatio * fontRatio)
            .toInt().coerceIn(8, 160)
        val pages = mutableListOf<String>()
        var start = 0
        while (start < text.length) {
            // Before the first layout pass, constrain explicit line breaks too.
            var hardEnd = minOf(start + maxChars, text.length)
            var newlines = 0
            for (i in start until hardEnd) {
                if (text[i] == '\n' && ++newlines >= 3) { hardEnd = i + 1; break }
            }
            if (hardEnd < text.length && Character.isHighSurrogate(text[hardEnd - 1])) hardEnd--
            val window = text.substring(start, hardEnd)
            val natural = window.indexOfLast { it.isWhitespace() || it in "，。！？、,.;:" }
            val end = if (hardEnd < text.length && natural >= maxChars / 2) {
                start + natural + 1
            } else hardEnd
            pages.add(text.substring(start, end))
            start = end
        }
        return pages
    }
    
    /**
     * Navigate to next page (swipe down)
     */
    fun nextPage() {
        val currentState = _uiState.value
        if (currentState.isPaginated && currentState.currentPage < currentState.totalPages - 1) {
            val newPage = currentState.currentPage + 1
            _uiState.update { it.copy(
                currentPage = newPage,
                displayText = responsePages.getOrElse(newPage) { "" },
                hintText = pageHint(newPage, it.isStreaming)
            ) }
        }
    }
    
    /**
     * Navigate to previous page (swipe up)
     */
    fun previousPage() {
        val currentState = _uiState.value
        if (currentState.isPaginated && currentState.currentPage > 0) {
            val newPage = currentState.currentPage - 1
            _uiState.update { it.copy(
                currentPage = newPage,
                displayText = responsePages.getOrElse(newPage) { "" },
                hintText = pageHint(newPage, it.isStreaming)
            ) }
        }
    }
    
    /**
     * Dismiss pagination and return to normal state
     */
    fun dismissPagination() {
        dismissAnswerStream()
        resetPagination()
        _uiState.update { it.copy(
            displayText = context.getString(R.string.tap_touchpad_start),
            hintText = context.getString(R.string.tap_touchpad_record)
        ) }
    }
    
    /**
     * Reset pagination state (when starting new conversation)
     */
    private fun resetPagination() {
        fullAiResponse = ""
        responsePages = emptyList()
        undrawnAnswer = null
        _uiState.update { it.copy(
            currentPage = 0,
            totalPages = 1,
            isPaginated = false,
            isStreaming = false,
            isStreamedAnswer = false,
            undrawnStreamId = null
        ) }
    }

    override fun onCleared() {
        super.onCleared()
        recordingJob?.let { job ->
            runBlocking { job.cancelAndJoin() }
        }
        recordingJob = null
        videoStreamingJob?.cancel()
        bluetoothClient.disconnect()
        cameraManager?.release()
        cxrServiceManager?.release()
    }
    
    // ==================== Live Mode: Real-time Video Streaming ====================
    
    /**
     * Start real-time video streaming
     * Captures camera frames at ~1fps, compresses to JPEG and sends to phone via Bluetooth,
     * which then forwards to GeminiLiveService's WebSocket.
     *
     * Notes:
     * - Requires CAMERA permission
     * - Uses Camera2 API (UnifiedCameraManager)
     * - JPEG compression quality reduced to 50% to reduce Bluetooth bandwidth
     * - Errors won't interrupt streaming, only logged
     */
    private fun startVideoStreaming() {
        if (videoStreamingJob?.isActive == true) {
            Log.w(TAG, "Video streaming already active")
            return
        }
        
        if (cameraManager == null) {
            Log.w(TAG, "Camera not available for video streaming")
            return
        }
        
        Log.d(TAG, "Starting Live mode video streaming (~1fps, quality=$videoFrameQuality)")
        
        videoStreamingJob = viewModelScope.launch(Dispatchers.IO) {
            while (isActive && isLiveModeActive) {
                try {
                    // Capture one camera frame
                    val rawImageData = cameraManager?.capturePhoto()
                    
                    if (rawImageData != null) {
                        // Compress to low-quality JPEG to reduce transfer size (video frames use smaller dimensions)
                        val compressedFrame = withContext(Dispatchers.Default) {
                            ImageCompressor.compressForTransfer(
                                rawImageData,
                                targetWidth = 640,
                                targetHeight = 480,
                                quality = videoFrameQuality
                            )
                        }
                        
                        Log.d(TAG, "Video frame captured: ${compressedFrame.size} bytes")
                        
                        // Send VIDEO_FRAME message to phone via Bluetooth
                        bluetoothClient.sendMessage(
                            Message(
                                type = MessageType.VIDEO_FRAME,
                                binaryData = compressedFrame
                            )
                        )
                    } else {
                        Log.w(TAG, "Failed to capture video frame")
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error capturing video frame", e)
                }
                
                // Wait until next frame (~1fps)
                delay(videoFrameIntervalMs)
            }
            
            Log.d(TAG, "Video streaming loop ended")
        }
    }
    
    /**
     * Stop real-time video streaming
     */
    private fun stopVideoStreaming() {
        videoStreamingJob?.cancel()
        videoStreamingJob = null
        Log.d(TAG, "Video streaming stopped")
    }
    
    // ==================== Photo Capture ====================
    
    /**
     * Capture photo and send to phone for AI analysis.
     * Triggered by camera key press or voice command.
     */
    fun captureAndSendPhoto() {
        if (_uiState.value.isCapturingPhoto) {
            Log.w(TAG, "Photo capture already in progress")
            return
        }
        
        if (_uiState.value.bluetoothState != BluetoothClientState.CONNECTED) {
            Log.w(TAG, "Not connected to phone")
            _uiState.update { it.copy(
                displayText = context.getString(R.string.bluetooth_not_connected),
                hintText = context.getString(R.string.connect_phone_first)
            ) }
            return
        }
        
        viewModelScope.launch {
            try {
                _uiState.update { it.copy(
                    isCapturingPhoto = true,
                    isProcessing = true,
                    displayText = context.getString(R.string.capturing_photo),
                    hintText = context.getString(R.string.please_wait_short)
                ) }
                
                // Step 1: Capture photo
                val cameraType = cameraManager?.getCameraTypeName() ?: "Unknown"
                Log.d(TAG, "Capturing photo using: $cameraType")
                val rawImageData = cameraManager?.capturePhoto()
                
                if (rawImageData == null) {
                    val cameraState = cameraManager?.cameraState?.value
                    Log.e(TAG, "Failed to capture photo. Camera state: $cameraState")
                    _uiState.update { it.copy(
                        isCapturingPhoto = false,
                        isProcessing = false,
                        displayText = context.getString(R.string.capture_failed),
                        hintText = context.getString(R.string.capture_failed_hint)
                    ) }
                    return@launch
                }
                
                Log.d(TAG, "Photo captured: ${rawImageData.size} bytes using $cameraType")
                
                // Step 2: Compress photo
                _uiState.update { it.copy(displayText = context.getString(R.string.compressing_photo)) }
                val compressedData = withContext(Dispatchers.Default) {
                    ImageCompressor.compressForTransfer(rawImageData)
                }
                Log.d(TAG, "Compressed: ${rawImageData.size} -> ${compressedData.size} bytes")
                
                // Step 3: Send to phone
                _uiState.update { it.copy(
                    displayText = context.getString(R.string.transferring_photo),
                    photoTransferProgress = 0f
                ) }
                
                photoTransferProtocol = bluetoothClient.createPhotoTransferProtocol { current, total ->
                    val progress = current.toFloat() / total
                    _uiState.update { it.copy(photoTransferProgress = progress) }
                }
                
                val result = photoTransferProtocol?.sendPhoto(compressedData)
                
                result?.fold(
                    onSuccess = { stats ->
                        Log.d(TAG, "Photo transfer complete: $stats")
                        _uiState.update { it.copy(
                            isCapturingPhoto = false,
                            displayText = context.getString(R.string.photo_sent_waiting_ai),
                            hintText = context.getString(R.string.please_wait_short)
                        ) }
                        // Phone will send AI response via Bluetooth
                    },
                    onFailure = { error ->
                        Log.e(TAG, "Photo transfer failed", error)
                        _uiState.update { it.copy(
                            isCapturingPhoto = false,
                            isProcessing = false,
                            displayText = context.getString(R.string.transfer_failed, error.message ?: ""),
                            hintText = context.getString(R.string.please_retry)
                        ) }
                    }
                )
                
            } catch (e: Exception) {
                Log.e(TAG, "Photo capture error", e)
                _uiState.update { it.copy(
                    isCapturingPhoto = false,
                    isProcessing = false,
                    displayText = context.getString(R.string.error_message, e.message ?: ""),
                    hintText = context.getString(R.string.please_retry)
                ) }
            }
        }
    }
    
    /**
     * ViewModel Factory
     */
    class Factory(private val context: Context) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            if (modelClass.isAssignableFrom(GlassesViewModel::class.java)) {
                return GlassesViewModel(context.applicationContext) as T
            }
            throw IllegalArgumentException("Unknown ViewModel class")
        }
    }
}
