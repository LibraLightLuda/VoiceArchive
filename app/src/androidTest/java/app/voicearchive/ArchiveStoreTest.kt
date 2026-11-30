package app.voicearchive

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ArchiveStoreTest {
    private lateinit var store: ArchiveStore
    private val id = ArchiveStore.id()

    @Before fun open() {
        val testContext = InstrumentationRegistry.getInstrumentation().context
        testContext.deleteDatabase("voice-archive.db")
        store = ArchiveStore(testContext)
    }

    @After fun close() {
        store.close()
    }

    @Test fun checkpointIsIdempotentAcrossPauseAndRestart() {
        store.create(Entry(id, "강의", Source.FILE, status = Status.QUEUED))
        assertTrue(store.begin(id, "test"))
        assertFalse(store.begin(id, "test"))
        val cue = Cue(startMs = 0, endMs = 8000, text = "첫 구간")
        assertTrue(store.checkpoint(id, 8000, cue))
        assertTrue(store.checkpoint(id, 8000, cue))
        store.recoverAfterExit()
        assertEquals(Status.PAUSED, store.load(id)?.status)
        assertFalse(store.checkpoint(id, 16000, cue.copy(startMs = 8000, endMs = 16000)))
        store.enqueue(id)
        assertTrue(store.begin(id, "test"))
        assertEquals(8000, store.load(id)?.processedMs)
        assertEquals(listOf("첫 구간"), store.cues(id).map(Cue::text))
    }

    @Test fun proposalKeepsEditedTextAndSpeakers() {
        store.create(Entry(id, "인터뷰", Source.FILE), listOf(
            Cue(startMs = 0, endMs = 1000, text = "수정함", speaker = "진행자", edited = true),
            Cue(startMs = 1000, endMs = 2000, text = "이전 결과")
        ))
        store.publishProposal(id, listOf(
            Cue(startMs = 0, endMs = 1000, text = "덮어쓰면 안 됨"),
            Cue(startMs = 1000, endMs = 2000, text = "재인식 결과")
        ))
        assertEquals(1, store.applyProposal(id))
        assertEquals(listOf("수정함", "재인식 결과"), store.cues(id).map(Cue::text))
        assertEquals("진행자", store.cues(id).first().speaker)
    }

    @Test fun literalKoreanSearchAndTrashRestore() {
        store.create(Entry(id, "회의", Source.CAPTION, tags = "과제"), listOf(Cue(text = "한국어중간문자열 100%")))
        assertEquals(id, store.list("중간문자", false, false, null, null).single().entry.id)
        assertEquals(1, store.list("100%", false, false, null, null).size)
        assertTrue(store.list("100_", false, false, null, null).isEmpty())
        store.moveToTrash(id, true)
        assertTrue(store.list("중간문자", false, false, null, null).isEmpty())
        assertEquals(id, store.list("", true, false, null, null).single().entry.id)
        store.moveToTrash(id, false)
        assertEquals(1, store.list("과제", false, false, null, null).size)
    }

    @Test fun mergeCopiesTimingInSelectionOrder() {
        val next = ArchiveStore.id()
        store.create(Entry(id, "앞 기록", Source.CAPTION, durationMs = 3_000),
            listOf(Cue(startMs = 400, endMs = 1_200, text = "첫 번째")))
        store.create(Entry(next, "뒤 기록", Source.CAPTION, durationMs = 2_000),
            listOf(Cue(startMs = 0, endMs = 700, text = "두 번째")))
        val merged = store.copyText(listOf(id, next))
        assertEquals(listOf(400L, 3_000L), store.cues(merged).map(Cue::startMs))
        assertEquals(listOf("첫 번째", "두 번째"), store.cues(merged).map(Cue::text))
        assertEquals(5_000L, store.load(merged)?.durationMs)
        assertEquals(1, store.cues(id).size)
    }
}
