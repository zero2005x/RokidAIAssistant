// SPDX-License-Identifier: Apache-2.0
package io.github.zero2005x.glassesaicompanion.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import com.example.rokidcommon.Constants
import com.example.rokidcommon.protocol.AiStreamShownPayload
import com.example.rokidcommon.protocol.MarkdownCleaner
import com.example.rokidcommon.protocol.Message
import com.example.rokidcommon.protocol.MessageType
import com.example.rokidcommon.protocol.GlassesDisplayConfig
import com.example.rokidcommon.protocol.photo.PhotoTransferState
import io.github.zero2005x.glassesaicompanion.BuildConfig
import io.github.zero2005x.glassesaicompanion.MainActivity
import io.github.zero2005x.glassesaicompanion.R
import io.github.zero2005x.glassesaicompanion.data.AiProvider
import io.github.zero2005x.glassesaicompanion.data.ApiSettings
import io.github.zero2005x.glassesaicompanion.data.AvailableModels
import io.github.zero2005x.glassesaicompanion.data.SettingsRepository
import io.github.zero2005x.glassesaicompanion.data.db.ConversationRepository
import io.github.zero2005x.glassesaicompanion.data.db.AppDatabase
import io.github.zero2005x.glassesaicompanion.data.db.RecordingRepository
import io.github.zero2005x.glassesaicompanion.data.db.RoutingMetricSource
import io.github.zero2005x.glassesaicompanion.data.db.RoutingMetricsRecorder
import io.github.zero2005x.glassesaicompanion.service.ai.AiServiceFactory
import io.github.zero2005x.glassesaicompanion.service.ai.AiServiceProvider
import io.github.zero2005x.glassesaicompanion.service.ai.DecisionRouter
import io.github.zero2005x.glassesaicompanion.service.ai.RoutedReply
import io.github.zero2005x.glassesaicompanion.data.db.MessageRole
import io.github.zero2005x.glassesaicompanion.service.ai.GeminiLiveSession
import io.github.zero2005x.glassesaicompanion.service.cxr.CxrGlassesBridge
import io.github.zero2005x.glassesaicompanion.service.cxr.CxrHost
import io.github.zero2005x.glassesaicompanion.service.cxr.createCxrGlassesBridge
import io.github.zero2005x.glassesaicompanion.service.stt.SttProvider
import io.github.zero2005x.glassesaicompanion.service.stt.SttService
import io.github.zero2005x.glassesaicompanion.service.stt.SttServiceFactory
import io.github.zero2005x.glassesaicompanion.data.toSttCredentials
import io.github.zero2005x.glassesaicompanion.service.ServiceBridge.notifyApiKeyMissing
import io.github.zero2005x.glassesaicompanion.service.photo.PhotoData
import io.github.zero2005x.glassesaicompanion.service.photo.PhotoRepository
import io.github.zero2005x.glassesaicompanion.service.photo.ReceivedPhoto
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.channels.Channel

/**
 * Phone AI Service
 * Receives voice commands from glasses, processes AI computation, returns results
 * 
 * Architecture:
 * 1. Glasses record -> Send audio via Bluetooth to phone
 * 2. Phone performs speech recognition (Gemini API)
 * 3. Phone performs AI conversation (Gemini API)
 * 4. Phone sends results back to glasses via Bluetooth for display
 */
class PhoneAIService : Service() {
    
    companion object {
        private const val TAG = "PhoneAIService"

        // Fast Gemini model used for the development fallback and as the speech fallback.
        private const val GEMINI_FLASH_MODEL = "gemini-3.8-flash"
    }
    
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    
    // AI service (supports multiple providers)
    // Hot-swapped from the settings collector while other coroutines read them:
    // @Volatile gives visibility guarantees for the swap.
    @Volatile
    private var aiService: AiServiceProvider? = null
    private val decisionRouter = DecisionRouter()
    
    // Speech recognition service (may differ from chat service)
    @Volatile
    private var speechService: AiServiceProvider? = null
    
    // Dedicated STT service (for specialized STT providers like Deepgram, Azure, etc.)
    @Volatile
    private var sttService: SttService? = null
    
    // TTS service
    private var ttsService: TextToSpeechService? = null
    
    // Bluetooth manager (legacy SPP connection)
    private var bluetoothManager: BluetoothSppManager? = null
    
    // Optional CXR-M SDK integration (GitHub flavor only; no-op in the Play flavor)
    private var cxrBridge: CxrGlassesBridge? = null
    private var pendingCxrInit: kotlinx.coroutines.Job? = null
    // True when the glasses app takes photos over the SPP link, so the SDK link is not needed
    private var companionCamera = false
    // True when the connected glasses advertise incremental answer streaming in DISPLAY_METRICS
    private var companionStreaming = false
    // Number of the newest voice question; an older one that is still being answered no longer
    // speaks or streams to the glasses, but its answer is still saved and shown on the phone.
    private val latestVoiceQuestion = AtomicLong()
    // The answer being streamed to the glasses, until they report that its first text is visible
    @Volatile
    private var answerTiming: AnswerTiming? = null

    // Gemini Live session (real-time bidirectional voice)
    private var liveSession: GeminiLiveSession? = null
    
    // Collector jobs for the current Live session; cancelled before a new
    // session starts so events are never forwarded multiple times.
    private val liveSessionJobs = mutableListOf<Job>()
    
    // Photo repository for managing received photos
    private var photoRepository: PhotoRepository? = null
    
    // Conversation repository for persisting voice conversations
    private var conversationRepository: ConversationRepository? = null
    
    // Recording repository for saving glasses recordings
    private var recordingRepository: RecordingRepository? = null

    // On-device routing metrics (never uploaded; exported only by the user as CSV)
    private var routingMetrics: RoutingMetricsRecorder? = null
    // ID of the in-flight glasses recording, so the saved row correlates with the ID
    // handed to the caller when recording started.
    private var pendingGlassesRecordingId: String? = null
    
    // Current voice conversation ID (for grouping voice interactions)
    private var currentVoiceConversationId: String? = null
    private val conversationSessionMutex = Mutex()
    
    // Track recording IDs currently being processed to prevent duplicate transcription
    private val processingRecordingIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    
    override fun onCreate() {
        super.onCreate()
        initializeServices()
        startForeground(Constants.NOTIFICATION_ID, createNotification())
        
        // Notify UI service has started (immediate state update)
        ServiceBridge.updateServiceState(true)
    }
    
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
    }
    
    override fun onBind(intent: Intent?): IBinder? = null
    
    override fun onDestroy() {
        super.onDestroy()
        
        // Notify UI service has stopped (immediate state update)
        ServiceBridge.updateServiceState(false)
        // Clear process-wide bridge state so a stale "connected" status does
        // not survive the service restart
        ServiceBridge.reset()
        
        serviceScope.cancel()
        liveSession?.release()
        liveSession = null
        bluetoothManager?.disconnect()
        cxrBridge?.release()
        ttsService?.shutdown()
        sttService?.release()
    }
    
    private fun initializeServices() {
        Log.d(TAG, "Initializing services...")
        
        try {
            // Get settings
            val settingsRepository = SettingsRepository.getInstance(this)
            val settings = settingsRepository.getSettings()
            
            // Initialize conversation repository for persisting voice conversations
            conversationRepository = ConversationRepository.getInstance(this)

            // Drop routing metrics past their 60-day retention at every service start
            routingMetrics = RoutingMetricsRecorder(AppDatabase.getInstance(this).routingMetricDao())
            serviceScope.launch {
                try {
                    routingMetrics?.pruneExpired()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to prune routing metrics", e)
                }
            }

            // Create or get the current voice conversation session
            serviceScope.launch {
                ensureVoiceConversationSession(settings)
            }
            
            // Validate model and provider compatibility
            val validatedSettings = validateAndCorrectSettings(settings)
            
            // Use factory to create AI service
            aiService = createAiService(validatedSettings)
            Log.d(TAG, "AI service created: ${aiService != null}")
            
            // Set speech recognition service (prefer providers supporting STT)
            speechService = createSpeechService(validatedSettings)
            Log.d(TAG, "Speech service created: ${speechService != null}")
            
            // Create dedicated STT service if a specialized provider is selected
            sttService = createSttService(validatedSettings)
            Log.d(TAG, "Dedicated STT service created: ${sttService != null}, provider: ${validatedSettings.sttProvider}")
            
            Log.d(TAG, "Using AI provider: ${validatedSettings.aiProvider}, model: ${validatedSettings.aiModelId}")
            
            // Monitor settings changes
            serviceScope.launch {
                settingsRepository.settingsFlow.distinctUntilChangedBy { it.copy(
                    glassesDisplayConfig = GlassesDisplayConfig(),
                    glassesDisplayMetrics = null,
                    decisionBackend = io.github.zero2005x.glassesaicompanion.data.DecisionBackend.JEV,
                    decisionGeminiModel = GEMINI_FLASH_MODEL,
                    decisionOpenaiModel = "gpt-6-luna",
                    decisionRoutingEnabled = false,
                    jevApiKey = "",
                    layaBaseUrl = "",
                    layaApiKey = "",
                    fastRoutingModel = null,
                    balancedRoutingModel = null,
                    qualityRoutingModel = null
                ) }.collect { newSettings ->
                    Log.d(TAG, "Settings changed, updating services...")
                    val validatedNewSettings = validateAndCorrectSettings(newSettings)
                    // Build replacements first, then swap and release the old STT
                    // client so its sockets/threads are not leaked on every change
                    val newAiService = createAiService(validatedNewSettings)
                    val newSpeechService = createSpeechService(validatedNewSettings)
                    val newSttService = createSttService(validatedNewSettings)
                    val oldSttService = sttService
                    aiService = newAiService
                    speechService = newSpeechService
                    sttService = newSttService
                    oldSttService?.release()
                    
                    // Handle Live mode transitions
                    handleLiveModeTransition(validatedNewSettings)
                    
                    Log.d(TAG, "Services updated: ${validatedNewSettings.aiProvider}, STT: ${validatedNewSettings.sttProvider}")
                }
            }
            
            // Initialize TTS
            ttsService = TextToSpeechService(this)
            Log.d(TAG, "TTS service initialized")
            
        } catch (e: Exception) {
            Log.e(TAG, "Error initializing AI services, but continuing with Bluetooth", e)
        }
        
        // Initialize Bluetooth manager (independent of AI services)
        try {
            bluetoothManager = BluetoothSppManager(this, serviceScope)
            
            // Start listening for Bluetooth connections (only if permission granted)
            if (bluetoothManager?.hasBluetoothPermission() == true) {
                bluetoothManager?.startListening()
                Log.d(TAG, "Bluetooth manager started listening")
            } else {
                Log.w(TAG, "Bluetooth permission not granted, waiting for permission")
            }
            
            // Monitor Bluetooth connection state
            serviceScope.launch {
                try {
                    bluetoothManager?.connectionState?.collect { state ->
                        Log.d(TAG, "Bluetooth state: $state")
                        ServiceBridge.updateBluetoothState(state)
                        
                        // Update notification
                        updateNotification(state)
                        
                        pendingCxrInit?.cancel()
                        companionCamera = false
                        companionStreaming = false
                        // Negotiate the companion transport before initializing the legacy CXR path.
                        if (state == BluetoothConnectionState.CONNECTED) {
                            val applied = SettingsRepository.getInstance(this@PhoneAIService)
                                .getSettings().glassesDisplayConfig.normalized()
                            bluetoothManager?.sendMessage(Message(
                                type = MessageType.SYSTEM_CONFIG,
                                payload = applied.toJson()
                            ))
                            bluetoothManager?.sendMessage(Message(type = MessageType.DISPLAY_METRICS))
                            val device = bluetoothManager?.connectedDevice
                            pendingCxrInit = serviceScope.launch {
                                kotlinx.coroutines.delay(3000)
                                if (!companionCamera && device != null &&
                                    bluetoothManager?.connectionState?.value == BluetoothConnectionState.CONNECTED &&
                                    bluetoothManager?.connectedDevice == device) cxrBridge?.onSppConnected(device)
                            }
                        } else {
                            cxrBridge?.onSppDisconnected()
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error in Bluetooth state collector", e)
                }
            }
            
            // Monitor connected device name
            serviceScope.launch {
                try {
                    bluetoothManager?.connectedDeviceName?.collect { name ->
                        Log.d(TAG, "Connected device name: $name")
                        ServiceBridge.updateConnectedDeviceName(name)
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error in device name collector", e)
                }
            }
            
            // Listen for messages from glasses
            serviceScope.launch {
                try {
                    bluetoothManager?.messageFlow?.collect { message ->
                        handleGlassesMessage(message)
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error in message flow collector", e)
                }
            }
            
            // Initialize photo repository
            photoRepository = PhotoRepository(this, serviceScope)
            
            // Initialize recording repository for saving glasses recordings
            recordingRepository = RecordingRepository.getInstance(this)
            
            // Listen for received photos from glasses
            serviceScope.launch {
                try {
                    bluetoothManager?.receivedPhoto?.collect { receivedPhoto ->
                        handleReceivedPhoto(receivedPhoto)
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error in received photo collector", e)
                }
            }
            
            // Monitor photo transfer state
            serviceScope.launch {
                try {
                    bluetoothManager?.photoTransferState?.collect { state ->
                        handlePhotoTransferState(state)
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error in photo transfer state collector", e)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error initializing Bluetooth manager", e)
        }
        
        // Listen for send-to-glasses requests from text chat
        serviceScope.launch {
            ServiceBridge.sendToGlassesFlow.collect { message ->
                Log.d(TAG, "Forwarding message to glasses: type=${message.type}")
                bluetoothManager?.sendMessage(message)
            }
        }

        // Listen for capture photo requests from UI
        serviceScope.launch {
            ServiceBridge.capturePhotoFlow.collect {
                Log.d(TAG, "Capture photo request from UI")
                requestGlassesToCapturePhoto()
            }
        }
        
        // Listen for connection control requests from UI
        serviceScope.launch {
            ServiceBridge.startListeningFlow.collect {
                Log.d(TAG, "Start listening request from UI")
                bluetoothManager?.let { manager ->
                    // Restart Bluetooth listening
                    manager.stopListening()
                    kotlinx.coroutines.delay(300) // Wait for socket cleanup
                    if (manager.hasBluetoothPermission()) {
                        manager.startListening()
                        Log.d(TAG, "Bluetooth listening restarted")
                    }
                }
            }
        }
        
        serviceScope.launch {
            ServiceBridge.disconnectFlow.collect {
                Log.d(TAG, "Disconnect request from UI")
                bluetoothManager?.disconnect(restartListening = true)
            }
        }
        
        // Listen for transcription requests from UI (phone recordings)
        serviceScope.launch {
            try {
                ServiceBridge.transcribeRecordingFlow.collect { request ->
                    Log.d(TAG, "Transcription request received: ${request.recordingId}")
                    processPhoneRecording(request.recordingId, request.filePath)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error in transcription request collector", e)
            }
        }
        
        // Listen for glasses recording start requests from UI
        serviceScope.launch {
            try {
                ServiceBridge.startGlassesRecordingFlow.collect { recordingId ->
                    Log.d(TAG, "Glasses recording start command: $recordingId")
                    pendingGlassesRecordingId = recordingId
                    bluetoothManager?.sendMessage(
                        Message(type = MessageType.REMOTE_RECORD_START, payload = recordingId)
                    )
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error in glasses recording start collector", e)
            }
        }
        
        // Listen for glasses recording stop requests from UI
        serviceScope.launch {
            try {
                ServiceBridge.stopGlassesRecordingFlow.collect {
                    Log.d(TAG, "Glasses recording stop command")
                    bluetoothManager?.sendMessage(
                        Message(type = MessageType.REMOTE_RECORD_STOP)
                    )
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error in glasses recording stop collector", e)
            }
        }
        
        // Initialize CXR-M SDK (for Rokid glasses photo capture)
        initializeCxrSdk()
    }
    
    /**
     * Request glasses to capture and send photo via SPP
     */
    private suspend fun requestGlassesToCapturePhoto() {
        if (bluetoothManager?.connectionState?.value != BluetoothConnectionState.CONNECTED) {
            Log.w(TAG, "Cannot capture photo: not connected to glasses")
            return
        }
        
        // Check API key before sending capture command (provider-agnostic)
        val settingsRepository = SettingsRepository.getInstance(this)
        val apiKey = settingsRepository.getSettings().getCurrentApiKey()
        if (apiKey.isBlank()) {
            Log.e(TAG, "API key is not configured, aborting photo capture")
            // Notify UI to show API key warning dialog
            notifyApiKeyMissing()
            // Also send error message to glasses
            bluetoothManager?.sendMessage(Message.aiError(getString(R.string.api_key_not_configured)))
            return
        }
        
        Log.d(TAG, "Sending CAPTURE_PHOTO command to glasses")
        bluetoothManager?.sendMessage(Message(type = MessageType.CAPTURE_PHOTO))
    }
    
    /** Host callbacks for the flavor-specific CXR integration. */
    private val cxrHost = object : CxrHost {
        override val context get() = this@PhoneAIService
        override val scope get() = serviceScope
        override suspend fun sendToGlasses(message: Message) {
            bluetoothManager?.sendMessage(message)
        }
        override suspend fun onPhotoCaptured(photoData: ByteArray) {
            handleCxrPhotoResult(photoData)
        }
        override val companionCamera get() = this@PhoneAIService.companionCamera
        override suspend fun requestCompanionPhoto() {
            requestGlassesToCapturePhoto()
        }
    }

    /**
     * Start the optional CXR-M SDK integration (AI key events, remote photo capture).
     * The Play flavor ships a no-op bridge.
     */
    private fun initializeCxrSdk() {
        cxrBridge = createCxrGlassesBridge(cxrHost).also { it.start() }
    }
    /**
     * Handle photo captured via CXR SDK
     */
    private suspend fun handleCxrPhotoResult(photoData: ByteArray) {
        try {
            Log.d(TAG, "Processing CXR photo: ${photoData.size} bytes")
            
            // Create a ReceivedPhoto object
            val receivedPhoto = ReceivedPhoto(
                data = photoData,
                timestamp = System.currentTimeMillis(),
                transferTimeMs = 0  // Direct capture, no transfer time
            )
            
            // Process the photo
            handleReceivedPhoto(receivedPhoto)
            
        } catch (e: Exception) {
            Log.e(TAG, "Failed to process CXR photo", e)
            bluetoothManager?.sendMessage(Message.aiError(getString(R.string.photo_process_failed, e.message ?: "")))
        }
    }
    
    private suspend fun handleGlassesMessage(message: Message) {
        Log.d(TAG, "Received message from glasses: ${message.type}")
        
        when (message.type) {
            MessageType.DISPLAY_METRICS -> {
                val metrics = com.example.rokidcommon.protocol.GlassesDisplayMetrics.fromJson(message.payload)
                if (metrics != null) {
                    SettingsRepository.getInstance(this).updateGlassesDisplayMetrics(metrics)
                    companionStreaming = com.example.rokidcommon.protocol.GlassesDisplayMetrics.supportsTextStreaming(message.payload)
                    if (com.example.rokidcommon.protocol.GlassesDisplayMetrics.supportsSppCamera(message.payload)) {
                        companionCamera = true
                        pendingCxrInit?.cancel()
                        cxrBridge?.onSppDisconnected()
                        Log.d(TAG, "Companion camera transport: SPP; streaming=$companionStreaming; display ${metrics.widthPx}x${metrics.heightPx}")
                    }
                }
            }
            MessageType.VOICE_END -> {
                // Voice input ended, audio data is in binaryData
                message.binaryData?.let { audioData ->
                    Log.d(TAG, "Processing voice data: ${audioData.size} bytes")
                    
                    // If Live mode is active, audio is already streamed in real-time.
                    // VOICE_END only signals end-of-turn for the live session.
                    if (liveSession != null && liveSession?.sessionState?.value == GeminiLiveSession.SessionState.ACTIVE) {
                        Log.d(TAG, "Live mode active, signaling end of turn")
                        liveSession?.endOfTurn()
                    } else {
                        // Dispatch to a separate coroutine so the Bluetooth message
                        // collector is not blocked for the duration of STT + chat + TTS
                        serviceScope.launch { processVoiceData(audioData) }
                    }
                }
            }
            MessageType.VOICE_START -> {
                Log.d(TAG, "Voice recording started on glasses")
                
                // In Live mode, audio is streamed in real-time — no STT step needed
                if (liveSession != null && liveSession?.sessionState?.value == GeminiLiveSession.SessionState.ACTIVE) {
                    Log.d(TAG, "Live mode active, audio streams directly to Gemini")
                    return
                }

                silenceCurrentAnswer()

                // Check STT service availability before allowing recording
                if (sttService == null && speechService == null) {
                    Log.e(TAG, "STT service not available - API key not configured")
                    val errorMsg = getString(R.string.service_not_ready)
                    bluetoothManager?.sendMessage(Message.aiError(errorMsg))
                    ServiceBridge.emitConversation(Message(
                        type = MessageType.AI_ERROR,
                        payload = errorMsg
                    ))
                    notifyApiKeyMissing()
                    return
                }
                
                // Notify phone UI
                ServiceBridge.emitConversation(Message(
                    type = MessageType.AI_PROCESSING,
                    payload = getString(R.string.glasses_recording)
                ))
            }
            MessageType.VOICE_CANCEL -> silenceCurrentAnswer()
            MessageType.AI_STREAM_SHOWN ->
                AiStreamShownPayload.fromJson(message.payload)?.let { answerTiming?.onShown(it) }
            MessageType.HEARTBEAT -> {
                bluetoothManager?.sendMessage(Message(type = MessageType.HEARTBEAT_ACK))
            }
            // Receive real-time video frames from glasses and forward to Gemini Live Session
            MessageType.VIDEO_FRAME -> {
                message.binaryData?.let { frameData ->
                    if (liveSession != null && liveSession?.sessionState?.value == GeminiLiveSession.SessionState.ACTIVE) {
                        Log.d(TAG, "Forwarding video frame to Live session: ${frameData.size} bytes")
                        liveSession?.sendVideoFrame(frameData)
                    } else {
                        Log.w(TAG, "Received VIDEO_FRAME but Live session is not active")
                    }
                }
            }
            // Receive real-time transcription text from glasses and forward to phone UI
            MessageType.LIVE_TRANSCRIPTION -> {
                message.payload?.let { text ->
                    Log.d(TAG, "Received ${text.length}-character live transcription from glasses")
                    ServiceBridge.emitConversation(Message(
                        type = MessageType.LIVE_TRANSCRIPTION,
                        payload = text
                    ))
                }
            }
            else -> { 
                Log.d(TAG, "Unhandled message type: ${message.type}")
            }
        }
    }
    
    /**
     * Handle received photo from glasses
     */
    private suspend fun handleReceivedPhoto(receivedPhoto: ReceivedPhoto) {
        Log.d(TAG, "Received photo: ${receivedPhoto.data.size} bytes, transfer time: ${receivedPhoto.transferTimeMs}ms")
        
        // Process and store the photo
        val photoData = photoRepository?.processReceivedPhoto(receivedPhoto)
        
        if (photoData != null) {
            Log.d(TAG, "Photo saved: ${photoData.filePath}")
            
            // Notify UI about the photo path for display
            ServiceBridge.emitLatestPhotoPath(photoData.filePath)
            
            // Notify UI that a photo was received
            ServiceBridge.emitConversation(Message(
                type = MessageType.AI_PROCESSING,
                payload = getString(R.string.photo_received)
            ))
            
            // Analyze the photo with AI
            analyzePhotoWithAI(photoData)
        } else {
            Log.e(TAG, "Failed to process received photo")
            bluetoothManager?.sendMessage(Message.aiError(getString(R.string.photo_processing_failed)))
        }
    }
    
    /**
     * Handle photo transfer state changes
     */
    private fun handlePhotoTransferState(state: PhotoTransferState) {
        when (state) {
            is PhotoTransferState.Idle -> {
                Log.d(TAG, "Photo transfer: Idle")
            }
            is PhotoTransferState.InProgress -> {
                Log.d(TAG, "Photo transfer: ${state.currentChunk}/${state.totalChunks} " +
                        "(${state.progressPercent.toInt()}%)")
            }
            is PhotoTransferState.Success -> {
                Log.d(TAG, "Photo transfer: Success (${state.data.size} bytes)")
            }
            is PhotoTransferState.Error -> {
                Log.e(TAG, "Photo transfer error: ${state.message}")
                serviceScope.launch {
                    bluetoothManager?.sendMessage(Message.aiError(
                        getString(R.string.photo_transfer_failed, state.message)
                    ))
                }
            }
        }
    }
    
    /**
     * Analyze photo with AI and send results back to glasses
     */
    private suspend fun analyzePhotoWithAI(photoData: PhotoData) {
        try {
            // Get photo bytes for AI analysis
            val photoBytes = photoRepository?.getPhotoBytes(photoData) ?: return
            
            Log.d(TAG, "Analyzing photo with AI: ${photoBytes.size} bytes")
            
            // Notify glasses: analyzing photo
            bluetoothManager?.sendMessage(Message.aiProcessing(getString(R.string.analyzing_photo)))
            
            ServiceBridge.emitConversation(Message(
                type = MessageType.AI_PROCESSING,
                payload = getString(R.string.analyzing_photo)
            ))
            
            // Use AI service to analyze the image with localized prompt
            val imageService = aiService ?: throw IllegalStateException(getString(R.string.ai_analysis_unavailable))
            val analysisResult = imageService.analyzeImage(
                photoBytes, 
                getString(R.string.image_analysis_prompt)
            )
            val analysisError = (imageService as? io.github.zero2005x.glassesaicompanion.service.ai.ChatErrorSource)?.lastChatError
            check(analysisError == null && analysisResult.isNotBlank()) { analysisError ?: "empty_response" }
            
            // Clean markdown for glasses display
            val cleanedResult = MarkdownCleaner.clean(analysisResult)
            
            Log.d(TAG, "Photo analysis completed (${cleanedResult.length} characters)")
            
            // Update photo data with analysis result
            photoData.analysisResult = cleanedResult
            
            // Send result to glasses
            bluetoothManager?.sendMessage(Message(
                type = MessageType.PHOTO_ANALYSIS_RESULT,
                payload = cleanedResult
            ))
            
            // Notify phone UI
            ServiceBridge.emitConversation(Message(
                type = MessageType.AI_RESPONSE_TEXT,
                payload = cleanedResult
            ))
            
            // TTS voice playback
            ttsService?.speak(cleanedResult) { }
            
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            val error = getString(R.string.photo_analysis_failed,
                io.github.zero2005x.glassesaicompanion.ai.catalog.ProviderApiException.sanitize(e.message))
            Log.w(TAG, "Photo analysis failed: ${e.javaClass.simpleName}")
            bluetoothManager?.sendMessage(Message.aiError(error))
            ServiceBridge.emitConversation(Message(type = MessageType.AI_ERROR, payload = error))
        }
    }

    /** The wearer moved on: stop speaking, and stop streaming the answer in progress. */
    private fun silenceCurrentAnswer() {
        latestVoiceQuestion.incrementAndGet()
        ttsService?.stopSpeaking()
    }

    /**
     * Process voice data received from glasses
     */
    private suspend fun processVoiceData(audioData: ByteArray) {
        val receivedAt = System.currentTimeMillis()
        val streamId = java.util.UUID.randomUUID().toString()
        val timing = AnswerTiming(streamId)
        val question = latestVoiceQuestion.incrementAndGet()
        val isLatest = { latestVoiceQuestion.get() == question }
        val speaker = StreamingSpeaker { if (isLatest()) ttsService?.openQueue() else null }
        try {
            // Check if any speech service is available
            if (sttService == null && speechService == null) {
                Log.e(TAG, "Speech service not available - no API key configured")
                val errorMsg = getString(R.string.service_not_ready)
                bluetoothManager?.sendMessage(Message.aiError(errorMsg))
                ServiceBridge.emitConversation(Message(
                    type = MessageType.AI_ERROR,
                    payload = errorMsg
                ))
                // Notify UI to show settings prompt
                notifyApiKeyMissing()
                return
            }
            
            // 1. Notify glasses: recognizing
            bluetoothManager?.sendMessage(Message.aiProcessing(getString(R.string.recognizing_speech)))
            
            // 2. Speech recognition - prefer dedicated STT service if available
            Log.d(TAG, "Starting speech recognition...")
            val settings = SettingsRepository.getInstance(this).getSettings()
            val recognitionStarted = SystemClock.elapsedRealtime()
            val transcriptResult = if (sttService != null) {
                Log.d(TAG, "Using dedicated STT service: ${sttService?.provider?.name}")
                sttService?.transcribe(audioData, settings.speechLanguage)
            } else {
                Log.d(TAG, "Using AI-based speech service, language: ${settings.speechLanguage}")
                speechService?.transcribe(audioData, settings.speechLanguage)
            }
            val recognitionMs = SystemClock.elapsedRealtime() - recognitionStarted
            
            val transcript = when (transcriptResult) {
                is SpeechResult.Success -> {
                    Log.d(TAG, "Transcription completed (${transcriptResult.text.length} characters)")
                    transcriptResult.text
                }
                is SpeechResult.Error -> {
                    Log.e(TAG, "Transcription error: ${transcriptResult.message}")
                    bluetoothManager?.sendMessage(Message.aiError(transcriptResult.message))
                    // Check if error is API key related
                    if (transcriptResult.message.contains("API", ignoreCase = true) ||
                        transcriptResult.message.contains("key", ignoreCase = true) ||
                        transcriptResult.message.contains("401") ||
                        transcriptResult.message.contains("403")) {
                        notifyApiKeyMissing()
                    }
                    return
                }
                null -> {
                    val errorMsg = getString(R.string.service_not_ready)
                    bluetoothManager?.sendMessage(Message.aiError(errorMsg))
                    notifyApiKeyMissing()
                    return
                }
            }
            
            // 3. Send user voice text to glasses and phone UI
            bluetoothManager?.sendMessage(Message(
                type = MessageType.USER_TRANSCRIPT,
                payload = transcript
            ))
            
            ServiceBridge.emitConversation(Message(
                type = MessageType.USER_TRANSCRIPT,
                payload = transcript
            ))
            
            // 3.1 Save user message to database for history
            saveUserMessage(transcript)
            
            // 4. Notify thinking
            bluetoothManager?.sendMessage(Message.aiProcessing(getString(R.string.thinking)))
            
            // 5. AI conversation (decision routing runs before generation, then streamChat)
            val streamToGlasses = companionStreaming
            var deltaSeq = 0
            if (streamToGlasses && isLatest()) answerTiming = timing
            Log.d(TAG, "Getting AI response (streamToGlasses=$streamToGlasses)...")
            // Streaming glasses may already be recording, or showing the answer to, a newer question.
            suspend fun sendAnswer(message: Message) {
                if (!streamToGlasses || isLatest()) bluetoothManager?.sendMessage(message)
            }
            suspend fun sendChunk(seq: Int, message: Message) {
                if (isLatest()) timing.onSent(seq)
                sendAnswer(message)
            }
            suspend fun recordMetric(reply: RoutedReply, answerChars: Int) {
                val row = recordRoutingMetric(RoutingMetricSource.GLASSES_VOICE, settings, reply, receivedAt,
                    answerChars, true, recognitionMs) ?: return
                serviceScope.launch { recordFirstText(row, timing) }
            }
            val routedReply = streamReplyToTranscript(transcript, settings) { delta ->
                if (streamToGlasses) {
                    val seq = deltaSeq++
                    sendChunk(seq, Message.aiStreamDelta(streamId, seq, delta))
                }
                speaker.onDelta(delta)
            }
            if (routedReply.error != null) {
                speaker.abort()
                val errorText = io.github.zero2005x.glassesaicompanion.data.RoutingReason.failure(this, routedReply.error)
                sendAnswer(Message.aiError(errorText))
                ServiceBridge.emitConversation(Message(type = MessageType.AI_ERROR, payload = errorText))
                recordMetric(routedReply, 0)
                return
            }
            val rawAiResponse = routedReply.text

            // Clean markdown formatting for better display on glasses
            val aiResponse = MarkdownCleaner.clean(rawAiResponse)
            if (aiResponse.isBlank()) {
                speaker.abort()
                val errorText = io.github.zero2005x.glassesaicompanion.data.RoutingReason.failure(this, "empty_response")
                sendAnswer(Message.aiError(errorText))
                ServiceBridge.emitConversation(Message(type = MessageType.AI_ERROR, payload = errorText))
                recordMetric(routedReply.copy(text = "", error = "empty_response", code = DecisionRouter.CODE_FAILED), 0)
                return
            }
            
            Log.d(TAG, "AI response completed (${aiResponse.length} characters, streamed=$streamToGlasses, deltas=$deltaSeq)")
            
            // 6. Send AI response to glasses (end-of-stream marker when negotiated, whole answer otherwise) and phone UI
            if (streamToGlasses) sendChunk(deltaSeq, Message.aiStreamEnd(streamId, deltaSeq, aiResponse))
            else sendAnswer(Message.aiResponseText(aiResponse))

            // 6.0 Speak the rest; earlier sentences were queued as they arrived
            speaker.finish(rawAiResponse)
            
            ServiceBridge.emitConversation(Message(
                type = MessageType.AI_RESPONSE_TEXT,
                payload = aiResponse
            ))
            recordMetric(routedReply, aiResponse.length)

            // 6.1 Save AI response to database for history
            saveAssistantMessage(aiResponse, routedReply.modelId, if (settings.decisionRoutingEnabled) routedReply.reason else null)
            
            // 6.2 Save glasses recording to database (with transcript and AI response)
            try {
                recordingRepository?.saveGlassesRecording(
                    audioData = audioData,
                    transcript = transcript,
                    aiResponse = aiResponse,
                    providerId = routedReply.provider.name,
                    modelId = routedReply.modelId,
                    recordingId = pendingGlassesRecordingId
                )
                pendingGlassesRecordingId = null
                Log.d(TAG, "Glasses recording saved to database")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to save glasses recording", e)
            }

        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            speaker.abort()
            // Service is being stopped, don't treat this as an error
            Log.d(TAG, "Voice processing cancelled (service stopping)")
            throw e  // Re-throw to properly propagate cancellation
        } catch (e: Exception) {
            speaker.abort()
            Log.e(TAG, "Error processing voice data", e)
            if (isLatest() || !companionStreaming) bluetoothManager?.sendMessage(Message.aiError(getString(R.string.processing_failed, e.message ?: "")))
        }
    }
    
    // ========== Gemini Live Mode ==========
    
    /**
     * Handle provider transitions to/from Live mode.
     * Called whenever settings change.
     */
    private fun handleLiveModeTransition(settings: ApiSettings) {
        if (settings.aiProvider == AiProvider.GEMINI_LIVE) {
            // Start Live session if not already active
            if (liveSession == null || liveSession?.sessionState?.value == GeminiLiveSession.SessionState.IDLE
                || liveSession?.sessionState?.value == GeminiLiveSession.SessionState.ERROR) {
                startLiveSession(settings)
            }
        } else {
            // Stop Live session if switching away from Live mode
            if (liveSession != null) {
                Log.d(TAG, "Switching away from Live mode, stopping session")
                liveSessionJobs.forEach { it.cancel() }
                liveSessionJobs.clear()
                liveSession?.release()
                liveSession = null
                
                // Notify glasses that live session ended
                serviceScope.launch {
                    bluetoothManager?.sendMessage(Message(type = MessageType.LIVE_SESSION_END))
                }
            }
        }
    }
    
    /**
     * Start a Gemini Live session for real-time bidirectional voice.
     */
    private fun startLiveSession(settings: ApiSettings) {
        val apiKey = settings.geminiApiKey
        if (apiKey.isBlank()) {
            Log.e(TAG, "Cannot start Live session: Gemini API key not configured")
            serviceScope.launch { notifyApiKeyMissing() }
            return
        }
        
        Log.d(TAG, "Starting Gemini Live session")
        
        // Release any previous session before replacing it (leaks the old
        // WebSocket otherwise)
        liveSession?.release()
        liveSession = GeminiLiveSession(
            context = this,
            apiKey = apiKey,
            modelId = settings.aiModelId.ifBlank { "gemini-3.8-live" },
            systemPrompt = buildSystemPromptWithLanguage(settings.systemPrompt, settings.responseLanguage)
        )
        
        // Collect Live session events (cancel previous collectors first)
        liveSessionJobs.forEach { it.cancel() }
        liveSessionJobs.clear()
        collectLiveSessionEvents()
        
        // Start the session
        val started = liveSession?.start() ?: false
        if (started) {
            Log.d(TAG, "Live session started successfully")
            serviceScope.launch {
                bluetoothManager?.sendMessage(Message(type = MessageType.LIVE_SESSION_START))
            }
        } else {
            Log.e(TAG, "Failed to start Live session")
        }
    }
    
    /**
     * Collect event flows from the Live session and forward to glasses/UI.
     */
    private fun collectLiveSessionEvents() {
        val session = liveSession ?: return
        
        // User speech transcription
        serviceScope.launch {
            session.inputTranscription.collect { text ->
                Log.d(TAG, "Live input transcription update (${text.length} characters)")
                bluetoothManager?.sendMessage(Message(
                    type = MessageType.LIVE_TRANSCRIPTION,
                    payload = text
                ))
                ServiceBridge.emitConversation(Message(
                    type = MessageType.USER_TRANSCRIPT,
                    payload = text
                ))
                saveUserMessage(text)
            }
        }.also { liveSessionJobs.add(it) }
        
        // AI response transcription
        serviceScope.launch {
            session.outputTranscription.collect { text ->
                Log.d(TAG, "Live output transcription update (${text.length} characters)")
                bluetoothManager?.sendMessage(Message(
                    type = MessageType.AI_RESPONSE_TEXT,
                    payload = text
                ))
                ServiceBridge.emitConversation(Message(
                    type = MessageType.AI_RESPONSE_TEXT,
                    payload = text
                ))
                val settings = SettingsRepository.getInstance(this@PhoneAIService).getSettings()
                saveAssistantMessage(text, settings.aiModelId)
            }
        }.also { liveSessionJobs.add(it) }
        
        // Turn complete
        serviceScope.launch {
            session.turnComplete.collect {
                Log.d(TAG, "Live turn complete")
            }
        }.also { liveSessionJobs.add(it) }
        
        // Interrupted
        serviceScope.launch {
            session.interrupted.collect {
                Log.d(TAG, "Live session interrupted by user")
            }
        }.also { liveSessionJobs.add(it) }
        
        // Session state changes
        serviceScope.launch {
            session.sessionState.collect { state ->
                Log.d(TAG, "Live session state: $state")
                when (state) {
                    GeminiLiveSession.SessionState.ERROR -> {
                        val error = session.errorMessage.value ?: "Live session error"
                        Log.e(TAG, "Live session error: $error")
                        serviceScope.launch {
                            bluetoothManager?.sendMessage(Message.aiError(error))
                            bluetoothManager?.sendMessage(Message(type = MessageType.LIVE_SESSION_END))
                        }
                    }
                    GeminiLiveSession.SessionState.IDLE -> {
                        // Session stopped
                    }
                    else -> { /* CONNECTING, ACTIVE, PAUSED, DISCONNECTING */ }
                }
            }
        }.also { liveSessionJobs.add(it) }
    }
    
    /**
     * Process phone recording - transcribe and analyze with AI
     * Called when user stops recording from phone microphone
     * @param recordingId The ID of the recording in database
     * @param filePath The path to the WAV file
     */
    private suspend fun processPhoneRecording(recordingId: String, filePath: String) {
        // Deduplicate: skip if this recording is already being processed
        if (!processingRecordingIds.add(recordingId)) {
            Log.w(TAG, "Recording $recordingId is already being processed, skipping duplicate request")
            return
        }
        
        try {
            // Early check for empty file path
            if (filePath.isBlank()) {
                Log.w(TAG, "Recording $recordingId has empty file path, skipping")
                return
            }
            
            // Check if already processed in database (prevents duplicate processing)
            val existingRecording = recordingRepository?.getRecordingById(recordingId)
            if (existingRecording != null && 
                !existingRecording.transcript.isNullOrBlank() && 
                !existingRecording.aiResponse.isNullOrBlank()) {
                Log.d(TAG, "Recording $recordingId already has transcript and AI response, skipping duplicate")
                return
            }
            
            // Check settings - should we auto-analyze?
            val settings = SettingsRepository.getInstance(this).getSettings()
            if (!settings.autoAnalyzeRecordings) {
                Log.d(TAG, "Auto-analyze disabled, skipping recording: $recordingId")
                return
            }
            
            Log.d(TAG, "Processing phone recording: $recordingId, path: $filePath")
            val receivedAt = System.currentTimeMillis()
            
            // Check if any speech service is available
            if (sttService == null && speechService == null) {
                Log.e(TAG, "Speech service not available - no API key configured")
                recordingRepository?.markError(recordingId, getString(R.string.service_not_ready))
                notifyApiKeyMissing()
                return
            }
            
            // Read audio file
            val audioFile = java.io.File(filePath)
            if (!audioFile.exists()) {
                Log.e(TAG, "Recording file not found: $filePath")
                recordingRepository?.markError(recordingId, "File not found")
                return
            }
            
            val audioData = audioFile.readBytes()
            Log.d(TAG, "Read audio file: ${audioData.size} bytes")
            
            // Notify UI and glasses: transcribing
            if (settings.pushRecordingToGlasses) {
                bluetoothManager?.sendMessage(Message.aiProcessing(getString(R.string.recognizing_speech)))
            }
            ServiceBridge.emitConversation(Message(
                type = MessageType.AI_PROCESSING,
                payload = getString(R.string.recognizing_speech)
            ))
            
            // 1. Speech recognition
            val transcriptResult = performSpeechRecognition(audioData, filePath, settings.speechLanguage)
            val transcript = extractTranscript(transcriptResult, recordingId, settings) ?: return
            
            // 2. Update recording with transcript
            recordingRepository?.updateTranscript(recordingId, transcript)
            
            // 3. Notify UI and glasses: analyzing
            if (settings.pushRecordingToGlasses) {
                bluetoothManager?.sendMessage(Message.aiProcessing(getString(R.string.thinking)))
            }
            ServiceBridge.emitConversation(Message(
                type = MessageType.AI_PROCESSING,
                payload = getString(R.string.thinking)
            ))
            
            // 4. AI conversation
            Log.d(TAG, "Getting AI response for phone recording...")
            val routedReply = replyToTranscript(transcript, settings)
            if (routedReply.error != null) {
                notifyProcessingError(recordingId, io.github.zero2005x.glassesaicompanion.data.RoutingReason.failure(this, routedReply.error))
                recordRoutingMetric(RoutingMetricSource.RECORDING, settings, routedReply, receivedAt, 0, false)
                return
            }
            val rawAiResponse = routedReply.text
            val aiResponse = MarkdownCleaner.clean(rawAiResponse)
            
            Log.d(TAG, "Phone recording AI response completed (${aiResponse.length} characters)")
            
            // 5. Update recording with AI response
            recordingRepository?.updateAiResponse(
                id = recordingId,
                response = aiResponse,
                providerId = routedReply.provider.name,
                modelId = routedReply.modelId
            )
            
            // 6. Send result to glasses (if enabled) and phone UI
            if (settings.pushRecordingToGlasses) {
                bluetoothManager?.sendMessage(Message(type = MessageType.USER_TRANSCRIPT, payload = transcript))
                bluetoothManager?.sendMessage(Message.aiResponseText(aiResponse))
            }
            
            ServiceBridge.emitConversation(Message(
                type = MessageType.USER_TRANSCRIPT,
                payload = transcript
            ))
            ServiceBridge.emitConversation(Message(
                type = MessageType.AI_RESPONSE_TEXT,
                payload = aiResponse
            ))
            recordRoutingMetric(RoutingMetricSource.RECORDING, settings, routedReply, receivedAt,
                aiResponse.length, settings.pushRecordingToGlasses)

            // 7. Save to conversation history
            saveUserMessage(transcript)
            saveAssistantMessage(aiResponse, routedReply.modelId, if (settings.decisionRoutingEnabled) routedReply.reason else null)
            
            // 8. TTS playback (optional)
            ttsService?.speak(aiResponse) { }
            
            Log.d(TAG, "Phone recording processed successfully: $recordingId")
            
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            Log.d(TAG, "Phone recording processing cancelled (service stopping)")
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Error processing phone recording", e)
            notifyProcessingError(recordingId, e.message ?: "Unknown error")
        } finally {
            processingRecordingIds.remove(recordingId)
            ServiceBridge.notifyTranscriptionCompleted(recordingId)
        }
    }
    
    /**
     * Determine audio MIME type from file extension
     */
    private fun getAudioMimeType(filePath: String): String = when {
        filePath.endsWith(".m4a", ignoreCase = true) || filePath.endsWith(".mp4", ignoreCase = true) -> "audio/mp4"
        filePath.endsWith(".aac", ignoreCase = true) -> "audio/aac"
        filePath.endsWith(".mp3", ignoreCase = true) -> "audio/mpeg"
        filePath.endsWith(".ogg", ignoreCase = true) -> "audio/ogg"
        else -> "audio/wav"
    }
    
    /**
     * Perform speech recognition using the best available STT service
     */
    private suspend fun performSpeechRecognition(
        audioData: ByteArray,
        filePath: String,
        languageCode: String
    ): SpeechResult? {
        val isEncodedAudio = filePath.endsWith(".m4a", ignoreCase = true) ||
                filePath.endsWith(".mp4", ignoreCase = true) ||
                filePath.endsWith(".aac", ignoreCase = true) ||
                filePath.endsWith(".mp3", ignoreCase = true) ||
                filePath.endsWith(".ogg", ignoreCase = true)
        val audioMimeType = getAudioMimeType(filePath)
        
        Log.d(TAG, "Starting speech recognition for phone recording... (encoded=$isEncodedAudio, mimeType=$audioMimeType)")
        
        val stt = sttService
        val speech = speechService
        val serviceName = if (stt != null) "dedicated STT (${stt.provider.name})" else "AI-based speech"
        Log.d(TAG, "Using $serviceName service, language: $languageCode")
        
        return when {
            stt != null && isEncodedAudio -> stt.transcribeAudioFile(audioData, audioMimeType, languageCode)
            stt != null -> stt.transcribe(audioData, languageCode)
            speech != null && isEncodedAudio -> speech.transcribeAudioFile(audioData, audioMimeType, languageCode)
            speech != null -> speech.transcribe(audioData, languageCode)
            else -> null
        }
    }
    
    /**
     * Extract transcript text from SpeechResult, notifying errors as needed.
     * Returns null if transcription failed (caller should return early).
     */
    private suspend fun extractTranscript(
        result: SpeechResult?,
        recordingId: String,
        settings: ApiSettings
    ): String? {
        return when (result) {
            is SpeechResult.Success -> {
                Log.d(TAG, "Phone recording transcription completed (${result.text.length} characters)")
                result.text
            }
            is SpeechResult.Error -> {
                Log.e(TAG, "Phone recording transcription error: ${result.message}")
                notifyRecordingError(recordingId, result.message, settings)
                null
            }
            null -> {
                notifyRecordingError(recordingId, getString(R.string.service_not_ready), settings)
                notifyApiKeyMissing()
                null
            }
        }
    }
    
    /**
     * Notify recording error to database, glasses, and phone UI
     */
    private suspend fun notifyRecordingError(recordingId: String, message: String, settings: ApiSettings) {
        recordingRepository?.markError(recordingId, message)
        if (settings.pushRecordingToGlasses) {
            bluetoothManager?.sendMessage(Message.aiError(message))
        }
        ServiceBridge.emitConversation(Message(type = MessageType.AI_ERROR, payload = message))
    }
    
    /**
     * Notify processing error with best-effort error propagation
     */
    private suspend fun notifyProcessingError(recordingId: String, errorMsg: String) {
        recordingRepository?.markError(recordingId, errorMsg)
        try {
            val settings = SettingsRepository.getInstance(this).getSettings()
            if (settings.pushRecordingToGlasses) {
                bluetoothManager?.sendMessage(Message.aiError(errorMsg))
            }
            ServiceBridge.emitConversation(Message(type = MessageType.AI_ERROR, payload = errorMsg))
        } catch (e: Exception) {
            Log.w(TAG, "Failed to notify error state", e)
        }
    }
    
    /**
     * Ensure a voice conversation session exists for persisting voice interactions
     * Creates a new conversation if needed, or continues using existing one from today
     */
    private suspend fun ensureVoiceConversationSession(settings: ApiSettings): String? =
        conversationSessionMutex.withLock {
        try {
            if (currentVoiceConversationId == null) {
                // First, try to find an existing voice session from today
                val existingSession = conversationRepository?.findTodayVoiceSession()
                
                if (existingSession != null) {
                    // Reuse existing session from today
                    currentVoiceConversationId = existingSession.id
                    Log.d(TAG, "Reusing existing voice conversation session: $currentVoiceConversationId")
                } else {
                    // Create a new conversation for voice interactions
                    val dateFormat = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault())
                    val title = getString(R.string.voice_session_title, dateFormat.format(java.util.Date()))
                    
                    val conversation = conversationRepository?.createConversation(
                        providerId = settings.aiProvider.name,
                        modelId = settings.aiModelId,
                        title = title,
                        systemPrompt = settings.systemPrompt
                    )
                    
                    currentVoiceConversationId = conversation?.id
                    Log.d(TAG, "Created voice conversation session: $currentVoiceConversationId")
                }
            }
            currentVoiceConversationId
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Error creating voice conversation session", e)
            null
        }
    }
    
    /**
     * Save user message to database
     */
    private suspend fun saveUserMessage(content: String) {
        val settings = SettingsRepository.getInstance(this).getSettings()
        ensureVoiceConversationSession(settings)?.let { conversationId ->
            try {
                conversationRepository?.addUserMessage(conversationId, content)
                Log.d(TAG, "Saved user message to conversation: $conversationId")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Error saving user message", e)
            }
        }
    }
    
    /**
     * Save AI response to database
     */
    private suspend fun voiceConversationHistory(transcript: String): List<Pair<String, String>> =
        currentVoiceConversationId?.let { id ->
            conversationRepository?.getMessagesForConversationSync(id)
                ?.let { messages ->
                    if (messages.lastOrNull()?.role == MessageRole.USER &&
                        messages.lastOrNull()?.content == transcript) messages.dropLast(1) else messages
                }
                ?.filter { !it.hasImage && it.role != MessageRole.SYSTEM }
                ?.takeLast(10)
                ?.map { (if (it.role == MessageRole.ASSISTANT) "assistant" else "user") to it.content }
        }.orEmpty()

    private suspend fun replyToTranscript(transcript: String, settings: ApiSettings): RoutedReply {
        return decisionRouter.reply(transcript, settings, voiceConversationHistory(transcript), aiService)
    }

    private suspend fun streamReplyToTranscript(
        transcript: String,
        settings: ApiSettings,
        onTextDelta: suspend (String) -> Unit = {}
    ): RoutedReply {
        return decisionRouter.streamReply(transcript, settings, voiceConversationHistory(transcript), aiService, onTextDelta)
    }

    /**
     * Writes the routing-metrics row for one question and returns its id; a failure here never
     * affects the answer.
     */
    private suspend fun recordRoutingMetric(
        source: String,
        settings: ApiSettings,
        reply: RoutedReply,
        receivedAt: Long,
        answerChars: Int,
        sentToGlasses: Boolean,
        speechRecognitionMs: Long? = null
    ): Long? = try {
        routingMetrics?.record(source, settings, reply, receivedAt, answerChars, sentToGlasses,
            speechRecognitionMs = speechRecognitionMs)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "Failed to record routing metric", e)
        null
    }

    /** Adds when the first text was visible on the glasses, if they report it, to an existing row. */
    private suspend fun recordFirstText(row: Long, timing: AnswerTiming) {
        try {
            val first = timing.awaitFirstText() ?: return
            routingMetrics?.recordFirstText(row, first.sinceRecordingMs, first.bluetoothMs)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Failed to record the time to first text", e)
        }
    }

    private suspend fun saveAssistantMessage(content: String, modelId: String?, routingReason: String? = null) {
        val settings = SettingsRepository.getInstance(this).getSettings()
        ensureVoiceConversationSession(settings)?.let { conversationId ->
            try {
                conversationRepository?.addAssistantMessage(
                    conversationId = conversationId,
                    content = content,
                    modelId = modelId,
                    routingReason = routingReason
                )
                Log.d(TAG, "Saved assistant message to conversation: $conversationId")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Error saving assistant message", e)
            }
        }
    }
    
    private fun updateNotification(state: BluetoothConnectionState) {
        val statusText = when (state) {
            BluetoothConnectionState.DISCONNECTED -> getString(R.string.disconnected)
            BluetoothConnectionState.LISTENING -> getString(R.string.waiting_glasses)
            BluetoothConnectionState.CONNECTING -> getString(R.string.connecting)
            BluetoothConnectionState.CONNECTED -> getString(R.string.connected_glasses)
        }
        
        val notification = NotificationCompat.Builder(this, Constants.NOTIFICATION_CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(statusText)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(createPendingIntent())
            .setOngoing(true)
            .build()
        
        startForeground(Constants.NOTIFICATION_ID, notification)
    }
    
    private fun createPendingIntent(): PendingIntent {
        return PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
    }
    
    private fun createNotification(): Notification {
        return NotificationCompat.Builder(this, Constants.NOTIFICATION_CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.waiting_glasses))
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(createPendingIntent())
            .setOngoing(true)
            .build()
    }
    
    /**
     * Prepend an explicit language-enforcement instruction to [basePrompt].
     *
     * Older / smaller models (e.g. Gemini 2.0 Flash) may ignore a general
     * "respond in the user's language" instruction unless it is prominently placed at
     * the very beginning of the system prompt.  This approach keeps the original
     * user-written base prompt intact while ensuring model compliance.
     *
     * If [responseLanguage] is blank the base prompt is returned unchanged — the model
     * will rely on the conversation language as usual.
     *
     * TODO: Verify via manual testing that the prepended instruction does not conflict
     *       with any user-customised system prompt.
     */
    private fun buildSystemPromptWithLanguage(basePrompt: String, responseLanguage: String): String {
        if (responseLanguage.isBlank()) return basePrompt

        val locale = java.util.Locale.forLanguageTag(responseLanguage)

        // Short English language name used in the closing phrase, e.g. "Korean", "French".
        // Falls back to the raw tag if the JVM returns an empty string for an unknown code.
        val englishLanguageName = locale.getDisplayLanguage(java.util.Locale.ENGLISH)
            .takeIf { it.isNotBlank() } ?: responseLanguage

        // Full English label including region qualifier for disambiguation when needed,
        // e.g. "Chinese (Taiwan)" vs "Chinese (China)", "French (France)".
        val fullEnglishLabel = locale.getDisplayName(java.util.Locale.ENGLISH)
            .takeIf { it.isNotBlank() } ?: englishLanguageName

        // Native self-name, e.g. "한국어", "日本語", "français".
        // Omitted when it is identical to the English name (e.g. for "English").
        val nativeName = locale.getDisplayLanguage(locale)
            .takeIf { it.isNotBlank() && !it.equals(englishLanguageName, ignoreCase = true) }

        val languageLabel = if (nativeName != null) "$fullEnglishLabel ($nativeName)" else fullEnglishLabel

        val langInstruction =
            "CRITICAL INSTRUCTION: You MUST respond ONLY in $languageLabel. " +
            "Never mix in other languages. All responses must be in pure $englishLanguageName.\n\n"

        return langInstruction + basePrompt
    }

    /**
     * Create AI service
     */
    private fun createAiService(settings: ApiSettings): AiServiceProvider {
        // Providers that need no cloud key (on-device inference, self-hosted
        // custom endpoints) must never be silently switched to cloud Gemini.
        val effectiveSettings = if (settings.aiProvider.requiresApiKey() &&
            settings.getCurrentApiKey().isBlank()
        ) {
            // Check if BuildConfig has a valid Gemini API key as fallback
            if (BuildConfig.GEMINI_API_KEY.isNotBlank()) {
                Log.d(TAG, "No API key for ${settings.aiProvider}, using development fallback")
                settings.copy(
                    aiProvider = AiProvider.GEMINI,
                    aiModelId = GEMINI_FLASH_MODEL,
                    geminiApiKey = BuildConfig.GEMINI_API_KEY
                )
            } else {
                // No fallback available - user must configure API key
                Log.w(TAG, "No API key configured. Please set up an API key in Settings.")
                settings
            }
        } else {
            settings
        }
        
        val promptEnhancedSettings = effectiveSettings.copy(
            systemPrompt = buildSystemPromptWithLanguage(
                effectiveSettings.systemPrompt,
                effectiveSettings.responseLanguage
            )
        )
        return AiServiceFactory.createService(promptEnhancedSettings)
    }
    
    /**
     * Create speech recognition service
     * Prefer providers supporting STT
     */
    private fun createSpeechService(settings: ApiSettings): AiServiceProvider? {
        // Check if current provider supports speech recognition
        if (settings.aiProvider.supportsSpeech && settings.getCurrentApiKey().isNotBlank()) {
            Log.d(TAG, "Using current provider ${settings.aiProvider} for STT")
            return AiServiceFactory.createService(settings)
        }
        
        // Try other configured providers that support STT
        // (only providers with a real transcription endpoint — STT is decoupled from chat)
        val sttProviders = listOf(AiProvider.GEMINI, AiProvider.OPENAI, AiProvider.GROQ)
        for (provider in sttProviders) {
            val apiKey = settings.getApiKeyForProvider(provider)
            if (apiKey.isNotBlank()) {
                val sttModel = getSttFallbackModelId(provider)
                if (sttModel != null) {
                    Log.d(TAG, "Using ${provider.name} for speech recognition, model: $sttModel")
                    return AiServiceFactory.createService(settings.copy(
                        aiProvider = provider,
                        aiModelId = sttModel
                    ))
                }
            }
        }
        
        // Try fallback to BuildConfig Gemini key
        if (BuildConfig.GEMINI_API_KEY.isNotBlank()) {
            Log.d(TAG, "No STT provider configured, using fallback Gemini")
            return AiServiceFactory.createService(settings.copy(
                aiProvider = AiProvider.GEMINI,
                aiModelId = GEMINI_FLASH_MODEL,
                geminiApiKey = BuildConfig.GEMINI_API_KEY
            ))
        }
        
        // No speech service available
        Log.e(TAG, "No speech recognition service available!")
        return null
    }
    
    /**
     * Get known-working STT model for a provider.
     * Uses stable model IDs that are confirmed to exist in each provider's API,
     * rather than picking the first model from the display list (which may include
     * unreleased/preview models like gemini-3-pro).
     */
    private fun getSttFallbackModelId(provider: AiProvider): String? {
        return when (provider) {
            AiProvider.GEMINI -> GEMINI_FLASH_MODEL
            AiProvider.OPENAI -> "gpt-5-mini"
            AiProvider.GROQ -> "openai/gpt-oss-120b"
            else -> AvailableModels.getModelsForProvider(provider).firstOrNull()?.id
        }
    }
    
    /**
     * Create dedicated STT service for specialized providers
     * Uses SttServiceFactory for providers like Deepgram, Azure, Aliyun, etc.
     */
    private fun createSttService(settings: ApiSettings): SttService? {
        val sttProvider = settings.sttProvider
        
        // Check if this is a provider that uses main AI API keys (handled by speechService)
        val aiBasedProviders = listOf(
            SttProvider.GEMINI,
            SttProvider.OPENAI_WHISPER,
            SttProvider.GROQ_WHISPER
        )
        
        if (sttProvider in aiBasedProviders) {
            Log.d(TAG, "STT provider ${sttProvider.name} uses main AI service, no dedicated STT service needed")
            return null
        }
        
        // Create dedicated STT service using SttServiceFactory
        val sttCredentials = settings.toSttCredentials()
        val service = SttServiceFactory.createService(sttCredentials, settings)
        
        if (service != null) {
            Log.d(TAG, "Created dedicated STT service for provider: ${sttProvider.name}")
        } else {
            Log.w(TAG, "Failed to create STT service for ${sttProvider.name} - credentials may be missing")
        }
        
        return service
    }
    
    /**
     * Check if speech service is available
     */
    fun isSpeechServiceAvailable(): Boolean = speechService != null || sttService != null
    
    /**
     * Validate and correct settings
     * Ensure selected model is compatible with AI provider
     */
    private fun validateAndCorrectSettings(settings: ApiSettings): ApiSettings {
        // Migrate deprecated model IDs to their replacements
        val deprecatedModelMigrations = mapOf(
            "sonar-reasoning" to "sonar-reasoning-pro"
        )
        val migratedSettings = deprecatedModelMigrations[settings.aiModelId]?.let { replacement ->
            Log.w(TAG, "Model '${settings.aiModelId}' is deprecated, migrating to '$replacement'")
            settings.copy(aiModelId = replacement)
        } ?: settings
        
        val modelInfo = AvailableModels.findModel(migratedSettings.aiModelId)

        // Model not in the static fallback list: it may come from the live
        // catalog or be a manually entered ID. Never clear the user's
        // selection — keep it and only fix API-key problems below.
        if (modelInfo != null && modelInfo.provider != migratedSettings.aiProvider) {
            Log.w(TAG, "Model ${migratedSettings.aiModelId} belongs to ${modelInfo.provider}, correcting provider")
            return migratedSettings.copy(aiProvider = modelInfo.provider)
        }
        
        // Check if provider has API key
        if (migratedSettings.aiProvider.requiresApiKey() &&
            migratedSettings.getCurrentApiKey().isBlank()
        ) {
            Log.w(TAG, "No API key for ${migratedSettings.aiProvider}, checking for fallback")
            // Try to use provider that has API key
            for (provider in AiProvider.entries) {
                val apiKey = migratedSettings.getApiKeyForProvider(provider)
                if (apiKey.isNotBlank()) {
                    val defaultModel = AvailableModels.getModelsForProvider(provider).firstOrNull()
                    if (defaultModel != null) {
                        Log.d(TAG, "Falling back to ${provider.name}")
                        return migratedSettings.copy(
                            aiProvider = provider,
                            aiModelId = defaultModel.id
                        )
                    }
                }
            }
        }
        
        return migratedSettings
    }
}

/**
 * TTS Service
 * Routes through EdgeTtsClient (high-quality neural voices) or System TTS
 * based on user preference in ApiSettings.ttsProvider.
 */
class TextToSpeechService(private val context: android.content.Context) {

    private val TAG = "TextToSpeechService"

    private var tts: android.speech.tts.TextToSpeech? = null
    private var systemTtsReady = false
    private val edgeTtsClient = io.github.zero2005x.glassesaicompanion.service.EdgeTtsClient()
    private val ttsScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    // Main-thread dispatcher reference, indirected so it can be substituted in tests
    // (Sonar `kotlin:S6311` — avoid hardcoded dispatchers in suspend bodies).
    private val mainDispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.Main

    // Only one thing is spoken at a time; these describe it.
    private val speechLock = Any()
    private var speechJob: Job? = null
    private var activeQueue: SpeechQueue? = null
    private val currentPlayback = AtomicReference<Playback?>()

    private class Playback(val player: android.media.MediaPlayer, val file: java.io.File) {
        val finished = CompletableDeferred<Unit>()
    }

    private class PreparedSentence(val text: String, val languageSample: String, val audio: ByteArray?)

    init {
        // Always initialise system TTS so it's available as fallback / if user picks SYSTEM_TTS
        tts = android.speech.tts.TextToSpeech(context) { status ->
            if (status == android.speech.tts.TextToSpeech.SUCCESS) {
                val defaultLocale = java.util.Locale.getDefault()
                val langResult = tts?.setLanguage(defaultLocale)
                systemTtsReady = langResult != android.speech.tts.TextToSpeech.LANG_MISSING_DATA
                        && langResult != android.speech.tts.TextToSpeech.LANG_NOT_SUPPORTED
            } else {
                android.util.Log.e(TAG, "System TTS initialisation failed (status=$status)")
            }
        }
    }

    /**
     * Speaks a whole text, replacing whatever is being spoken.
     * Reads TTS provider preference from [SettingsRepository].
     */
    fun speak(text: String, onAudioChunk: (ByteArray) -> Unit) {
        val settings = SettingsRepository.getInstance(context).getSettings()
        interruptSpeech()

        when (settings.ttsProvider) {
            io.github.zero2005x.glassesaicompanion.data.TtsProvider.EDGE_TTS -> {
                tts?.stop()
                speakWithEdge(text, settings, onAudioChunk)
            }
            io.github.zero2005x.glassesaicompanion.data.TtsProvider.SYSTEM_TTS -> speakWithSystemTts(text, settings)
            io.github.zero2005x.glassesaicompanion.data.TtsProvider.GOOGLE_TRANSLATE_TTS -> speakWithSystemTts(text, settings)
        }
    }

    /** Starts speaking an answer whose sentences arrive one by one, replacing whatever is being spoken. */
    fun openQueue(): SpeechQueue {
        stopSpeaking()
        val settings = SettingsRepository.getInstance(context).getSettings()
        val queue = SpeechQueue(onCancel = { cancelled ->
            if (synchronized(speechLock) { activeQueue === cancelled }) stopSpeaking()
        })
        synchronized(speechLock) {
            // Another caller may have started speaking since stopSpeaking().
            dropSpeech()
            activeQueue = queue
            speechJob = ttsScope.launch { speakQueue(queue, settings) }
        }
        return queue
    }

    /** Stops speaking now and drops everything that was still to be spoken. */
    fun stopSpeaking() {
        interruptSpeech()
        tts?.stop()
    }

    private fun interruptSpeech() {
        synchronized(speechLock) { dropSpeech() }
        currentPlayback.get()?.let { finishPlayback(it, it.player) }
    }

    /** Call with [speechLock] held. */
    private fun dropSpeech() {
        speechJob?.cancel()
        speechJob = null
        activeQueue?.sentences?.cancel()
        activeQueue = null
    }

    // ── Sentence queue ───────────────────────────────────

    private suspend fun speakQueue(
        queue: SpeechQueue,
        settings: io.github.zero2005x.glassesaicompanion.data.ApiSettings
    ) = coroutineScope {
        // The next sentence is synthesized while the current one plays, so there is no gap between them.
        val prepared = Channel<PreparedSentence>(capacity = 1)
        launch {
            var useEdge = settings.ttsProvider == io.github.zero2005x.glassesaicompanion.data.TtsProvider.EDGE_TTS
            val spokenSoFar = StringBuilder()
            for (sentence in queue.sentences) {
                // One "OK!" in a Chinese answer must not switch to an English voice: judge by all text so far.
                spokenSoFar.append(sentence).append(' ')
                val sample = spokenSoFar.toString()
                // A Korean voice skips Han characters, which can leave nothing to say. That is no failure.
                if (useEdge && edgeText(sentence, edgeVoice(sample, settings)).none { it.isLetterOrDigit() }) continue
                val audio = if (useEdge) synthesizeWithEdge(sentence, sample, settings) else null
                // After one failure the system engine takes over for good: the two must not overlap.
                if (audio == null) useEdge = false
                prepared.send(PreparedSentence(sentence, sample, audio))
            }
            prepared.close()
        }
        for (sentence in prepared) {
            if (sentence.audio != null) {
                playAudioData(sentence.audio)
                currentPlayback.get()?.finished?.await()
            } else {
                // Checked under the lock so a sentence cannot slip in after stopSpeaking().
                synchronized(speechLock) {
                    if (activeQueue === queue) {
                        speakWithSystemTts(sentence.text, settings, sentence.languageSample,
                            android.speech.tts.TextToSpeech.QUEUE_ADD)
                    }
                }
            }
        }
    }

    /** Returns the encoded audio, or null when Edge TTS could not produce any. */
    private suspend fun synthesizeWithEdge(
        text: String,
        languageSample: String,
        settings: io.github.zero2005x.glassesaicompanion.data.ApiSettings
    ): ByteArray? {
        val voice = edgeVoice(languageSample, settings)
        return edgeTtsClient.synthesize(
            edgeText(text, voice),
            voice,
            io.github.zero2005x.glassesaicompanion.ui.formatEdgeRate(settings.ttsSpeechRate),
            io.github.zero2005x.glassesaicompanion.ui.formatEdgePitch(settings.ttsPitch)
        ).onFailure { err ->
            android.util.Log.w(TAG, "Edge TTS failed: ${err.message}, falling back to system TTS")
        }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    // ── Edge TTS ─────────────────────────────────────────

    private fun edgeVoice(
        languageSample: String,
        settings: io.github.zero2005x.glassesaicompanion.data.ApiSettings
    ): String {
        if (settings.ttsVoiceOverride.isNotBlank()) return settings.ttsVoiceOverride
        val locale = try {
            java.util.Locale.forLanguageTag(settings.speechLanguage)
        } catch (_: Exception) { java.util.Locale.getDefault() }
        return io.github.zero2005x.glassesaicompanion.ui.detectEdgeVoice(languageSample, locale)
    }

    /** For Korean voices, strips embedded Han characters that would be read with a Chinese accent. */
    private fun edgeText(text: String, voice: String): String =
        if (voice.startsWith("ko-KR")) sanitizeForTts(text, java.util.Locale.KOREAN) else text

    private fun speakWithEdge(text: String, settings: io.github.zero2005x.glassesaicompanion.data.ApiSettings, onAudioChunk: (ByteArray) -> Unit) {
        android.util.Log.d(TAG, "TTS engine: Edge")
        val job = ttsScope.launch(start = CoroutineStart.LAZY) {
            try {
                val voice = edgeVoice(text, settings)

                // Format rate & pitch
                val rate = io.github.zero2005x.glassesaicompanion.ui.formatEdgeRate(settings.ttsSpeechRate)
                val pitch = io.github.zero2005x.glassesaicompanion.ui.formatEdgePitch(settings.ttsPitch)

                android.util.Log.d(TAG, "Edge TTS: voice=$voice, rate=$rate, pitch=$pitch")

                val result = edgeTtsClient.synthesize(edgeText(text, voice), voice, rate, pitch)

                result.onSuccess { audioData ->
                    if (audioData.isNotEmpty()) {
                        onAudioChunk(audioData)
                        // playAudioData self-dispatches: file I/O on IO, playback on Main
                        playAudioData(audioData)
                    } else {
                        android.util.Log.w(TAG, "Edge TTS returned empty data, falling back to system TTS")
                        withContext(mainDispatcher) { speakWithSystemTts(text, settings) }
                    }
                }

                result.onFailure { err ->
                    android.util.Log.w(TAG, "Edge TTS failed: ${err.message}, falling back to system TTS")
                    withContext(mainDispatcher) { speakWithSystemTts(text, settings) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.e(TAG, "Edge TTS error", e)
                withContext(mainDispatcher) { speakWithSystemTts(text, settings) }
            }
        }
        // Registered before it starts, so it can always be interrupted.
        synchronized(speechLock) {
            dropSpeech()
            speechJob = job
        }
        job.start()
    }

    // ── System TTS ───────────────────────────────────────

    private fun speakWithSystemTts(
        text: String,
        settings: io.github.zero2005x.glassesaicompanion.data.ApiSettings?,
        languageSample: String = text,
        queueMode: Int = android.speech.tts.TextToSpeech.QUEUE_FLUSH
    ) {
        android.util.Log.d(TAG, "TTS engine: System")
        if (!systemTtsReady || tts == null) {
            android.util.Log.e(TAG, "System TTS not ready")
            return
        }

        val locale = detectLocaleForText(languageSample)
        val langResult = tts?.setLanguage(locale)
        if (langResult == android.speech.tts.TextToSpeech.LANG_MISSING_DATA ||
            langResult == android.speech.tts.TextToSpeech.LANG_NOT_SUPPORTED) {
            android.util.Log.w(TAG, "System TTS: locale '$locale' not supported, using device default")
            tts?.setLanguage(java.util.Locale.getDefault())
        } else {
            // Prefer an offline native voice, but fall back to network voices instead
            // of discarding them (Samsung's Korean voice is often network-only, and
            // dropping it forces the engine to fall back to its Chinese default).
            val nativeVoice = tts?.voices
                ?.asSequence()
                ?.filter { it.locale.language == locale.language }
                ?.sortedBy { if (it.isNetworkConnectionRequired) 1 else 0 }
                ?.firstOrNull()
            if (nativeVoice != null) {
                tts?.voice = nativeVoice
                android.util.Log.d(
                    TAG,
                    "System TTS: voice=${nativeVoice.name}, network=${nativeVoice.isNetworkConnectionRequired}"
                )
            }
        }

        tts?.setSpeechRate(settings?.systemTtsSpeechRate ?: 1.0f)
        tts?.setPitch(settings?.systemTtsPitch ?: 1.0f)
        val cleaned = sanitizeForTts(text, locale)
        tts?.speak(cleaned, queueMode, null, null)
    }

    // ── Audio playback ───────────────────────────────────

    internal suspend fun playAudioData(audioData: ByteArray) {
        var tempFile: java.io.File? = null
        try {
            // Blocking disk I/O must not run on the main thread
            val file = withContext(Dispatchers.IO) {
                val file = java.io.File.createTempFile("tts_", ".mp3", context.cacheDir)
                tempFile = file
                java.io.FileOutputStream(file).use { it.write(audioData) }
                file
            }
            withContext(mainDispatcher) {
                val player = android.media.MediaPlayer()
                val playback = Playback(player, file)
                // Registered before it starts, so an interruption from now on can release it.
                currentPlayback.set(playback)
                try {
                    startPlayback(playback)
                } catch (e: Exception) {
                    finishPlayback(playback, player)
                    throw e
                }
                if (!isActive) finishPlayback(playback, player)
            }
        } catch (e: CancellationException) {
            tempFile?.let(::deleteAudioFile)
            throw e
        } catch (e: Exception) {
            tempFile?.let(::deleteAudioFile)
            android.util.Log.e(TAG, "Failed to play audio", e)
        }
    }

    /** Interrupted playback may have deleted the file already. */
    private fun deleteAudioFile(file: java.io.File) {
        if (file.exists() && !file.delete()) {
            android.util.Log.w(TAG, "Failed to delete temporary TTS audio")
        }
    }

    private fun startPlayback(playback: Playback) {
        playback.player.apply {
            setDataSource(playback.file.absolutePath)
            setAudioAttributes(
                android.media.AudioAttributes.Builder()
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                    .setUsage(android.media.AudioAttributes.USAGE_ASSISTANT)
                    .build()
            )
            setOnCompletionListener { mp -> finishPlayback(playback, mp) }
            setOnErrorListener { mp, _, _ ->
                finishPlayback(playback, mp)
                true
            }
            prepare()
            start()
        }
    }

    /** Releases a clip exactly once, whether it completed, failed or was interrupted. */
    private fun finishPlayback(playback: Playback, player: android.media.MediaPlayer) {
        if (!playback.finished.complete(Unit)) return
        currentPlayback.compareAndSet(playback, null)
        player.release()
        deleteAudioFile(playback.file)
    }

    // ── Lifecycle ────────────────────────────────────────

    fun shutdown() {
        ttsScope.cancel()
        interruptSpeech()
        tts?.stop()
        tts?.shutdown()
        tts = null
    }

    private fun detectLocaleForText(text: String): java.util.Locale {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return java.util.Locale.getDefault()

        return when {
            trimmed.any { it in '\uAC00'..'\uD7AF' } -> java.util.Locale.KOREAN
            trimmed.any { it in '\u4E00'..'\u9FFF' } -> java.util.Locale.TRADITIONAL_CHINESE
            trimmed.any { it in '\u3040'..'\u30FF' } -> java.util.Locale.JAPANESE
            else -> java.util.Locale.getDefault()
        }
    }

    /**
     * Strip characters that the resolved TTS locale cannot pronounce natively.
     * Currently used to remove embedded Han characters from Korean output, which
     * would otherwise be read by Samsung TTS using its Chinese voice mid-sentence.
     */
    internal fun sanitizeForTts(text: String, locale: java.util.Locale): String =
        when (locale.language) {
            "ko" -> text.filter { it !in '\u4E00'..'\u9FFF' }
                        .replace(Regex("\\s{2,}"), " ").trim()
            else -> text
        }
}
