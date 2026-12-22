// SPDX-License-Identifier: Apache-2.0
package com.example.rokidglasses.viewmodel

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.rokidcommon.protocol.AiStreamShownPayload
import com.example.rokidcommon.protocol.Message
import com.example.rokidcommon.protocol.MessageType
import com.example.rokidglasses.R
import com.example.rokidglasses.sdk.CxrServiceManager
import com.example.rokidglasses.sdk.UnifiedCameraManager
import com.example.rokidglasses.service.BluetoothClientState
import com.example.rokidglasses.service.BluetoothSppClient
import com.example.rokidglasses.testutil.returnsSuccess
import com.google.common.truth.Truth.assertThat
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

/** What the glasses tell the phone about the wait for the first text of an answer (ADR 0007). */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class FirstTextReportTest {

    private val fromPhone = MutableSharedFlow<Message>(extraBufferCapacity = 32)
    private val sent = CopyOnWriteArrayList<Message>()
    private lateinit var context: Context
    private lateinit var model: GlassesViewModel

    private val undrawn get() = model.uiState.value.undrawnStreamId
    private val reports get() = sent.filter { it.type == MessageType.AI_STREAM_SHOWN }
        .map { AiStreamShownPayload.fromJson(it.payload)!! }

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        context = ApplicationProvider.getApplicationContext()
        mockkObject(CxrServiceManager.Companion)
        every { CxrServiceManager.isSdkAvailable() } returns false
        mockkConstructor(BluetoothSppClient::class, UnifiedCameraManager::class)
        every { anyConstructed<BluetoothSppClient>().messageFlow } returns fromPhone
        every { anyConstructed<BluetoothSppClient>().connectionState } returns
            MutableStateFlow(BluetoothClientState.CONNECTED)
        every { anyConstructed<BluetoothSppClient>().connectedDeviceName } returns MutableStateFlow(null)
        every { anyConstructed<BluetoothSppClient>().getPairedDevices() } returns emptyList()
        coEvery { anyConstructed<BluetoothSppClient>().sendMessage(any()) } answers { sent += firstArg<Message>(); true }
        coEvery { anyConstructed<UnifiedCameraManager>().initialize() } returnsSuccess Unit
        every { anyConstructed<UnifiedCameraManager>().getCameraTypeName() } returns "Camera2 API"
        model = GlassesViewModel(context)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        unmockkAll()
    }

    private fun pass(ms: Long) = ShadowSystemClock.advanceBy(Duration.ofMillis(ms))

    /** Ends a recording and waits for the part that runs on Dispatchers.IO; nothing was recorded. */
    private fun ask() {
        model.stopRecording()
        val deadline = System.currentTimeMillis() + 5_000
        while (model.uiState.value.displayText != context.getString(R.string.no_voice_detected)) {
            check(System.currentTimeMillis() < deadline) { "last state was ${model.uiState.value}" }
            Thread.sleep(10)
        }
    }

    private suspend fun delta(seq: Int, text: String, id: String = "s") =
        fromPhone.emit(Message.aiStreamDelta(id, seq, text))

    @Test
    fun `the first visible text is reported once, when it is drawn`() = runBlocking<Unit> {
        ask()
        pass(2_000)
        delta(0, "\n")
        assertThat(undrawn).isNull()

        delta(1, "Hello")
        assertThat(undrawn).isEqualTo("s")
        assertThat(reports).isEmpty()

        pass(30)
        model.onAnswerDrawn("s")
        // Chunk 1 made it visible; chunk 0 was blank.
        assertThat(reports).containsExactly(AiStreamShownPayload("s", 1, 2_030))
        assertThat(undrawn).isNull()

        delta(2, " there")
        fromPhone.emit(Message.aiStreamEnd("s", 3, "Hello there"))
        model.onAnswerDrawn("s")
        assertThat(undrawn).isNull()
        assertThat(reports).hasSize(1)
    }

    @Test
    fun `text that only appears with the end marker is reported too`() = runBlocking<Unit> {
        ask()
        pass(1_500)
        fromPhone.emit(Message.aiStreamEnd("s", 4, "Whole answer"))
        model.onAnswerDrawn("s")

        assertThat(reports).containsExactly(AiStreamShownPayload("s", 4, 1_500))
    }

    @Test
    fun `an answer without a recording is not timed`() = runBlocking<Unit> {
        delta(0, "Hello")
        assertThat(undrawn).isNull()

        // Neither is a second answer after the same recording.
        ask()
        delta(0, "One", id = "s1")
        model.onAnswerDrawn("s1")
        delta(0, "Two", id = "s2")
        assertThat(undrawn).isNull()
        model.onAnswerDrawn("s2")
        assertThat(reports.map { it.streamId }).containsExactly("s1")
    }

    @Test
    fun `an answer that is gone before it was drawn is not reported`() = runBlocking<Unit> {
        ask()
        delta(0, "Hello")
        fromPhone.emit(Message.aiError("connection reset"))
        assertThat(undrawn).isNull()

        model.onAnswerDrawn("s")
        assertThat(reports).isEmpty()
    }

    @Test
    fun `a late confirmation for another answer is ignored`() = runBlocking<Unit> {
        ask()
        delta(0, "Hello")
        model.onAnswerDrawn("older")

        assertThat(undrawn).isEqualTo("s")
        assertThat(reports).isEmpty()
    }
}
