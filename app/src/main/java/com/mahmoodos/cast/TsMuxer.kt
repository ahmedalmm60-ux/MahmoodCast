package com.mahmoodos.cast

import java.io.OutputStream

/**
 * A minimal, from-scratch MPEG-2 Transport Stream muxer.
 *
 * Android's MediaMuxer can only write MP4 or WebM container files — it has
 * no real MPEG-TS output, even though that might not be obvious at first.
 * Live "growing file" streaming to a DLNA renderer needs MPEG-TS
 * (video/mp2t), so this class builds the standard PAT + PMT + PES
 * structure by hand and writes plain 188-byte TS packets to the given
 * OutputStream.
 *
 * This only repackages the phone's own screen/audio capture into a
 * standard transport stream. It does not read, modify, or depend on
 * anything from the receiver's firmware or subscription services — it
 * just speaks the public MPEG-TS format any DLNA renderer already expects.
 */
class TsMuxer(private val out: OutputStream) {

    companion object {
        private const val PAT_PID = 0x0000
        private const val PMT_PID = 0x1000
        private const val VIDEO_PID = 0x0100
        private const val AUDIO_PID = 0x0101
        private const val STREAM_TYPE_H264 = 0x1B
        private const val STREAM_TYPE_AAC_ADTS = 0x0F
        private const val TABLE_REPEAT_INTERVAL = 15 // resend PAT/PMT every ~15 keyframes
    }

    private val lock = Object()
    private val videoCc = IntArray(1)
    private val audioCc = IntArray(1)
    private val patCc = IntArray(1)
    private val pmtCc = IntArray(1)
    private var keyFramesSinceTables = Int.MAX_VALUE // force tables before the first frame
    @Volatile private var sawKeyFrame = false

    /** nal: one H.264 access unit, Annex-B (starts with 00 00 00 01), straight from MediaCodec. */
    fun writeVideoAccessUnit(nal: ByteArray, ptsUs: Long, isKeyFrame: Boolean) {
        synchronized(lock) {
            if (isKeyFrame) {
                sawKeyFrame = true
                if (keyFramesSinceTables >= TABLE_REPEAT_INTERVAL) {
                    writePat()
                    writePmt()
                    keyFramesSinceTables = 0
                }
                keyFramesSinceTables++
            }
            if (!sawKeyFrame) return
            writePes(
                pid = VIDEO_PID, streamId = 0xE0, payload = nal, ptsUs = ptsUs,
                withPcr = true, randomAccess = isKeyFrame, cc = videoCc
            )
        }
    }

    /** rawAac: one raw AAC access unit straight out of MediaCodec (no ADTS header yet). */
    fun writeAudioAccessUnit(rawAac: ByteArray, ptsUs: Long, sampleRate: Int, channels: Int) {
        synchronized(lock) {
            if (!sawKeyFrame) return // keep audio aligned to the first video keyframe
            val withAdts = addAdtsHeader(rawAac, sampleRate, channels)
            writePes(
                pid = AUDIO_PID, streamId = 0xC0, payload = withAdts, ptsUs = ptsUs,
                withPcr = false, randomAccess = true, cc = audioCc
            )
        }
    }

    // ----------------------------------------------------------------- PAT
    private fun writePat() {
        val body = ByteArray(12)
        body[0] = 0x00 // table_id
        body[1] = 0xB0.toByte(); body[2] = 0x0D // section_length = 13
        body[3] = 0x00; body[4] = 0x01 // transport_stream_id = 1
        body[5] = 0xC1.toByte() // version 0, current_next_indicator = 1
        body[6] = 0x00 // section_number
        body[7] = 0x00 // last_section_number
        body[8] = 0x00; body[9] = 0x01 // program_number = 1
        body[10] = (0xE0 or ((PMT_PID shr 8) and 0x1F)).toByte()
        body[11] = (PMT_PID and 0xFF).toByte()
        writeSection(PAT_PID, body + crc32Bytes(body), patCc)
    }

    // ----------------------------------------------------------------- PMT
    private fun writePmt() {
        val body = ByteArray(12 + 5 * 2) // header(12) + 2 streams * 5 bytes
        body[0] = 0x02 // table_id
        body[1] = 0xB0.toByte(); body[2] = 0x17 // section_length = 23
        body[3] = 0x00; body[4] = 0x01 // program_number = 1
        body[5] = 0xC1.toByte() // version 0, current_next_indicator = 1
        body[6] = 0x00 // section_number
        body[7] = 0x00 // last_section_number
        body[8] = (0xE0 or ((VIDEO_PID shr 8) and 0x1F)).toByte()
        body[9] = (VIDEO_PID and 0xFF).toByte() // PCR_PID = video PID
        body[10] = 0xF0.toByte(); body[11] = 0x00 // program_info_length = 0
        var p = 12
        body[p] = STREAM_TYPE_H264.toByte()
        body[p + 1] = (0xE0 or ((VIDEO_PID shr 8) and 0x1F)).toByte()
        body[p + 2] = (VIDEO_PID and 0xFF).toByte()
        body[p + 3] = 0xF0.toByte(); body[p + 4] = 0x00
        p += 5
        body[p] = STREAM_TYPE_AAC_ADTS.toByte()
        body[p + 1] = (0xE0 or ((AUDIO_PID shr 8) and 0x1F)).toByte()
        body[p + 2] = (AUDIO_PID and 0xFF).toByte()
        body[p + 3] = 0xF0.toByte(); body[p + 4] = 0x00
        writeSection(PMT_PID, body + crc32Bytes(body), pmtCc)
    }

    private fun writeSection(pid: Int, section: ByteArray, cc: IntArray) {
        // PSI sections here are small (< 184 bytes) so they always fit in
        // one TS packet, with a pointer_field of 0x00 right after the header.
        val packet = ByteArray(188) { 0xFF.toByte() }
        packet[0] = 0x47.toByte()
        packet[1] = (0x40 or ((pid shr 8) and 0x1F)).toByte() // payload_unit_start = 1
        packet[2] = (pid and 0xFF).toByte()
        packet[3] = (0x10 or (cc[0] and 0x0F)).toByte() // payload only
        cc[0] = (cc[0] + 1) and 0x0F
        packet[4] = 0x00 // pointer_field
        System.arraycopy(section, 0, packet, 5, section.size)
        out.write(packet)
    }

    // ----------------------------------------------------------------- PES
    private fun writePes(
        pid: Int, streamId: Int, payload: ByteArray, ptsUs: Long,
        withPcr: Boolean, randomAccess: Boolean, cc: IntArray
    ) {
        val pts90k = (ptsUs * 90L) / 1000L
        val headerDataLen = 5 // PTS only
        val optionalHeader = ByteArray(3 + headerDataLen)
        optionalHeader[0] = 0x84.toByte() // '10' marker + data_alignment_indicator
        optionalHeader[1] = 0x80.toByte() // PTS_DTS_flags = '10' (PTS only)
        optionalHeader[2] = headerDataLen.toByte()
        writePts(optionalHeader, 3, pts90k)

        val pesPacketLength = optionalHeader.size + payload.size
        val pesHeader = ByteArray(6 + optionalHeader.size)
        pesHeader[0] = 0x00; pesHeader[1] = 0x00; pesHeader[2] = 0x01
        pesHeader[3] = streamId.toByte()
        if (streamId == 0xE0 && pesPacketLength > 0xFFFF) {
            pesHeader[4] = 0x00; pesHeader[5] = 0x00 // 0 = "unbounded", allowed for video only
        } else {
            pesHeader[4] = ((pesPacketLength shr 8) and 0xFF).toByte()
            pesHeader[5] = (pesPacketLength and 0xFF).toByte()
        }
        System.arraycopy(optionalHeader, 0, pesHeader, 6, optionalHeader.size)

        writeTsPackets(pid, pesHeader + payload, withPcr, pts90k, randomAccess, cc)
    }

    private fun writePts(buf: ByteArray, offset: Int, pts90k: Long) {
        buf[offset] = (((0x2 shl 4) or (((pts90k shr 30) and 0x7).toInt() shl 1) or 1)).toByte()
        val mid = ((pts90k shr 15) and 0x7FFF).toInt()
        buf[offset + 1] = (mid shr 7).toByte()
        buf[offset + 2] = (((mid shl 1) and 0xFF) or 1).toByte()
        val low = (pts90k and 0x7FFF).toInt()
        buf[offset + 3] = (low shr 7).toByte()
        buf[offset + 4] = (((low shl 1) and 0xFF) or 1).toByte()
    }

    private fun writeTsPackets(
        pid: Int, payload: ByteArray, withPcr: Boolean, pcrPts90k: Long,
        randomAccess: Boolean, cc: IntArray
    ) {
        var offset = 0
        var first = true
        while (offset < payload.size) {
            val packet = ByteArray(188)
            packet[0] = 0x47.toByte()
            val pusi = if (first) 1 else 0
            packet[1] = ((pusi shl 6) or ((pid shr 8) and 0x1F)).toByte()
            packet[2] = (pid and 0xFF).toByte()

            val remaining = payload.size - offset
            val wantsPcr = first && withPcr
            val needsStuffing = remaining < 184

            if (wantsPcr || needsStuffing) {
                val pcrBytes = if (wantsPcr) 6 else 0
                var spaceForPayload = 184 - 2 - pcrBytes // minus adaptation length byte + flags byte
                var stuffing = 0
                if (spaceForPayload > remaining) {
                    stuffing = spaceForPayload - remaining
                    spaceForPayload = remaining
                }
                val adaptationFieldLength = 1 + pcrBytes + stuffing
                packet[3] = (0x30 or (cc[0] and 0x0F)).toByte() // adaptation field + payload
                cc[0] = (cc[0] + 1) and 0x0F
                packet[4] = adaptationFieldLength.toByte()
                var flags = 0
                if (wantsPcr) flags = flags or 0x10
                if (randomAccess && first) flags = flags or 0x40
                packet[5] = flags.toByte()
                var p = 6
                if (wantsPcr) {
                    writePcr(packet, p, pcrPts90k)
                    p += 6
                }
                repeat(stuffing) { packet[p + it] = 0xFF.toByte() }
                p += stuffing
                System.arraycopy(payload, offset, packet, p, spaceForPayload)
                offset += spaceForPayload
            } else {
                packet[3] = (0x10 or (cc[0] and 0x0F)).toByte() // payload only
                cc[0] = (cc[0] + 1) and 0x0F
                System.arraycopy(payload, offset, packet, 4, 184)
                offset += 184
            }
            out.write(packet)
            first = false
        }
    }

    private fun writePcr(buf: ByteArray, offset: Int, pcrBase: Long) {
        val base = pcrBase and 0x1FFFFFFFFL
        buf[offset] = (base shr 25).toByte()
        buf[offset + 1] = (base shr 17).toByte()
        buf[offset + 2] = (base shr 9).toByte()
        buf[offset + 3] = (base shr 1).toByte()
        buf[offset + 4] = ((((base and 1L) shl 7) or 0x7E)).toByte()
        buf[offset + 5] = 0x00
    }

    private fun addAdtsHeader(aac: ByteArray, sampleRate: Int, channels: Int): ByteArray {
        val freqIdx = when (sampleRate) {
            96000 -> 0; 88200 -> 1; 64000 -> 2; 48000 -> 3; 44100 -> 4
            32000 -> 5; 24000 -> 6; 22050 -> 7; 16000 -> 8; 12000 -> 9
            11025 -> 10; 8000 -> 11; 7350 -> 12
            else -> 4
        }
        val profile = 2 // AAC LC (object type)
        val packetLen = aac.size + 7
        val header = ByteArray(7)
        header[0] = 0xFF.toByte()
        header[1] = 0xF9.toByte()
        header[2] = (((profile - 1) shl 6) + (freqIdx shl 2) + (channels shr 2)).toByte()
        header[3] = (((channels and 3) shl 6) + (packetLen shr 11)).toByte()
        header[4] = ((packetLen and 0x7FF) shr 3).toByte()
        header[5] = (((packetLen and 7) shl 5) + 0x1F).toByte()
        header[6] = 0xFC.toByte()
        return header + aac
    }

    // CRC-32/MPEG-2: non-reflected, init 0xFFFFFFFF, poly 0x04C11DB7, no final xor.
    private fun crc32Bytes(data: ByteArray): ByteArray {
        var crc = -1 // 0xFFFFFFFF
        for (b in data) {
            crc = crc xor (b.toInt() shl 24)
            repeat(8) {
                crc = if ((crc and -0x80000000) != 0) (crc shl 1) xor 0x04C11DB7 else (crc shl 1)
            }
        }
        return byteArrayOf(
            (crc shr 24).toByte(), (crc shr 16).toByte(),
            (crc shr 8).toByte(), crc.toByte()
        )
    }
}
