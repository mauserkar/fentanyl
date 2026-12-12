package com.fentanyl.ui.logs

import com.fentanyl.logging.ConnectionLogRepository
import com.fentanyl.logging.LogSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LogsViewModelTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun displaysEntriesNewestFirstFiltersBySourceAndClears() = runTest(testDispatcher) {
        val repo = ConnectionLogRepository()
        val viewModel = LogsViewModel(repo)

        repo.record(
            source = LogSource.HTTP_PROXY,
            eventType = "CONNECT",
            clientAddress = "192.168.1.10",
            target = "example.com:443",
            status = "200",
            summary = "CONNECT example.com:443 -> 200",
            timestampEpochMs = 1_000L
        )
        repo.record(
            source = LogSource.SSH_SERVER,
            eventType = "AUTH_OK",
            clientAddress = "192.168.1.11",
            status = "OK",
            summary = "Password auth succeeded for android",
            timestampEpochMs = 2_000L
        )
        repo.record(
            source = LogSource.SSH_CLIENT,
            eventType = "CONNECTED",
            target = "10.0.0.2:22",
            status = "CONNECTED",
            summary = "Connected to ops@10.0.0.2:22",
            timestampEpochMs = 3_000L
        )

        advanceUntilIdle()

        assertNull(viewModel.uiState.value.selectedSource)
        assertEquals(3, viewModel.uiState.value.totalCount)
        assertEquals(
            listOf(LogSource.SSH_CLIENT, LogSource.SSH_SERVER, LogSource.HTTP_PROXY),
            viewModel.uiState.value.entries.map { it.source }
        )

        viewModel.selectSource(LogSource.HTTP_PROXY)
        advanceUntilIdle()
        assertEquals(LogSource.HTTP_PROXY, viewModel.uiState.value.selectedSource)
        assertEquals(1, viewModel.uiState.value.entries.size)
        assertEquals("CONNECT", viewModel.uiState.value.entries.first().eventType)

        viewModel.selectSource(LogSource.SSH_SERVER)
        advanceUntilIdle()
        assertEquals(1, viewModel.uiState.value.entries.size)
        assertEquals("AUTH_OK", viewModel.uiState.value.entries.first().eventType)

        viewModel.selectSource(null)
        advanceUntilIdle()
        assertEquals(3, viewModel.uiState.value.entries.size)

        viewModel.clearLogs()
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.entries.isEmpty())
        assertEquals(0, viewModel.uiState.value.totalCount)
    }
}
