// SPDX-License-Identifier: Apache-2.0
package com.example.rokidglasses.viewmodel

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.rokidcommon.protocol.GlassesDisplayConfig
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
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** An answer that arrives chunk by chunk (ADR 0007). Pages hold ten characters in these tests. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class GlassesStreamedAnswerTest {

    private val dispatcher = StandardTestDispatcher()
    private val scope = TestScope(dispatcher)
    private val fromPhone = MutableSharedFlow<Message>(extraBufferCapacity = 32)
    private val bluetoothState = MutableStateFlow(BluetoothClientState.CONNECTED)
    private val measured = mutableListOf<String>()
    private lateinit var context: Context
    private lateinit var model: GlassesViewModel

    private val state get() = model.uiState.value
    private fun string(id: Int, vararg args: Any) = context.getString(id, *args)

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        context = ApplicationProvider.getApplicationContext()
        mockkObject(CxrServiceManager.Companion)
        every { CxrServiceManager.isSdkAvailable() } returns false
        mockkConstructor(BluetoothSppClient::class, UnifiedCameraManager::class)
        every { anyConstructed<BluetoothSppClient>().messageFlow } returns fromPhone
        every { anyConstructed<BluetoothSppClient>().connectionState } returns bluetoothState
        every { anyConstructed<BluetoothSppClient>().connectedDeviceName } returns MutableStateFlow(null)
        every { anyConstructed<BluetoothSppClient>().getPairedDevices() } returns emptyList()
        coEvery { anyConstructed<BluetoothSppClient>().sendMessage(any()) } returns true
        coEvery { anyConstructed<UnifiedCameraManager>().initialize() } returnsSuccess Unit
        every { anyConstructed<UnifiedCameraManager>().getCameraTypeName() } returns "Camera2 API"
        model = GlassesViewModel(context)
        model.updateTextLayout { text -> measured += text; text.chunked(10) }
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        unmockkAll()
    }

    private suspend fun TestScope.receive(message: Message) {
        advanceUntilIdle()
        fromPhone.emit(message)
        advanceUntilIdle()
    }

    private suspend fun TestScope.stream(vararg chunks: String, id: String = "s", from: Int = 0) {
        chunks.forEachIndexed { i, chunk -> receive(Message.aiStreamDelta(id, from + i, chunk)) }
    }

    // ==================== Page 1 ====================

    @Test
    fun `the first words replace the spinner and page 1 fills up`() = scope.runTest {
        receive(Message(type = MessageType.AI_PROCESSING, payload = "Thinking"))
        stream("\n")
        assertThat(state.isProcessing).isTrue()

        stream("**Hel", from = 1)
        assertThat(state.isProcessing).isFalse()
        assertThat(state.isStreaming).isTrue()
        assertThat(state.isStreamedAnswer).isTrue()
        assertThat(state.displayText).isEqualTo("Hel")
        assertThat(state.hintText).isEqualTo(string(R.string.ai_thinking))

        stream("lo**", from = 2)
        assertThat(state.displayText).isEqualTo("Hello")
        assertThat(state.isPaginated).isFalse()
    }

    @Test
    fun `overflowing page 1 shows the marker and page 1 stays unchanged`() = scope.runTest {
        stream("0123456789", "abc")
        assertThat(state.displayText).isEqualTo("0123456789")
        assertThat(state.currentPage).isEqualTo(0)
        assertThat(state.totalPages).isEqualTo(2)
        assertThat(state.hintText).isEqualTo(string(R.string.more_marker))

        measured.clear()
        stream("defghijkl", "mnopq", from = 2)
        assertThat(state.displayText).isEqualTo("0123456789")
        assertThat(state.currentPage).isEqualTo(0)
        assertThat(state.totalPages).isEqualTo(3)
        // Full pages are settled: only what follows them is laid out again.
        assertThat(measured).containsExactly("abcdefghijkl", "klmnopq").inOrder()

        receive(Message.aiStreamEnd("s", 4, "0123456789abcdefghijklmnopq"))
        assertThat(state.displayText).isEqualTo("0123456789")
        assertThat(state.isStreaming).isFalse()
        assertThat(state.isStreamedAnswer).isTrue()
        assertThat(state.hintText).isEqualTo(string(R.string.more_marker))
        assertThat(state.aiResponse).isEqualTo("0123456789abcdefghijklmnopq")
    }

    @Test
    fun `an answer that fits one page ends with the usual prompt`() = scope.runTest {
        stream("Short.")
        receive(Message.aiStreamEnd("s", 1, "Short."))
        assertThat(state.displayText).isEqualTo("Short.")
        assertThat(state.hintText).isEqualTo(string(R.string.tap_continue))
    }

    // ==================== Reading while text arrives ====================

    @Test
    fun `the wearer can swipe ahead and is never moved by arriving text`() = scope.runTest {
        stream("0123456789abc")
        model.nextPage()
        assertThat(state.displayText).isEqualTo("abc")
        assertThat(state.hintText).isEqualTo(string(R.string.ai_thinking))

        stream("defghijklm", from = 1)
        assertThat(state.currentPage).isEqualTo(1)
        assertThat(state.displayText).isEqualTo("abcdefghij")
        assertThat(state.hintText).isEqualTo(string(R.string.more_marker))

        receive(Message.aiStreamEnd("s", 2, "0123456789abcdefghijklm"))
        assertThat(state.currentPage).isEqualTo(1)
        assertThat(state.displayText).isEqualTo("abcdefghij")

        model.nextPage()
        assertThat(state.displayText).isEqualTo("klm")
        assertThat(state.hintText).isEqualTo(string(R.string.tap_continue))
        model.previousPage()
        assertThat(state.hintText).isEqualTo(string(R.string.swipe_for_more))
    }

    @Test
    fun `a final answer shorter than the reading position shows its last page`() = scope.runTest {
        stream("0123456789abcdefghijklm")
        model.nextPage()
        model.nextPage()
        receive(Message.aiStreamEnd("s", 1, "0123456789abc"))
        assertThat(state.displayText).isEqualTo("abc")
        assertThat(state.currentPage).isEqualTo(1)
    }

    @Test
    fun `a new layout re-flows the partial answer and later chunks continue from it`() = scope.runTest {
        stream("0123456789abc")
        model.updateTextLayout { it.chunked(5) }
        assertThat(state.displayText).isEqualTo("01234")
        assertThat(state.hintText).isEqualTo(string(R.string.more_marker))
        stream("def", from = 1)
        assertThat(state.totalPages).isEqualTo(4)

        receive(Message(type = MessageType.SYSTEM_CONFIG, payload = GlassesDisplayConfig(fontSizeSp = 30).toJson()))
        assertThat(state.displayText).isEqualTo("0123456789abcdef")
    }

    // ==================== Interruptions ====================

    @Test
    fun `an error removes the partial answer`() = scope.runTest {
        stream("0123456789abc")
        receive(Message.aiError("connection reset"))
        assertThat(state.displayText).isEqualTo(string(R.string.error_prefix, "connection reset"))
        assertThat(state.isPaginated).isFalse()
        assertThat(state.isStreaming).isFalse()

        stream("late", from = 1)
        assertThat(state.displayText).isEqualTo(string(R.string.error_prefix, "connection reset"))
    }

    @Test
    fun `losing the phone removes the partial answer`() = scope.runTest {
        stream("0123456789abc")
        bluetoothState.value = BluetoothClientState.DISCONNECTED
        advanceUntilIdle()
        assertThat(state.displayText).isEqualTo(string(R.string.not_connected))
        assertThat(state.isPaginated).isFalse()
        assertThat(state.isStreaming).isFalse()
    }

    @Test
    fun `a dismissed answer does not come back`() = scope.runTest {
        stream("0123456789abc")
        model.dismissPagination()
        val dismissed = state

        stream("def", from = 1)
        receive(Message.aiStreamEnd("s", 2, "0123456789abcdef"))
        assertThat(state).isEqualTo(dismissed)

        stream("Next", id = "s2")
        assertThat(state.displayText).isEqualTo("Next")
    }

    @Test
    fun `the previous answer never covers up a recording`() = scope.runTest {
        stream("Old answer")
        // Setting the state directly keeps the microphone out of this test.
        val listening = state.copy(isListening = true, displayText = string(R.string.listening))
        GlassesViewModel::class.java.getDeclaredField("_uiState").apply { isAccessible = true }
            .let { @Suppress("UNCHECKED_CAST") (it.get(model) as MutableStateFlow<GlassesUiState>) }
            .value = listening

        stream(" goes on", from = 1)
        receive(Message.aiStreamEnd("s", 2, "Old answer goes on"))
        stream("Another old one", id = "s0")
        assertThat(state).isEqualTo(listening)
    }

    @Test
    fun `chunks after a gap are held back until the complete answer`() = scope.runTest {
        stream("One ")
        stream("three", from = 2)
        assertThat(state.displayText).isEqualTo("One")
        receive(Message.aiStreamEnd("s", 3, "One two three"))
        assertThat(state.displayText).isEqualTo("One two th")
        assertThat(state.totalPages).isEqualTo(2)

        // The start of this one was missed altogether.
        stream("tail", id = "s2", from = 5)
        assertThat(state.displayText).isEqualTo("One two th")
        receive(Message.aiStreamEnd("s2", 6, "Whole"))
        assertThat(state.displayText).isEqualTo("Whole")
    }

    @Test
    fun `other content stays on screen until the answer is complete`() = scope.runTest {
        stream("Answer")
        receive(Message(type = MessageType.DISPLAY_TEXT, payload = "Notice"))
        stream(" goes on", from = 1)
        assertThat(state.displayText).isEqualTo("Notice")
        receive(Message.aiStreamEnd("s", 2, "Answer goes on"))
        assertThat(state.displayText).isEqualTo("Answer goe")

        stream("Second", id = "s2")
        receive(Message(type = MessageType.PHOTO_ANALYSIS_RESULT, payload = "A bicycle."))
        stream(" part", id = "s2", from = 1)
        assertThat(state.displayText).isEqualTo("A bicycle.")
        assertThat(state.isStreaming).isFalse()
        assertThat(state.isStreamedAnswer).isFalse()
    }
}
