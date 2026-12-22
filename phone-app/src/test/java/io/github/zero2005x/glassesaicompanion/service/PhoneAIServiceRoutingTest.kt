// SPDX-License-Identifier: Apache-2.0
package io.github.zero2005x.glassesaicompanion.service

import androidx.room.Room
import com.example.rokidcommon.protocol.AiStreamPayload
import com.example.rokidcommon.protocol.GlassesDisplayMetrics
import com.example.rokidcommon.protocol.Message
import com.example.rokidcommon.protocol.MessageType
import io.github.zero2005x.glassesaicompanion.R
import io.github.zero2005x.glassesaicompanion.ai.catalog.ProviderApiException
import io.github.zero2005x.glassesaicompanion.ai.catalog.ProviderErrorKind
import io.github.zero2005x.glassesaicompanion.data.AiProvider
import io.github.zero2005x.glassesaicompanion.data.ApiSettings
import io.github.zero2005x.glassesaicompanion.data.AvailableModels
import io.github.zero2005x.glassesaicompanion.data.RoutingReason
import io.github.zero2005x.glassesaicompanion.data.SettingsRepository
import io.github.zero2005x.glassesaicompanion.data.db.AppDatabase
import io.github.zero2005x.glassesaicompanion.data.db.ConversationRepository
import io.github.zero2005x.glassesaicompanion.data.db.MessageRole
import io.github.zero2005x.glassesaicompanion.data.db.RecordingRepository
import io.github.zero2005x.glassesaicompanion.data.db.RoutingMetricEntity
import io.github.zero2005x.glassesaicompanion.data.db.RoutingMetricsRecorder
import io.github.zero2005x.glassesaicompanion.service.ai.AiServiceProvider
import io.github.zero2005x.glassesaicompanion.service.ai.AiStreamEvent
import io.github.zero2005x.glassesaicompanion.service.ai.ChatErrorSource
import io.github.zero2005x.glassesaicompanion.service.ai.RoutedReply
import io.github.zero2005x.glassesaicompanion.service.cxr.CxrGlassesBridge
import io.github.zero2005x.glassesaicompanion.service.photo.PhotoData
import io.github.zero2005x.glassesaicompanion.service.photo.PhotoRepository
import com.google.common.truth.Truth.assertThat
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowSystemClock
import java.io.File
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.time.Duration
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import io.github.zero2005x.glassesaicompanion.data.db.Message as StoredMessage

/**
 * How [PhoneAIService] routes a question and reports what went wrong. The service is
 * built without `onCreate` (so nothing touches a radio, a database or the Rokid SDK) and
 * its collaborators are put in place directly; the private entry points are then driven
 * the way the glasses and the recorder drive them.
 */
@RunWith(RobolectricTestRunner::class)
class PhoneAIServiceRoutingTest {

    private lateinit var service: PhoneAIService
    private lateinit var bluetooth: BluetoothSppManager
    private val toGlasses = mutableListOf<Message>()
    private var settings = ApiSettings(geminiApiKey = "key")
    private val settingsRepository = mockk<SettingsRepository>(relaxed = true)

    // What was queued for speech, and how often it was silenced.
    private val spoken = mutableListOf<String>()
    private var silenced = 0

    private fun recordingTts(): TextToSpeechService = mockk<TextToSpeechService>(relaxed = true).also { tts ->
        every { tts.openQueue() } answers {
            mockk<SpeechQueue>(relaxed = true).also { queue ->
                every { queue.enqueue(any()) } answers { spoken += firstArg<String>() }
                every { queue.cancel() } answers { silenced++ }
            }
        }
    }

    @Before
    fun setUp() {
        service = Robolectric.buildService(PhoneAIService::class.java).get()
        mockkObject(SettingsRepository.Companion)
        every { SettingsRepository.getInstance(any()) } returns settingsRepository
        every { settingsRepository.getSettings() } answers { settings }
        bluetooth = mockk(relaxed = true)
        coEvery { bluetooth.sendMessage(capture(toGlasses)) } returns true
        set("bluetoothManager", bluetooth)
        ServiceBridge.reset()
    }

    @After
    fun tearDown() {
        unmockkAll()
        ServiceBridge.reset()
    }

    // ==================== Reflection helpers ====================

    private fun set(name: String, value: Any?) {
        PhoneAIService::class.java.getDeclaredField(name).apply { isAccessible = true }.set(service, value)
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> get(name: String): T =
        PhoneAIService::class.java.getDeclaredField(name).apply { isAccessible = true }.get(service) as T

    private fun method(name: String) = PhoneAIService::class.java.declaredMethods
        .first { it.name == name }.apply { isAccessible = true }

    /** Invokes a private `suspend` function: the compiled method takes the continuation last. */
    @Suppress("UNCHECKED_CAST")
    private suspend fun <T> call(name: String, vararg args: Any?): T =
        suspendCoroutineUninterceptedOrReturn<Any?> { continuation ->
            try {
                method(name).invoke(service, *arrayOf(*args, continuation))
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        } as T

    /** Invokes a private function that is not `suspend`. */
    @Suppress("UNCHECKED_CAST")
    private fun <T> callPlain(name: String, vararg args: Any?): T = try {
        method(name).invoke(service, *args) as T
    } catch (e: InvocationTargetException) {
        throw e.targetException
    }

    private fun CoroutineScope.collectConversation(into: MutableList<Message>): Job =
        launch(Dispatchers.Unconfined) { ServiceBridge.conversationFlow.collect { into += it } }

    private fun stored(index: Int, role: MessageRole, content: String, hasImage: Boolean = false) = StoredMessage(
        id = "m$index", conversationId = "voice-1", role = role, content = content,
        createdAt = index.toLong(), tokenCount = null, modelId = null, hasImage = hasImage,
        imagePath = null, finishReason = null, errorMessage = null
    )

    private fun photo() = PhotoData(
        id = "p1", filePath = "photo.jpg", timestamp = 0, width = 1, height = 1, sizeBytes = 3, transferTimeMs = 0
    )

    // ==================== Display metrics from the glasses ====================

    @Test
    fun `display metrics from the glasses switch the camera to SPP and drop the legacy link`() = runBlocking {
        val cxr = mockk<CxrGlassesBridge>(relaxed = true)
        val pending = Job()
        set("cxrBridge", cxr)
        set("pendingCxrInit", pending)
        val metrics = GlassesDisplayMetrics(480, 640, 1.5f, 1.2f)

        call<Unit>("handleGlassesMessage", Message(type = MessageType.DISPLAY_METRICS, payload = metrics.toJson()))

        verify { settingsRepository.updateGlassesDisplayMetrics(metrics) }
        verify { cxr.onSppDisconnected() }
        assertThat(pending.isCancelled).isTrue()
        assertThat(get<Boolean>("companionCamera")).isTrue()
        assertThat(get<Boolean>("companionStreaming")).isTrue()
    }

    @Test
    fun `metrics from glasses without the SPP camera are stored but keep the legacy link`() = runBlocking {
        val cxr = mockk<CxrGlassesBridge>(relaxed = true)
        val pending = Job()
        set("cxrBridge", cxr)
        set("pendingCxrInit", pending)
        val legacy = """{"widthPx":480,"heightPx":640,"density":1.5,"fontScale":1.2}"""

        call<Unit>("handleGlassesMessage", Message(type = MessageType.DISPLAY_METRICS, payload = legacy))

        verify { settingsRepository.updateGlassesDisplayMetrics(GlassesDisplayMetrics(480, 640, 1.5f, 1.2f)) }
        verify(exactly = 0) { cxr.onSppDisconnected() }
        assertThat(pending.isCancelled).isFalse()
        assertThat(get<Boolean>("companionCamera")).isFalse()
        assertThat(get<Boolean>("companionStreaming")).isFalse()
    }

    @Test
    fun `unreadable metrics change nothing`() = runBlocking {
        call<Unit>("handleGlassesMessage", Message(type = MessageType.DISPLAY_METRICS, payload = "{}"))
        call<Unit>("handleGlassesMessage", Message(type = MessageType.DISPLAY_METRICS, payload = null))

        verify(exactly = 0) { settingsRepository.updateGlassesDisplayMetrics(any()) }
        assertThat(get<Boolean>("companionCamera")).isFalse()
    }

    // ==================== Context handed to the router ====================

    @Test
    fun `a spoken question is answered with the recent voice conversation as context`() = runBlocking {
        val prompts = mutableListOf<String>()
        val repo = mockk<ConversationRepository>(relaxed = true)
        val turns = (1..14).map { stored(it, if (it % 2 == 1) MessageRole.USER else MessageRole.ASSISTANT, "turn $it") }
        coEvery { repo.getMessagesForConversationSync("voice-1") } returns
            turns.take(10) +
            stored(15, MessageRole.SYSTEM, "internal note") +
            stored(16, MessageRole.USER, "image turn", hasImage = true) +
            turns.drop(10) +
            // The question itself is already stored by the time it is answered.
            stored(17, MessageRole.USER, "what now")
        set("aiService", Answering("answer") { prompts += it })
        set("conversationRepository", repo)
        set("currentVoiceConversationId", "voice-1")

        val reply = call<RoutedReply>("replyToTranscript", "what now", settings)

        assertThat(reply.text).isEqualTo("answer")
        assertThat(reply.error).isNull()
        val prompt = prompts.single()
        assertThat(prompt).contains("user: turn 9")
        assertThat(prompt).contains("assistant: turn 14")
        // Only the most recent turns are used, and system notes and images are not context.
        assertThat(prompt).doesNotContain("turn 8")
        assertThat(prompt).doesNotContain("internal note")
        assertThat(prompt).doesNotContain("image turn")
        assertThat(prompt).endsWith("Current question: what now")
    }

    @Test
    fun `a question with no conversation yet is sent on its own`() = runBlocking<Unit> {
        val prompts = mutableListOf<String>()
        set("aiService", Answering("answer") { prompts += it })

        call<RoutedReply>("replyToTranscript", "first question", settings)

        assertThat(prompts).containsExactly("first question")
    }

    @Test
    fun `a different last message is kept as history instead of being dropped`() = runBlocking {
        val prompts = mutableListOf<String>()
        val repo = mockk<ConversationRepository>(relaxed = true)
        coEvery { repo.getMessagesForConversationSync("voice-1") } returns listOf(
            stored(1, MessageRole.ASSISTANT, "a reply"),
            stored(2, MessageRole.USER, "an unrelated question")
        )
        set("aiService", Answering("answer") { prompts += it })
        set("conversationRepository", repo)
        set("currentVoiceConversationId", "voice-1")

        call<RoutedReply>("replyToTranscript", "what now", settings)

        assertThat(prompts.single()).contains("user: an unrelated question")
        assertThat(prompts.single()).contains("assistant: a reply")
    }

    // ==================== Spoken questions ====================

    @Test
    fun `a spoken question is answered, shown, saved and spoken`() = runBlocking<Unit> {
        val repo = mockk<ConversationRepository>(relaxed = true)
        val recordings = mockk<RecordingRepository>(relaxed = true)
        val tts = recordingTts()
        val speech = mockk<AiServiceProvider>(relaxed = true)
        coEvery { speech.transcribe(any(), any()) } returns SpeechResult.Success("what time is it")
        set("aiService", Answering("**bold** answer"))
        set("speechService", speech)
        set("conversationRepository", repo)
        set("recordingRepository", recordings)
        set("ttsService", tts)
        set("currentVoiceConversationId", "voice-1")
        val seen = mutableListOf<Message>()
        val collector = collectConversation(seen)
        val modelId = settings.getCurrentModelId()

        call<Unit>("processVoiceData", ByteArray(2_000))
        collector.cancel()

        assertThat(toGlasses.map { it.type }).containsAtLeast(
            MessageType.AI_PROCESSING, MessageType.USER_TRANSCRIPT,
            MessageType.AI_PROCESSING, MessageType.AI_RESPONSE_TEXT
        ).inOrder()
        assertThat(toGlasses.last().payload).isEqualTo("bold answer")
        assertThat(seen.map { it.type }).containsAtLeast(
            MessageType.USER_TRANSCRIPT, MessageType.AI_RESPONSE_TEXT
        ).inOrder()
        coVerify { repo.addUserMessage("voice-1", "what time is it", any()) }
        // Routing is off, so no routing reason is stored with the answer.
        coVerify {
            repo.addAssistantMessage(eq("voice-1"), eq("bold answer"), eq(modelId), any(), any(), isNull())
        }
        coVerify {
            recordings.saveGlassesRecording(
                any(), eq("what time is it"), eq("bold answer"), eq("GEMINI"), eq(modelId), any()
            )
        }
        assertThat(spoken).containsExactly("bold answer")
    }

    @Test
    fun `with routing on the stored answer carries the routing reason`() = runBlocking {
        settings = settings.copy(decisionRoutingEnabled = true)
        val repo = mockk<ConversationRepository>(relaxed = true)
        val speech = mockk<AiServiceProvider>(relaxed = true)
        coEvery { speech.transcribe(any(), any()) } returns SpeechResult.Success("explain gravity")
        set("aiService", Answering("answer"))
        set("speechService", speech)
        set("conversationRepository", repo)
        set("currentVoiceConversationId", "voice-1")

        call<Unit>("processVoiceData", ByteArray(2_000))

        // No decision key is configured, so the routing stays uncertain and the primary answers.
        coVerify {
            repo.addAssistantMessage(
                eq("voice-1"), eq("answer"), any(), any(), any(),
                match { it != null && JSONObject(it).getString("code") == "uncertain" }
            )
        }
    }

    @Test
    fun `a failed spoken question is reported and never stored as an answer`() = runBlocking {
        val repo = mockk<ConversationRepository>(relaxed = true)
        val speech = mockk<AiServiceProvider>(relaxed = true)
        coEvery { speech.transcribe(any(), any()) } returns SpeechResult.Success("what time is it")
        set("aiService", Failing(IOException("upstream down")))
        set("speechService", speech)
        set("conversationRepository", repo)
        set("currentVoiceConversationId", "voice-1")
        val seen = mutableListOf<Message>()
        val collector = collectConversation(seen)

        call<Unit>("processVoiceData", ByteArray(2_000))
        collector.cancel()

        val expected = RoutingReason.failure(service, "upstream down")
        assertThat(toGlasses.last().type).isEqualTo(MessageType.AI_ERROR)
        assertThat(toGlasses.last().payload).isEqualTo(expected)
        assertThat(seen.last().type).isEqualTo(MessageType.AI_ERROR)
        assertThat(seen.last().payload).isEqualTo(expected)
        coVerify(exactly = 0) {
            repo.addAssistantMessage(any(), any(), any(), any(), any(), any())
        }
    }

    @Test
    fun `a spoken question streams deltas and end marker when glasses advertise streaming`() = runBlocking<Unit> {
        val repo = mockk<ConversationRepository>(relaxed = true)
        val recordings = mockk<RecordingRepository>(relaxed = true)
        val tts = recordingTts()
        val speech = mockk<AiServiceProvider>(relaxed = true)
        coEvery { speech.transcribe(any(), any()) } returns SpeechResult.Success("stream it")
        set("aiService", Streaming(listOf(
            AiStreamEvent.TextDelta("**Hello** "),
            AiStreamEvent.TextDelta(""),
            AiStreamEvent.TextDelta("world!"),
            AiStreamEvent.Completed("**Hello** world!")
        )))
        set("speechService", speech)
        set("conversationRepository", repo)
        set("recordingRepository", recordings)
        set("ttsService", tts)
        set("currentVoiceConversationId", "voice-1")
        call<Unit>("handleGlassesMessage", Message(
            type = MessageType.DISPLAY_METRICS,
            payload = GlassesDisplayMetrics(480, 640, 1.5f, 1.0f).toJson()
        ))
        toGlasses.clear()
        val seen = mutableListOf<Message>()
        val collector = collectConversation(seen)

        call<Unit>("processVoiceData", ByteArray(2_000))
        collector.cancel()

        assertThat(toGlasses.map { it.type }).containsExactly(
            MessageType.AI_PROCESSING,
            MessageType.USER_TRANSCRIPT,
            MessageType.AI_PROCESSING,
            MessageType.AI_STREAM_DELTA,
            MessageType.AI_STREAM_DELTA,
            MessageType.AI_STREAM_END
        ).inOrder()
        val d0 = AiStreamPayload.fromJson(toGlasses[3].payload)!!
        val d1 = AiStreamPayload.fromJson(toGlasses[4].payload)!!
        val end = AiStreamPayload.fromJson(toGlasses[5].payload)!!
        assertThat(d0).isEqualTo(AiStreamPayload(d0.streamId, 0, "**Hello** "))
        assertThat(d1).isEqualTo(AiStreamPayload(d0.streamId, 1, "world!"))
        assertThat(end).isEqualTo(AiStreamPayload(d0.streamId, 2, "Hello world!"))
        assertThat(seen.last().type).isEqualTo(MessageType.AI_RESPONSE_TEXT)
        assertThat(seen.last().payload).isEqualTo("Hello world!")
        assertThat(spoken).containsExactly("Hello world!")
    }

    @Test
    fun `a spoken question keeps the whole-answer fallback when glasses do not advertise streaming`() = runBlocking {
        val speech = mockk<AiServiceProvider>(relaxed = true)
        coEvery { speech.transcribe(any(), any()) } returns SpeechResult.Success("fallback please")
        set("aiService", Streaming(listOf(
            AiStreamEvent.TextDelta("**Hello** "),
            AiStreamEvent.TextDelta("legacy!"),
            AiStreamEvent.Completed("**Hello** legacy!")
        )))
        set("speechService", speech)
        call<Unit>("handleGlassesMessage", Message(
            type = MessageType.DISPLAY_METRICS,
            payload = GlassesDisplayMetrics(480, 640, 1.5f, 1.0f).toJson(textStreaming = false)
        ))
        toGlasses.clear()

        call<Unit>("processVoiceData", ByteArray(2_000))

        assertThat(toGlasses.none { it.type == MessageType.AI_STREAM_DELTA || it.type == MessageType.AI_STREAM_END }).isTrue()
        assertThat(toGlasses.last().type).isEqualTo(MessageType.AI_RESPONSE_TEXT)
        assertThat(toGlasses.last().payload).isEqualTo("Hello legacy!")
    }

    @Test
    fun `a mid-stream error sends AI_ERROR and never commits or speaks partial answers`() = runBlocking {
        val repo = mockk<ConversationRepository>(relaxed = true)
        val recordings = mockk<RecordingRepository>(relaxed = true)
        val tts = recordingTts()
        val speech = mockk<AiServiceProvider>(relaxed = true)
        coEvery { speech.transcribe(any(), any()) } returns SpeechResult.Success("will fail")
        set("aiService", Streaming(listOf(
            AiStreamEvent.TextDelta("Half answer "),
            AiStreamEvent.Error(ProviderErrorKind.SERVICE_UNAVAILABLE, "connection reset", 503)
        )))
        set("speechService", speech)
        set("conversationRepository", repo)
        set("recordingRepository", recordings)
        set("ttsService", tts)
        set("currentVoiceConversationId", "voice-1")
        set("companionStreaming", true)

        call<Unit>("processVoiceData", ByteArray(2_000))

        assertThat(toGlasses.none { it.type == MessageType.AI_STREAM_END || it.type == MessageType.AI_RESPONSE_TEXT }).isTrue()
        assertThat(toGlasses.last().type).isEqualTo(MessageType.AI_ERROR)
        assertThat(toGlasses.last().payload).isEqualTo(RoutingReason.failure(service, "connection reset"))
        coVerify(exactly = 0) { repo.addAssistantMessage(any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { recordings.saveGlassesRecording(any(), any(), any(), any(), any(), any()) }
        assertThat(spoken).isEmpty()
    }

    @Test
    fun `a markdown-only answer that cleans to blank goes out as AI_ERROR`() = runBlocking {
        val speech = mockk<AiServiceProvider>(relaxed = true)
        coEvery { speech.transcribe(any(), any()) } returns SpeechResult.Success("code block only")
        set("aiService", Streaming(listOf(
            AiStreamEvent.TextDelta("```ignored```"),
            AiStreamEvent.Completed("```ignored```")
        )))
        set("speechService", speech)
        set("companionStreaming", true)

        call<Unit>("processVoiceData", ByteArray(2_000))

        assertThat(toGlasses.none { it.type == MessageType.AI_STREAM_END }).isTrue()
        assertThat(toGlasses.last().type).isEqualTo(MessageType.AI_ERROR)
        assertThat(toGlasses.last().payload).isEqualTo(RoutingReason.failure(service, "empty_response"))
    }

    private fun askWith(service: AiServiceProvider, tts: TextToSpeechService = recordingTts()): TextToSpeechService {
        val speech = mockk<AiServiceProvider>(relaxed = true)
        coEvery { speech.transcribe(any(), any()) } returns SpeechResult.Success("a question")
        set("aiService", service)
        set("speechService", speech)
        set("ttsService", tts)
        return tts
    }

    @Test
    fun `sentences are spoken while the answer is still being generated`() = runBlocking {
        val spokenAtDelta = mutableListOf<List<String>>()
        askWith(Scripted {
            emit(AiStreamEvent.TextDelta("**First** one. Sec"))
            spokenAtDelta += spoken.toList()
            emit(AiStreamEvent.TextDelta("ond one. Last"))
            spokenAtDelta += spoken.toList()
            emit(AiStreamEvent.Completed("**First** one. Second one. Last"))
        })

        call<Unit>("processVoiceData", ByteArray(2_000))

        assertThat(spokenAtDelta).containsExactly(
            listOf("First one."), listOf("First one.", "Second one.")
        ).inOrder()
        assertThat(spoken).containsExactly("First one.", "Second one.", "Last").inOrder()
        assertThat(silenced).isEqualTo(0)
    }

    @Test
    fun `an answer that fails after a sentence is silenced at once`() = runBlocking {
        askWith(Streaming(listOf(
            AiStreamEvent.TextDelta("A finished sentence. An unfinished"),
            AiStreamEvent.Error(ProviderErrorKind.SERVICE_UNAVAILABLE, "connection reset", 503)
        )))

        call<Unit>("processVoiceData", ByteArray(2_000))

        assertThat(silenced).isEqualTo(1)
        assertThat(spoken).containsExactly("A finished sentence.")
        assertThat(toGlasses.last().type).isEqualTo(MessageType.AI_ERROR)
    }

    @Test
    fun `an error text returned as an answer is never shown or spoken`() = runBlocking {
        set("companionStreaming", true)
        askWith(Streaming(listOf(
            AiStreamEvent.TextDelta("Err"),
            AiStreamEvent.TextDelta("or: quota exceeded. Try later."),
            AiStreamEvent.Completed("Error: quota exceeded. Try later.")
        )))

        call<Unit>("processVoiceData", ByteArray(2_000))

        assertThat(spoken).isEmpty()
        assertThat(toGlasses.map { it.type }).doesNotContain(MessageType.AI_STREAM_DELTA)
        assertThat(toGlasses.last().type).isEqualTo(MessageType.AI_ERROR)
    }

    @Test
    fun `starting a new question stops speech and keeps the old answer off the glasses`() = runBlocking {
        val repo = mockk<ConversationRepository>(relaxed = true)
        set("companionStreaming", true)
        set("conversationRepository", repo)
        set("currentVoiceConversationId", "voice-1")
        lateinit var tts: TextToSpeechService
        tts = askWith(Scripted {
            emit(AiStreamEvent.TextDelta("Old one. "))
            call<Unit>("handleGlassesMessage", Message(type = MessageType.VOICE_START))
            emit(AiStreamEvent.TextDelta("Old two."))
            emit(AiStreamEvent.Completed("Old one. Old two."))
        })

        call<Unit>("processVoiceData", ByteArray(2_000))

        verify(exactly = 1) { tts.stopSpeaking() }
        verify(exactly = 1) { tts.openQueue() }
        assertThat(toGlasses.count { it.type == MessageType.AI_STREAM_DELTA }).isEqualTo(1)
        assertThat(toGlasses.map { it.type }).doesNotContain(MessageType.AI_STREAM_END)
        // It was still answered, so it stays in the history on the phone.
        coVerify { repo.addAssistantMessage(eq("voice-1"), eq("Old one. Old two."), any(), any(), any(), any()) }
    }

    @Test
    fun `an outdated answer that has not spoken yet does not interrupt the newer one`() = runBlocking {
        lateinit var tts: TextToSpeechService
        tts = askWith(Scripted {
            call<Unit>("handleGlassesMessage", Message(type = MessageType.VOICE_CANCEL))
            emit(AiStreamEvent.TextDelta("Too late. "))
            emit(AiStreamEvent.Completed("Too late. "))
        })

        call<Unit>("processVoiceData", ByteArray(2_000))

        verify(exactly = 1) { tts.stopSpeaking() }
        verify(exactly = 0) { tts.openQueue() }
    }

    @Test
    fun `a crash while answering silences the answer and is reported`() = runBlocking {
        val recordings = mockk<RecordingRepository>(relaxed = true)
        val broken = mockk<ConversationRepository>(relaxed = true)
        coEvery { broken.getMessagesForConversationSync(any()) } throws IllegalStateException("db closed")
        set("recordingRepository", recordings)
        set("conversationRepository", broken)
        set("currentVoiceConversationId", "voice-1")
        askWith(Answering("never reached"))

        call<Unit>("processVoiceData", ByteArray(2_000))

        assertThat(spoken).isEmpty()
        assertThat(toGlasses.last().type).isEqualTo(MessageType.AI_ERROR)
        assertThat(toGlasses.last().payload).contains("db closed")
    }

    // ==================== Time to first text ====================

    private fun pass(ms: Long) = ShadowSystemClock.advanceBy(Duration.ofMillis(ms))

    /** Answers a question that took 400 ms to recognise, then returns its metrics row once [done]. */
    private suspend fun metricFor(service: AiServiceProvider, done: (RoutingMetricEntity) -> Boolean): RoutingMetricEntity {
        val database = Room.inMemoryDatabaseBuilder(this.service, AppDatabase::class.java)
            .allowMainThreadQueries().build()
        try {
            set("routingMetrics", RoutingMetricsRecorder(database.routingMetricDao()))
            askWith(service)
            val speech = mockk<AiServiceProvider>(relaxed = true)
            coEvery { speech.transcribe(any(), any()) } answers { pass(400); SpeechResult.Success("a question") }
            set("speechService", speech)

            call<Unit>("processVoiceData", ByteArray(2_000))

            // The report is written to the row by a coroutine of the service.
            val deadline = System.currentTimeMillis() + 5_000
            while (true) {
                val row = database.routingMetricDao().getAll().single()
                if (done(row)) return row
                check(System.currentTimeMillis() < deadline) { "last row was $row" }
                delay(10)
            }
        } finally {
            database.close()
        }
    }

    private suspend fun glassesShow(seq: Int, sinceRecordingMs: Long) {
        val streamId = AiStreamPayload.fromJson(toGlasses.last { it.type == MessageType.AI_STREAM_DELTA }.payload)!!.streamId
        call<Unit>("handleGlassesMessage", Message.aiStreamShown(streamId, seq, sinceRecordingMs))
    }

    @Test
    fun `the time to first text on the glasses is split into its parts`() = runBlocking<Unit> {
        set("companionStreaming", true)
        val row = metricFor(Scripted {
            pass(900)
            emit(AiStreamEvent.TextDelta("Hello "))
            glassesShow(seq = 0, sinceRecordingMs = 2_000)
            pass(5_000)
            emit(AiStreamEvent.TextDelta("there."))
            emit(AiStreamEvent.Completed("Hello there."))
        }) { it.timeToFirstTextMs != null }

        assertThat(row.timeToFirstTextMs).isEqualTo(2_000)
        assertThat(row.speechRecognitionMs).isEqualTo(400)
        assertThat(row.modelFirstTextMs).isNotNull()
        // The phone had the question for 400 + 900 ms before it sent the text.
        assertThat(row.bluetoothMs).isEqualTo(700)
    }

    @Test
    fun `without a usable report the time to first text stays empty`() = runBlocking<Unit> {
        set("companionStreaming", true)
        val row = metricFor(Scripted {
            emit(AiStreamEvent.TextDelta("Hello."))
            call<Unit>("handleGlassesMessage", Message(type = MessageType.AI_STREAM_SHOWN, payload = "{}"))
            call<Unit>("handleGlassesMessage", Message.aiStreamShown("another answer", 0, 2_000))
            emit(AiStreamEvent.Completed("Hello."))
        }) { true }

        assertThat(row.timeToFirstTextMs).isNull()
        assertThat(row.bluetoothMs).isNull()
        assertThat(row.speechRecognitionMs).isEqualTo(400)
    }

    @Test
    fun `glasses that do not stream leave only the phone's own parts`() = runBlocking<Unit> {
        val row = metricFor(Streaming(listOf(
            AiStreamEvent.TextDelta("Hello."), AiStreamEvent.Completed("Hello.")
        ))) { true }

        assertThat(get<AnswerTiming?>("answerTiming")).isNull()
        assertThat(row.timeToFirstTextMs).isNull()
        assertThat(row.modelFirstTextMs).isNotNull()
    }

    // ==================== Phone recordings ====================

    private fun recordingFile(): File =
        File.createTempFile("recording", ".wav").apply { writeBytes(ByteArray(2_000)); deleteOnExit() }

    @Test
    fun `a recording is transcribed, answered, saved and pushed to the glasses`() = runBlocking {
        val repo = mockk<ConversationRepository>(relaxed = true)
        val recordings = mockk<RecordingRepository>(relaxed = true)
        val tts = mockk<TextToSpeechService>(relaxed = true)
        val speech = mockk<AiServiceProvider>(relaxed = true)
        coEvery { recordings.getRecordingById(any()) } returns null
        coEvery { speech.transcribe(any(), any()) } returns SpeechResult.Success("remember the milk")
        set("aiService", Answering("Sure, noted."))
        set("speechService", speech)
        set("conversationRepository", repo)
        set("recordingRepository", recordings)
        set("ttsService", tts)
        set("currentVoiceConversationId", "voice-1")
        val modelId = settings.getCurrentModelId()

        call<Unit>("processPhoneRecording", "rec-1", recordingFile().absolutePath)

        coVerify { recordings.updateTranscript("rec-1", "remember the milk") }
        coVerify { recordings.updateAiResponse("rec-1", "Sure, noted.", "GEMINI", modelId) }
        assertThat(toGlasses.map { it.type }).containsAtLeast(
            MessageType.USER_TRANSCRIPT, MessageType.AI_RESPONSE_TEXT
        ).inOrder()
        coVerify {
            repo.addAssistantMessage(eq("voice-1"), eq("Sure, noted."), eq(modelId), any(), any(), isNull())
        }
        verify { tts.speak("Sure, noted.", any()) }
    }

    @Test
    fun `a recording whose question fails is marked with the reason`() = runBlocking {
        val recordings = mockk<RecordingRepository>(relaxed = true)
        val speech = mockk<AiServiceProvider>(relaxed = true)
        coEvery { recordings.getRecordingById(any()) } returns null
        coEvery { speech.transcribe(any(), any()) } returns SpeechResult.Success("remember the milk")
        set("aiService", Failing(IOException("upstream down")))
        set("speechService", speech)
        set("recordingRepository", recordings)

        call<Unit>("processPhoneRecording", "rec-2", recordingFile().absolutePath)

        val expected = RoutingReason.failure(service, "upstream down")
        coVerify { recordings.markError("rec-2", expected) }
        coVerify(exactly = 0) { recordings.updateAiResponse(any(), any(), any(), any()) }
        assertThat(toGlasses.last().type).isEqualTo(MessageType.AI_ERROR)
        assertThat(toGlasses.last().payload).isEqualTo(expected)
    }

    // ==================== Photo analysis ====================

    private fun photoRepository(): PhotoRepository {
        val repo = mockk<PhotoRepository>(relaxed = true)
        coEvery { repo.getPhotoBytes(any()) } returns byteArrayOf(1, 2, 3)
        return repo
    }

    @Test
    fun `a photo with no AI service is reported to the glasses and the phone`() = runBlocking {
        set("photoRepository", photoRepository())
        val seen = mutableListOf<Message>()
        val collector = collectConversation(seen)

        call<Unit>("analyzePhotoWithAI", photo())
        collector.cancel()

        val unavailable = service.getString(R.string.ai_analysis_unavailable)
        val expected = service.getString(
            R.string.photo_analysis_failed, ProviderApiException.sanitize(unavailable)
        )
        assertThat(toGlasses.map { it.type }).containsExactly(MessageType.AI_PROCESSING, MessageType.AI_ERROR).inOrder()
        assertThat(toGlasses.last().payload).isEqualTo(expected)
        assertThat(seen.last().type).isEqualTo(MessageType.AI_ERROR)
        assertThat(seen.last().payload).isEqualTo(expected)
    }

    @Test
    fun `a provider error or an empty description is an error and not an answer`() = runBlocking {
        set("photoRepository", photoRepository())

        set("aiService", Vision("Image analysis failed.", lastChatError = "Invalid API key (HTTP 401)"))
        call<Unit>("analyzePhotoWithAI", photo())
        assertThat(toGlasses.last().type).isEqualTo(MessageType.AI_ERROR)
        assertThat(toGlasses.last().payload).contains("401")

        toGlasses.clear()
        set("aiService", Vision("   "))
        call<Unit>("analyzePhotoWithAI", photo())
        assertThat(toGlasses.last().type).isEqualTo(MessageType.AI_ERROR)
        assertThat(toGlasses.last().payload).contains("empty_response")
        assertThat(toGlasses.map { it.type }).doesNotContain(MessageType.PHOTO_ANALYSIS_RESULT)
    }

    @Test
    fun `a described photo is cleaned, sent to the glasses, shown and spoken`() = runBlocking {
        val tts = mockk<TextToSpeechService>(relaxed = true)
        val data = photo()
        set("photoRepository", photoRepository())
        set("aiService", Vision("**A red bicycle** leaning on a wall."))
        set("ttsService", tts)
        val seen = mutableListOf<Message>()
        val collector = collectConversation(seen)

        call<Unit>("analyzePhotoWithAI", data)
        collector.cancel()

        assertThat(toGlasses.last().type).isEqualTo(MessageType.PHOTO_ANALYSIS_RESULT)
        assertThat(toGlasses.last().payload).isEqualTo("A red bicycle leaning on a wall.")
        assertThat(data.analysisResult).isEqualTo("A red bicycle leaning on a wall.")
        assertThat(seen.last().type).isEqualTo(MessageType.AI_RESPONSE_TEXT)
        verify { tts.speak("A red bicycle leaning on a wall.", any()) }
    }

    // ==================== Model fallbacks ====================

    @Test
    fun `the speech fallback model follows the provider`() {
        assertThat(callPlain<String?>("getSttFallbackModelId", AiProvider.GEMINI)).isEqualTo("gemini-3.8-flash")
        assertThat(callPlain<String?>("getSttFallbackModelId", AiProvider.OPENAI)).isEqualTo("gpt-5-mini")
        assertThat(callPlain<String?>("getSttFallbackModelId", AiProvider.GROQ)).isEqualTo("openai/gpt-oss-120b")
        // Any other provider uses the first model the app lists for it.
        assertThat(callPlain<String?>("getSttFallbackModelId", AiProvider.ANTHROPIC))
            .isEqualTo(AvailableModels.getModelsForProvider(AiProvider.ANTHROPIC).firstOrNull()?.id)
    }

    // ==================== Test doubles ====================

    private class Answering(
        private val answer: String,
        private val onChat: (String) -> Unit = {}
    ) : AiServiceProvider {
        override val provider = AiProvider.GEMINI
        override suspend fun transcribe(pcmAudioData: ByteArray, languageCode: String): SpeechResult =
            SpeechResult.Error("unsupported")
        override suspend fun chat(userMessage: String): String { onChat(userMessage); return answer }
        override suspend fun analyzeImage(imageData: ByteArray, prompt: String): String = "unsupported"
        override fun clearHistory() = Unit
    }

    private class Failing(private val failure: Exception) : AiServiceProvider {
        override val provider = AiProvider.GEMINI
        override suspend fun transcribe(pcmAudioData: ByteArray, languageCode: String): SpeechResult =
            SpeechResult.Error("unsupported")
        override suspend fun chat(userMessage: String): String = throw failure
        override suspend fun analyzeImage(imageData: ByteArray, prompt: String): String = "unsupported"
        override fun clearHistory() = Unit
    }

    private class Vision(
        private val description: String,
        override val lastChatError: String? = null
    ) : AiServiceProvider, ChatErrorSource {
        override val provider = AiProvider.GEMINI
        override suspend fun transcribe(pcmAudioData: ByteArray, languageCode: String): SpeechResult =
            SpeechResult.Error("unsupported")
        override suspend fun chat(userMessage: String): String = "unused"
        override suspend fun analyzeImage(imageData: ByteArray, prompt: String): String = description
        override fun clearHistory() = Unit
    }

    private class Streaming(private val events: List<AiStreamEvent>) : AiServiceProvider {
        override val provider = AiProvider.GEMINI
        override suspend fun transcribe(pcmAudioData: ByteArray, languageCode: String): SpeechResult =
            SpeechResult.Error("unsupported")
        override fun streamChat(userMessage: String): Flow<AiStreamEvent> = flow {
            for (event in events) emit(event)
        }
        override suspend fun chat(userMessage: String): String = error("chat() should not be used on streaming path")
        override suspend fun analyzeImage(imageData: ByteArray, prompt: String): String = "unsupported"
        override fun clearHistory() = Unit
    }

    private class Scripted(
        private val script: suspend kotlinx.coroutines.flow.FlowCollector<AiStreamEvent>.() -> Unit
    ) : AiServiceProvider {
        override val provider = AiProvider.GEMINI
        override suspend fun transcribe(pcmAudioData: ByteArray, languageCode: String): SpeechResult =
            SpeechResult.Error("unsupported")
        override fun streamChat(userMessage: String): Flow<AiStreamEvent> = flow { script() }
        override suspend fun chat(userMessage: String): String = error("chat() should not be used on streaming path")
        override suspend fun analyzeImage(imageData: ByteArray, prompt: String): String = "unsupported"
        override fun clearHistory() = Unit
    }
}
