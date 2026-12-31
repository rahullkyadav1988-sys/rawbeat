package co.naivo.rawbeat

import co.naivo.rawbeat.analytics.HrvCalculator
import co.naivo.rawbeat.ble.FrameCodec
import org.junit.Assert.*
import org.junit.Test

class FrameCodecTest {

    @Test
    fun buildSendHistoricalDataZeroTrimMatchesHardwareVector() {
        val frame = FrameCodec.buildSendHistoricalDataZeroTrim(seq = 1)
        assertEquals("AA 08 00 A8 23 01 16 00 2C 00 99 8E", FrameCodec.formatHex(frame))
    }

    @Test
    fun buildToggleRealtimeHrMatchesHardwareVectors() {
        val onFrame = FrameCodec.buildToggleRealtimeHrCommand(seq = 1, enabled = true)
        val offFrame = FrameCodec.buildToggleRealtimeHrCommand(seq = 2, enabled = false)
        assertEquals("AA 08 00 A8 23 01 03 01 AE D6 2B CE", FrameCodec.formatHex(onFrame))
        assertEquals("AA 08 00 A8 23 02 03 00 61 58 6A BB", FrameCodec.formatHex(offFrame))
    }

    @Test
    fun decodeRealCaptured0x28FrameWithRrIntervals() {
        val raw = FrameCodec.parseHex(
            "AA 18 00 FF 28 02 68 E1 35 6B 70 6E 4A 02 2A 03 2B 03 00 00 00 00 01 01 B9 18 C0 53"
        )
        val validated = FrameCodec.validateFrame(raw)
        assertTrue(validated.crcValid)
        val sample = FrameCodec.decodeRealtimeData(validated, "2026-12-31T05:00:24.256Z")
        assertNotNull(sample)
        assertEquals(74, sample!!.bpm)
        assertEquals(listOf(810, 811), sample.rrIntervalsMs)
    }

    @Test
    fun hrvCalculatorComputesValidRmssdAndRejectsGaps() {
        val calc = HrvCalculator()
        calc.ingest(1000L, listOf(800, 820))
        calc.ingest(2000L, listOf(800, 820))
        calc.ingest(3000L, listOf(800))
        val metrics = calc.compute()
        assertNotNull(metrics)
        assertEquals(20.0, metrics!!.rmssdMs, 0.01)
    }

    @Test
    fun decodeRealCaptured0x2fHistoricalFrame() {
        val raw = FrameCodec.parseHex(
            "AA 64 00 A1 2F 18 05 8C 19 CE 01 40 DD 35 6B 08 " +
                "5A 04 18 9A 01 53 00 00 00 00 00 00 00 00 00 00 " +
                "61 E8 09 B7 F9 D6 D9 3F 3D 42 A5 3E 0A 8F 45 BF " +
                "48 31 FC 3E 00 80 AC C6 3D 42 A5 3E 0A 8F 45 BF " +
                "48 31 FC 3E F8 01 2C 02 FA 01 24 02 85 01 F0 08 " +
                "01 0C 02 0C 01 00 00 00 00 09 00 80 33 00 00 00 " +
                "00 00 00 00 D5 1A 86 52"
        )
        val validated = FrameCodec.validateFrame(raw)
        assertTrue(validated.crcValid)
        val hist = FrameCodec.decodeHistoricalData(validated, "2027-01-01T00:00:00Z")
        assertNotNull(hist)
        assertEquals(1798692160L, hist!!.deviceTimestampUtc)
        assertEquals(83, hist.hrBpm)
    }

    @Test
    fun setClockAndHistoricalAckFramesHaveValidCrc() {
        val setClock = FrameCodec.buildSetClockCommand(seq = 3, epochSeconds = 1798693632L)
        assertTrue(FrameCodec.validateFrame(setClock).crcValid)
        val ack = FrameCodec.buildHistoricalDataResultCommand(seq = 4, trimPointer = 0x123456L)
        assertTrue(FrameCodec.validateFrame(ack).crcValid)
    }
}
