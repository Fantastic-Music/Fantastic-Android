package io.github.kid141252010.fantastic.lyrics

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AppleLyricsPriorityTest {
    @Test
    fun onlyAppleIdSourcesStartWithoutWaitingForAnyResult() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val load = Load { gate.await(); null }
        val job = async { load.run() }
        withTimeout(5_000) { load.started.await() }
        assertEquals(SOURCES.toSet(), load.calls.toSet())
        assertTrue(load.published.isEmpty())
        assertFalse(job.isCompleted)
        gate.complete(Unit)
        assertNull(job.await())
    }

    @Test
    fun backupPublishesImmediatelyThen1412OverridesUiAndCache() = runBlocking {
        val primaryReady = CompletableDeferred<Unit>()
        val lateBackupReady = CompletableDeferred<Unit>()
        val primary = parsed("1412")
        val backup = parsed("AMLL")
        val lateBackup = parsed("apple")
        val load = Load { source ->
            when (source) {
                "1412" -> { primaryReady.await(); primary }
                "community" -> backup
                "apple" -> { lateBackupReady.await(); lateBackup }
                else -> null
            }
        }
        val job = async { load.run() }
        assertEquals("AMLL", load.nextPublication())
        assertFalse(job.isCompleted)
        assertEquals("AMLL", load.cache?.source)
        primaryReady.complete(Unit)
        assertEquals("1412", load.nextPublication())
        assertEquals("1412", load.cache?.source)
        lateBackupReady.complete(Unit)
        assertSame(primary, job.await())
        assertEquals(listOf("AMLL", "1412"), load.published)
        assertEquals(listOf(backup, primary), load.stored)
        assertSame(primary.song, load.cache?.song)
        assertTrue(Diagnostic("apple", 1) in load.diagnostics)
    }

    @Test
    fun primaryFirstPreventsEveryLateBackupFromPublishingOrWritingCache() = runBlocking {
        val backupsReady = CompletableDeferred<Unit>()
        val primary = parsed("1412")
        val backup = parsed("apple")
        val load = Load { source ->
            if (source == "1412") primary else { backupsReady.await(); backup.copy(source = source) }
        }
        val job = async { load.run() }
        assertEquals("1412", load.nextPublication())
        load.started.await()
        backupsReady.complete(Unit)
        assertSame(primary, job.await())
        assertEquals(listOf("1412"), load.published)
        assertEquals(listOf(primary), load.stored)
        assertEquals("1412", load.cache?.source)
        assertEquals(SOURCES.size, load.diagnostics.count { it.result == 1 })
    }

    @Test
    fun equalPriorityLateBackupDoesNotReplaceFirstBackup() = runBlocking {
        val ready = CompletableDeferred<Unit>()
        val first = parsed("AMLL")
        val second = parsed("apple")
        val load = Load { source ->
            when (source) {
                "community" -> first
                "apple" -> { ready.await(); second }
                else -> null
            }
        }
        val job = async { load.run() }
        assertEquals("AMLL", load.nextPublication())
        ready.complete(Unit)
        assertSame(first, job.await())
        assertEquals(listOf("AMLL"), load.published)
        assertEquals(listOf(first), load.stored)
    }

    @Test
    fun primaryExceptionKeepsPublishedBackupWithoutUiError() = runBlocking {
        assertPrimaryFailure { throw IOException("offline") }
    }

    @Test
    fun primaryTimeoutKeepsPublishedBackupWithoutUiError() = runBlocking {
        assertPrimaryFailure(expectedResult = 4) { awaitCancellation() }
    }

    @Test
    fun empty1412KeepsPublishedBackup() = runBlocking { assertInvalidPrimary("") }

    @Test
    fun blank1412KeepsPublishedBackup() = runBlocking { assertInvalidPrimary(" \n\t") }

    @Test
    fun nonTtml1412KeepsPublishedBackup() = runBlocking {
        assertInvalidPrimary("<html><body>not lyrics</body></html>")
    }

    @Test
    fun malformed1412KeepsPublishedBackup() = runBlocking {
        assertInvalidPrimary("<tt><body><div><p>broken</div>")
    }

    @Test
    fun ttmlWithoutLyricsKeepsPublishedBackup() = runBlocking {
        assertInvalidPrimary("<tt><body><div/></body></tt>")
    }

    @Test
    fun backupCacheDisplaysImmediatelyAnd1412UpdatesItsSource() = runBlocking {
        for (source in listOf("AMLL", "apple")) {
            val ready = CompletableDeferred<Unit>()
            val cached = CachedLyrics(source, parsed(source).song)
            val primary = parsed("1412")
            val load = Load { requested -> ready.await(); if (requested == "1412") primary else null }
            val job = async { load.run(cached) }
            assertEquals(source, load.nextPublication())
            load.started.await()
            assertEquals(source, load.cache?.source)
            ready.complete(Unit)
            assertSame(primary, job.await())
            assertEquals(listOf(source, "1412"), load.published)
            assertEquals(listOf(primary), load.stored)
            assertEquals("1412", load.cache?.source)
        }
    }

    @Test
    fun backupCacheCanRefreshBeforePrimaryFinishes() = runBlocking {
        val ready = CompletableDeferred<Unit>()
        val cached = CachedLyrics("apple", parsed("apple").song)
        val backup = parsed("AMLL")
        val load = Load { source ->
            when (source) {
                "1412" -> { ready.await(); null }
                "community" -> backup
                else -> null
            }
        }
        val job = async { load.run(cached) }
        assertEquals("apple", load.nextPublication())
        assertEquals("AMLL", load.nextPublication())
        assertFalse(job.isCompleted)
        ready.complete(Unit)
        assertSame(backup, job.await())
        assertEquals(listOf("apple", "AMLL"), load.published)
        assertEquals("AMLL", load.cache?.source)
    }

    @Test
    fun authoritativeCacheStillStartsAllSourcesAndOnly1412RefreshesIt() = runBlocking {
        val cached = CachedLyrics("1412", parsed("1412", "cached").song)
        val primary = parsed("1412", "fresh")
        val backup = parsed("apple")
        val load = Load { source -> if (source == "1412") primary else backup.copy(source = source) }
        assertSame(primary, load.run(cached))
        assertEquals(SOURCES.toSet(), load.calls.toSet())
        assertEquals(listOf(cached.song, primary.song), load.songs)
        assertEquals(listOf(primary), load.stored)
        assertSame(primary.song, load.cache?.song)
    }

    @Test
    fun failedAuthoritativeRefreshNeverLetsBackupsOverwriteCache() = runBlocking {
        for (failure in listOf("missing", "exception", "timeout")) {
            val cached = CachedLyrics("1412", parsed("1412").song)
            val backup = parsed("apple")
            val load = Load(timeoutMs = 100) { source ->
                if (source != "1412") backup.copy(source = source)
                else when (failure) {
                    "exception" -> throw IOException("offline")
                    "timeout" -> awaitCancellation()
                    else -> null
                }
            }
            assertNull(load.run(cached))
            assertEquals(SOURCES.toSet(), load.calls.toSet())
            assertEquals(listOf("1412"), load.published)
            assertTrue(load.stored.isEmpty())
            assertSame(cached, load.cache)
        }
    }

    @Test
    fun backupFailureDoesNotBlockAnotherBackupSuccess() = runBlocking {
        val failed = CompletableDeferred<Unit>()
        val backup = parsed("apple")
        val load = Load { source ->
            when (source) {
                "community" -> { failed.complete(Unit); throw IOException("source A failed") }
                "apple" -> { failed.await(); backup }
                else -> null
            }
        }
        assertSame(backup, load.run())
        assertEquals(listOf("apple"), load.published)
        assertTrue(Diagnostic("community", 3) in load.diagnostics)
    }

    @Test
    fun backupTimeoutDoesNotBlockAnotherBackupSuccess() = runBlocking {
        val backup = parsed("apple")
        val load = Load { source ->
            when (source) {
                "community" -> withTimeout(10) { awaitCancellation() }
                "apple" -> backup
                else -> null
            }
        }
        assertSame(backup, load.run())
        assertEquals(listOf("apple"), load.published)
        assertTrue(Diagnostic("community", 4) in load.diagnostics)
    }

    @Test
    fun appleCanPublishWhileAllOtherSourcesArePending() = runBlocking {
        val ready = CompletableDeferred<Unit>()
        val backup = parsed("apple")
        val load = Load { source -> if (source == "apple") backup else { ready.await(); null } }
        val job = async { load.run() }
        assertEquals("apple", load.nextPublication())
        load.started.await()
        assertFalse(job.isCompleted)
        ready.complete(Unit)
        assertSame(backup, job.await())
        assertEquals(listOf("apple"), load.published)
    }

    @Test
    fun allSourcesMissingReturnsNoLyricsWithoutAnError() = runBlocking {
        val load = Load { null }
        assertNull(load.run())
        assertTrue(load.published.isEmpty())
        assertEquals(SOURCES.size, load.diagnostics.count { it.result == 2 })
    }

    @Test
    fun allSourcesFailWithoutPropagatingAUiError() = runBlocking {
        val load = Load { throw IOException("unavailable") }
        assertNull(load.run())
        assertTrue(load.published.isEmpty())
        assertEquals(SOURCES.size, load.diagnostics.count { it.result == 3 })
    }

    @Test
    fun parentCancellationStopsAllSourcesWithoutPublishing() = runBlocking {
        val cancelled = mutableSetOf<String>()
        val load = Load { source -> try { awaitCancellation() } finally { cancelled += source } }
        val job = launch { load.run() }
        load.started.await()
        job.cancelAndJoin()
        assertEquals(SOURCES.toSet(), cancelled)
        assertTrue(load.published.isEmpty())
        assertTrue(load.stored.isEmpty())
        assertTrue(load.diagnostics.isEmpty())
    }

    @Test
    fun lateNonCooperativeResultsAfterCancellationCannotPublish() = runBlocking {
        val late = CompletableDeferred<Unit>()
        val primary = parsed("1412")
        val load = Load { withContext(NonCancellable) { late.await(); primary } }
        val job = launch { load.run() }
        load.started.await()
        job.cancel()
        late.complete(Unit)
        job.join()
        assertTrue(load.published.isEmpty())
        assertTrue(load.stored.isEmpty())
    }

    @Test
    fun songGenerationChangeRejectsOldResultsAndCacheWrites() = runBlocking {
        val late = CompletableDeferred<Unit>()
        val primary = parsed("1412")
        val load = Load { late.await(); primary }
        val job = async { load.run() }
        load.started.await()
        load.current = false
        late.complete(Unit)
        assertNull(job.await())
        assertTrue(load.published.isEmpty())
        assertTrue(load.stored.isEmpty())
    }

    @Test
    fun songChangeAfterBackupPublishRejectsOldPrimaryOverride() = runBlocking {
        val late = CompletableDeferred<Unit>()
        val primary = parsed("1412")
        val backup = parsed("AMLL")
        val load = Load { source ->
            when (source) {
                "1412" -> { late.await(); primary }
                "community" -> backup
                else -> null
            }
        }
        val job = async { load.run() }
        assertEquals("AMLL", load.nextPublication())
        load.current = false
        late.complete(Unit)
        assertNull(job.await())
        assertEquals(listOf("AMLL"), load.published)
        assertEquals(listOf(backup), load.stored)
        assertEquals("AMLL", load.cache?.source)
    }

    @Test
    fun parentTimeoutIsNotMisclassifiedAsSourceTimeout() = runBlocking {
        val load = Load { awaitCancellation() }
        var cancelled = false
        try {
            withTimeout(100) { load.run() }
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
        assertEquals(SOURCES.toSet(), load.calls.toSet())
        assertTrue(load.published.isEmpty())
        assertTrue(load.diagnostics.isEmpty())
    }

    private suspend fun assertPrimaryFailure(
        expectedResult: Int = 3,
        primary: suspend () -> ParsedLyrics?,
    ) = kotlinx.coroutines.coroutineScope {
        val ready = CompletableDeferred<Unit>()
        val backup = parsed("AMLL")
        val load = Load(timeoutMs = 200) { source ->
            when (source) {
                "1412" -> { ready.await(); primary() }
                "community" -> backup
                else -> null
            }
        }
        val job = async { load.run() }
        assertEquals("AMLL", load.nextPublication())
        ready.complete(Unit)
        assertSame(backup, job.await())
        assertEquals(listOf("AMLL"), load.published)
        assertEquals(listOf(backup), load.stored)
        assertTrue(Diagnostic("1412", expectedResult) in load.diagnostics)
    }

    private suspend fun assertInvalidPrimary(payload: String) = kotlinx.coroutines.coroutineScope {
        val ready = CompletableDeferred<Unit>()
        val backup = parsed("apple")
        val load = Load { source ->
            when (source) {
                "1412" -> {
                    ready.await()
                    parseAppleLyrics(payload)?.let { ParsedLyrics(source, it, 0, 0, payload.length) }
                }
                "apple" -> backup
                else -> null
            }
        }
        val job = async { load.run() }
        assertEquals("apple", load.nextPublication())
        ready.complete(Unit)
        assertSame(backup, job.await())
        assertEquals(listOf("apple"), load.published)
        assertEquals(listOf(backup), load.stored)
        assertTrue(load.diagnostics.any { it.source == "1412" && it.result in setOf(2, 3) })
    }

    private suspend fun parsed(source: String, text: String = source): ParsedLyrics {
        val payload = "<tt xmlns=\"http://www.w3.org/ns/ttml\"><body><div><p begin=\"0\" end=\"2\">$text</p></div></body></tt>"
        val song = requireNotNull(parseAppleLyrics(payload))
        return ParsedLyrics(source, song, 0, 0, payload.length)
    }

    private data class Diagnostic(val source: String, val result: Int)

    private class Load(
        timeoutMs: Long = 5_000,
        request: suspend (String) -> ParsedLyrics?,
    ) {
        val calls = mutableListOf<String>()
        val published = mutableListOf<String>()
        val songs = mutableListOf<LyricSong>()
        val stored = mutableListOf<ParsedLyrics>()
        val diagnostics = mutableListOf<Diagnostic>()
        val started = CompletableDeferred<Unit>()
        var current = true
        var cache: CachedLyrics? = null
            private set
        private val publications = Channel<String>(Channel.UNLIMITED)
        private val loader = LyricsSourceLoader(timeoutMs,
            request = { source ->
                calls += source
                if (calls.size == SOURCES.size) started.complete(Unit)
                request(source)
            },
            report = { source, result, _ -> diagnostics += Diagnostic(source, result) })

        suspend fun nextPublication(): String = withTimeout(5_000) { publications.receive() }

        suspend fun run(cached: CachedLyrics? = null): ParsedLyrics? {
            cache = cached
            return loader.loadApple(cached,
                publishCached = { published += it.source; songs += it.song; publications.trySend(it.source) },
                publishResolved = {
                    published += it.source
                    songs += it.song
                    stored += it
                    cache = CachedLyrics(it.source, it.song)
                    publications.trySend(it.source)
                },
                isCurrent = { current })
        }
    }

    private companion object {
        val SOURCES = listOf("1412", "community", "apple")
    }
}
