package com.fentanyl.logging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ConnectionLogRepositoryTest {

    @Test
    fun recordsEntriesFromMultipleSourcesInChronologicalOrder() {
        val repo = ConnectionLogRepository()

        repo.record(
            source = LogSource.HTTP_PROXY,
            eventType = "GET",
            clientAddress = "192.168.1.10",
            target = "http://example.com/hello",
            status = "200",
            summary = "GET http://example.com/hello -> 200",
            timestampEpochMs = 1000L
        )
        repo.record(
            source = LogSource.SSH_SERVER,
            eventType = "AUTH_OK",
            clientAddress = "192.168.1.11",
            status = "OK",
            summary = "User android authenticated",
            timestampEpochMs = 2000L
        )
        repo.record(
            source = LogSource.SSH_CLIENT,
            eventType = "CONNECT",
            target = "10.0.0.5:22",
            status = "CONNECTED",
            summary = "Connected to 10.0.0.5:22",
            timestampEpochMs = 3000L
        )

        val entries = repo.entries.value
        assertEquals(3, entries.size)
        assertEquals(LogSource.HTTP_PROXY, entries[0].source)
        assertEquals(LogSource.SSH_SERVER, entries[1].source)
        assertEquals(LogSource.SSH_CLIENT, entries[2].source)
        assertEquals(listOf(1L, 2L, 3L), entries.map { it.id })
        assertEquals(listOf(1000L, 2000L, 3000L), entries.map { it.timestampEpochMs })
    }

    @Test
    fun evictsOldestEntriesWhenDefault500CapacityExceeded() {
        val repo = ConnectionLogRepository()

        for (i in 1..620) {
            repo.record(
                source = LogSource.HTTP_PROXY,
                eventType = "CONNECT",
                target = "host-$i.example.com:443",
                status = "200",
                summary = "Tunnel #$i",
                timestampEpochMs = i.toLong()
            )
        }

        val entries = repo.entries.value
        assertEquals(500, entries.size)
        assertEquals(121L, entries.first().id)
        assertEquals("host-121.example.com:443", entries.first().target)
        assertEquals(620L, entries.last().id)
        assertEquals("host-620.example.com:443", entries.last().target)
    }

    @Test
    fun clearRemovesAllEntries() {
        val repo = ConnectionLogRepository()
        repo.record(source = LogSource.SSH_SERVER, eventType = "CONNECT", summary = "Client connected")
        repo.record(source = LogSource.SSH_CLIENT, eventType = "DISCONNECT", summary = "Disconnected")
        assertEquals(2, repo.entries.value.size)

        repo.clear()
        assertTrue(repo.entries.value.isEmpty())
    }

    @Test
    fun stripsEmbeddedUrlCredentialsInSanitizeTargetAndRecord() {
        assertEquals(
            "http://example.com:8080/path?q=1",
            ConnectionLogRepository.sanitizeTarget("http://alice:SuperSecret!@example.com:8080/path?q=1")
        )
        assertEquals(
            "https://example.com/resource",
            ConnectionLogRepository.sanitizeTarget("https://user:p@ssword@example.com/resource")
        )
        assertEquals(
            "http://example.com/only-user",
            ConnectionLogRepository.sanitizeTarget("http://onlyuser@example.com/only-user")
        )
        assertEquals(
            "example.com:443",
            ConnectionLogRepository.sanitizeTarget("user:pass@example.com:443")
        )
        assertEquals(
            "http://example.com/path?email=a@b.com",
            ConnectionLogRepository.sanitizeTarget("http://example.com/path?email=a@b.com")
        )

        val repo = ConnectionLogRepository()
        val entry = repo.record(
            source = LogSource.HTTP_PROXY,
            eventType = "GET",
            target = "http://bob:MySecretPass@api.example.com/v1/items",
            status = "200",
            summary = "GET api.example.com"
        )
        assertEquals("http://api.example.com/v1/items", entry.target)
        assertFalse(entry.target!!.contains("bob"))
        assertFalse(entry.target!!.contains("MySecretPass"))
    }

    @Test
    fun concurrentRecordingMaintainsBoundsAndConsistency() {
        val repo = ConnectionLogRepository(maxEntries = 500)
        val threads = 8
        val perThread = 100
        val executor = Executors.newFixedThreadPool(threads)
        val startLatch = CountDownLatch(1)
        val doneLatch = CountDownLatch(threads)

        try {
            repeat(threads) { threadIdx ->
                executor.submit {
                    startLatch.await()
                    repeat(perThread) { idx ->
                        repo.record(
                            source = LogSource.entries[(threadIdx + idx) % LogSource.entries.size],
                            eventType = "EVENT",
                            summary = "t$threadIdx-$idx"
                        )
                    }
                    doneLatch.countDown()
                }
            }
            startLatch.countDown()
            assertTrue(doneLatch.await(10, TimeUnit.SECONDS))
        } finally {
            executor.shutdownNow()
        }

        val entries = repo.entries.value
        assertEquals(500, entries.size)
        val ids = entries.map { it.id }
        assertEquals(500, ids.toSet().size)
        assertEquals(ids.sorted(), ids)
        assertEquals(800L, ids.last())
    }
}
