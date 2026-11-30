package app.voicearchive

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.net.InetAddress

class PipelineTest {
    @Test fun wavLengthAndRepair() {
        val file = File.createTempFile("voice-archive", ".wav")
        try {
            WavWriter(file).use { writer -> writer.append(ShortArray(16_000) { 800 }, 16_000) }
            assertEquals(32_044L, file.length())
            RandomAccessFile(file, "rw").use { wav ->
                assertEquals("RIFF", ByteArray(4).also(wav::readFully).decodeToString())
                wav.seek(40)
                assertEquals(32_000, Integer.reverseBytes(wav.readInt()))
                wav.seek(wav.length())
                wav.writeByte(0)
            }
            assertEquals(1_000L, WavWriter.repair(file))
        } finally { file.delete() }
    }

    @Test fun normalizationPreservesClockAcrossBuffers() {
        val input = ShortArray(48_000 * 2) { if (it % 2 == 0) 1000 else -500 }
        val complete = PcmNormalizer(48_000, 2).convert(input)
        val streaming = PcmNormalizer(48_000, 2)
        val separate = streaming.convert(input.copyOfRange(0, 44_222)) +
            streaming.convert(input.copyOfRange(44_222, input.size))
        assertArrayEquals(complete, separate)
        assertEquals(16_000, separate.size)
        assertTrue(separate.all { it.toInt() == 250 })
    }

    @Test fun fileSpeechSplitsInQuietRegionAndKeepsEverySample() = runBlocking {
        val audio = ShortArray(18 * ASR_RATE) { 2_000 }
        audio.fill(0, 13 * ASR_RATE, 14 * ASR_RATE)
        val windows = mutableListOf<PcmWindow>()
        val decoder = DecoderWindows(0, 0, 16_000) { windows.add(it) }
        decoder.consumePcm(audio.copyOfRange(0, 15 * ASR_RATE), 0)
        decoder.consumePcm(audio.copyOfRange(15 * ASR_RATE, audio.size), 15L * ASR_RATE)
        assertEquals(18_000L, decoder.finish())
        assertEquals(2, windows.size)
        assertTrue(windows.first().endMs in 13_000..14_000)
        assertEquals(windows.first().endMs, windows.last().startMs)
        assertArrayEquals(audio, windows.first().audio + windows.last().audio)
    }

    @Test fun fileSpeechGainPreservesSilenceAndLimitsPeaks() {
        val quiet = PcmWindow(0, 1, shortArrayOf(0, 200, -200))
        assertArrayEquals(shortArrayOf(0, 600, -600), quiet.withFileSpeechGain().audio)
        val loud = PcmWindow(0, 1, shortArrayOf(0, Short.MAX_VALUE, Short.MIN_VALUE))
        assertSame(loud, loud.withFileSpeechGain())
        val silent = PcmWindow(0, 1, ShortArray(16))
        assertSame(silent, silent.withFileSpeechGain())
    }

    @Test fun timestampsAndSpeakersRoundTrip() {
        val original = "\uFEFFWEBVTT\n\n00:01.250 --> 00:03.500 align:start\n<v 화자 A>첫 번째 발언</v>\n\n00:04.000 --> 00:09.000\n다음 발언\n"
        val cues = Documents.parse("lecture.vtt", original)
        assertEquals(2, cues.size)
        assertEquals("화자 A", cues.first().speaker)
        assertEquals(1250L, cues.first().startMs)
        val rendered = Documents.render(record(), cues, ExportFormat.SRT, true, true)
        assertTrue(rendered.contains("00:00:01,250 --> 00:00:03,500"))
        val parsed = Documents.parse("lecture.srt", rendered)
        assertEquals(cues.map { it.startMs }, parsed.map { it.startMs })
    }

    @Test fun untimedTextUsesUntimedFormats() {
        val script = Documents.parse("memo.txt", "회의 내용\n\n두 번째 단락")
        assertNull(script.first().startMs)
        assertEquals("회의 내용\n\n두 번째 단락", Documents.render(record(), script, ExportFormat.TXT, true, true))
        assertThrows(IllegalArgumentException::class.java) {
            Documents.render(record(), script, ExportFormat.VTT, true, true)
        }
    }

    @Test fun transcriptViewsShareTextAndKeepSpeakerOrder() {
        val cues = listOf(
            Cue(startMs = 0, endMs = 1000, text = " 안녕하세요. ", speaker = "민지"),
            Cue(startMs = 1000, endMs = 2000, text = "반갑습니다.", speaker = "준"),
            Cue(startMs = 2000, endMs = 3000, text = "시작할까요?", speaker = "민지"),
            Cue(startMs = 3000, endMs = 4000, text = "좋습니다."),
            Cue(text = "책갈피", bookmark = true, speaker = "민지"),
            Cue(text = "  ", speaker = "민지"),
        )
        assertEquals("안녕하세요. 반갑습니다. 시작할까요? 좋습니다.", Documents.transcriptText(cues))
        val speakers = Documents.transcriptBySpeaker(cues)
        assertEquals(listOf("민지", "준", ""), speakers.keys.toList())
        assertEquals("안녕하세요. 시작할까요?", speakers["민지"])
        assertEquals("좋습니다.", speakers[""])
        assertEquals("첫 문단\n\n다음 문단", Documents.transcriptText(listOf(Cue(text = "첫 문단"), Cue(text = "다음 문단"))))
    }

    @Test fun linkStripsPrivateQueryAndRefusesCredentials() {
        assertEquals("https://www.youtube.com/watch?v=AbCde_12345",
            parseLink("https://www.youtube.com/watch?v=AbCde_12345&si=tracking#chapter").saved)
        assertEquals("https://example.org/audio", parseLink("https://example.org/audio?token=private").saved)
        assertEquals("youtube.com.example.org", parseLink("https://youtube.com.example.org/x").platform)
        assertThrows(IllegalArgumentException::class.java) { parseLink("https://user@example.org/audio") }
    }

    @Test fun downloadRejectsNonPublicNetworks() {
        for (host in listOf("127.0.0.1", "10.0.3.1", "169.254.169.254", "100.64.2.1", "::1", "fc00::1", "2002::1",
            "192.0.2.1", "203.0.113.3", "::ffff:127.0.0.1")) {
            assertFalse(host, isPublicAddress(InetAddress.getByName(host)))
        }
        assertTrue(isPublicAddress(InetAddress.getByName("1.1.1.1")))
        assertTrue(isPublicAddress(InetAddress.getByName("2606:4700:4700::1111")))
    }

    private fun record() = Entry("test", "강의", Source.CAPTION)
}
