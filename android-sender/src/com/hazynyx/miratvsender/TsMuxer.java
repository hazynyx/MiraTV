package com.hazynyx.miratvsender;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.util.Arrays;

/**
 * Lightweight MPEG-TS over RTP (PT=33) muxer compatible with Miracast / MiraTV TsPlayer.
 * Packs PAT (PID 0x0000), PMT (PID 0x1000), H.264 Annex-B video (PID 0x0100, stream 0x1B),
 * and AAC ADTS audio (PID 0x0101, stream 0x0F) into 188-byte TS packets, up to 7 per RTP packet.
 * No Android classes, so it can be unit-tested on the JVM.
 */
final class TsMuxer {
    static final int PID_PAT = 0x0000;
    static final int PID_PMT = 0x1000;
    static final int PID_VIDEO = 0x0100;
    static final int PID_AUDIO = 0x0101;
    private static final int TS_SIZE = 188;
    private static final int MAX_TS_PER_RTP = 7;

    interface PacketSink {
        void sendRtp(byte[] data, int length) throws IOException;
    }

    private final PacketSink sink;
    private final boolean hasAudio;
    private final int ssrc = 0x4D545631;
    private int rtpSeq = 1;
    private int ccPat, ccPmt, ccVideo, ccAudio;
    private final byte[] rtpBuf = new byte[12 + MAX_TS_PER_RTP * TS_SIZE];
    private int rtpTsCount = 0;
    private long lastRtpPts90k = 0;
    private long lastPsiMs = 0;
    private byte[] cachedCsd;

    TsMuxer(PacketSink sink, boolean hasAudio) {
        this.sink = sink;
        this.hasAudio = hasAudio;
    }

    static TsMuxer udp(final DatagramSocket socket, final InetAddress targetIp, final int targetPort, boolean hasAudio) {
        return new TsMuxer(new PacketSink() {
            @Override public void sendRtp(byte[] data, int length) throws IOException {
                socket.send(new DatagramPacket(data, length, targetIp, targetPort));
            }
        }, hasAudio);
    }

    synchronized void setVideoCsd(byte[] csd) {
        if (csd != null && csd.length > 0) {
            cachedCsd = Arrays.copyOf(csd, csd.length);
        }
    }

    synchronized void writeVideo(byte[] data, int offset, int length, long ptsUs, boolean keyframe) throws IOException {
        if (length <= 0) return;
        long now = System.currentTimeMillis();
        if (keyframe || now - lastPsiMs >= 250) {
            writePat();
            writePmt();
            lastPsiMs = now;
        }
        long pts90k = (ptsUs * 90L) / 1000L;
        lastRtpPts90k = pts90k;

        byte[] payload;
        if (keyframe && cachedCsd != null && !startsWithSps(data, offset, length)) {
            payload = new byte[cachedCsd.length + length];
            System.arraycopy(cachedCsd, 0, payload, 0, cachedCsd.length);
            System.arraycopy(data, offset, payload, cachedCsd.length, length);
        } else {
            payload = Arrays.copyOfRange(data, offset, offset + length);
        }
        writePes(PID_VIDEO, 0xE0, payload, pts90k, true);
        flushRtp();
    }

    synchronized void writeAudioAdts(byte[] aacRaw, int offset, int length, long ptsUs, int sampleRateIdx, int channels) throws IOException {
        if (!hasAudio || length <= 0) return;
        int adtsLen = length + 7;
        byte[] adts = new byte[adtsLen];
        // AAC-LC (profile=1 -> 01 in ADTS), sampleRateIdx (4 bits), channels (3 bits)
        adts[0] = (byte) 0xFF;
        adts[1] = (byte) 0xF1; // MPEG-4, layer 0, no CRC
        adts[2] = (byte) ((1 << 6) | ((sampleRateIdx & 0x0F) << 2) | ((channels >> 2) & 0x01));
        adts[3] = (byte) (((channels & 0x03) << 6) | ((adtsLen >> 11) & 0x03));
        adts[4] = (byte) ((adtsLen >> 3) & 0xFF);
        adts[5] = (byte) (((adtsLen & 0x07) << 5) | 0x1F);
        adts[6] = (byte) 0xFC;
        System.arraycopy(aacRaw, offset, adts, 7, length);

        long pts90k = (ptsUs * 90L) / 1000L;
        lastRtpPts90k = pts90k;
        writePes(PID_AUDIO, 0xC0, adts, pts90k, false);
        flushRtp();
    }

    static int adtsSampleRateIndex(int sampleRate) {
        int[] rates = { 96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350 };
        for (int i = 0; i < rates.length; i++) {
            if (rates[i] == sampleRate) return i;
        }
        return 3; // 48000 Hz default
    }

    private static boolean startsWithSps(byte[] d, int off, int len) {
        for (int i = off; i + 4 < off + Math.min(len, 16); i++) {
            if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1 && (d[i + 3] & 0x1F) == 7) return true;
        }
        return false;
    }

    private void writePat() throws IOException {
        byte[] sec = new byte[17];
        sec[0] = 0x00; // pointer_field
        sec[1] = 0x00; // table_id PAT
        sec[2] = (byte) 0xB0;
        sec[3] = 13;   // section_length
        sec[4] = 0x00; sec[5] = 0x01; // transport_stream_id
        sec[6] = (byte) 0xC1;
        sec[7] = 0x00; sec[8] = 0x00;
        sec[9] = 0x00; sec[10] = 0x01; // program 1
        sec[11] = (byte) (0xE0 | (PID_PMT >> 8));
        sec[12] = (byte) (PID_PMT & 0xFF);
        int crc = crc32Mpeg(sec, 1, 12);
        sec[13] = (byte) (crc >> 24);
        sec[14] = (byte) (crc >> 16);
        sec[15] = (byte) (crc >> 8);
        sec[16] = (byte) crc;
        writeSectionTs(PID_PAT, ccPat++, sec);
        ccPat &= 0x0F;
    }

    private void writePmt() throws IOException {
        int streamBytes = hasAudio ? 10 : 5;
        int sectionLen = 9 + streamBytes + 4;
        byte[] sec = new byte[1 + 3 + sectionLen];
        sec[0] = 0x00; // pointer_field
        sec[1] = 0x02; // table_id PMT
        sec[2] = (byte) (0xB0 | ((sectionLen >> 8) & 0x0F));
        sec[3] = (byte) (sectionLen & 0xFF);
        sec[4] = 0x00; sec[5] = 0x01; // program_number 1
        sec[6] = (byte) 0xC1;
        sec[7] = 0x00; sec[8] = 0x00;
        sec[9] = (byte) (0xE0 | (PID_VIDEO >> 8));
        sec[10] = (byte) (PID_VIDEO & 0xFF);
        sec[11] = (byte) 0xF0; sec[12] = 0x00; // program_info_length = 0

        int p = 13;
        sec[p++] = 0x1B; // H.264
        sec[p++] = (byte) (0xE0 | (PID_VIDEO >> 8));
        sec[p++] = (byte) (PID_VIDEO & 0xFF);
        sec[p++] = (byte) 0xF0; sec[p++] = 0x00;

        if (hasAudio) {
            sec[p++] = 0x0F; // AAC ADTS
            sec[p++] = (byte) (0xE0 | (PID_AUDIO >> 8));
            sec[p++] = (byte) (PID_AUDIO & 0xFF);
            sec[p++] = (byte) 0xF0; sec[p++] = 0x00;
        }

        int crc = crc32Mpeg(sec, 1, p - 1);
        sec[p++] = (byte) (crc >> 24);
        sec[p++] = (byte) (crc >> 16);
        sec[p++] = (byte) (crc >> 8);
        sec[p++] = (byte) crc;
        writeSectionTs(PID_PMT, ccPmt++, sec);
        ccPmt &= 0x0F;
    }

    private void writeSectionTs(int pid, int cc, byte[] sec) throws IOException {
        byte[] ts = new byte[TS_SIZE];
        Arrays.fill(ts, (byte) 0xFF);
        ts[0] = 0x47;
        ts[1] = (byte) (0x40 | ((pid >> 8) & 0x1F));
        ts[2] = (byte) (pid & 0xFF);
        ts[3] = (byte) (0x10 | (cc & 0x0F));
        System.arraycopy(sec, 0, ts, 4, sec.length);
        appendTs(ts);
    }

    private void writePes(int pid, int streamId, byte[] payload, long pts90k, boolean isVideo) throws IOException {
        int totalPesPayload = 8 + payload.length; // 3 optional flags/hdrLen + 5 PTS + payload
        int pesLenField = (!isVideo || totalPesPayload <= 65535) ? totalPesPayload : 0;

        byte[] pesHdr = new byte[14];
        pesHdr[0] = 0x00; pesHdr[1] = 0x00; pesHdr[2] = 0x01;
        pesHdr[3] = (byte) streamId;
        pesHdr[4] = (byte) (pesLenField >> 8);
        pesHdr[5] = (byte) (pesLenField & 0xFF);
        pesHdr[6] = (byte) 0x80;
        pesHdr[7] = (byte) 0x80; // PTS present
        pesHdr[8] = 0x05;        // PTS length
        pesHdr[9] = (byte) (0x21 | (((pts90k >> 30) & 0x07) << 1));
        pesHdr[10] = (byte) ((pts90k >> 22) & 0xFF);
        pesHdr[11] = (byte) (0x01 | (((pts90k >> 15) & 0x7F) << 1));
        pesHdr[12] = (byte) ((pts90k >> 7) & 0xFF);
        pesHdr[13] = (byte) (0x01 | ((pts90k & 0x7F) << 1));

        int total = pesHdr.length + payload.length;
        int offset = 0;
        boolean first = true;
        while (offset < total) {
            int cc = isVideo ? (ccVideo++ & 0x0F) : (ccAudio++ & 0x0F);
            int remaining = total - offset;
            byte[] ts = new byte[TS_SIZE];
            ts[0] = 0x47;
            ts[1] = (byte) ((first ? 0x40 : 0x00) | ((pid >> 8) & 0x1F));
            ts[2] = (byte) (pid & 0xFF);
            first = false;

            if (remaining >= 184) {
                ts[3] = (byte) (0x10 | cc);
                copyFromTwo(pesHdr, payload, offset, ts, 4, 184);
                offset += 184;
            } else {
                // Adaptation field stuffing so last TS packet is exactly 188 bytes
                int stuff = 184 - remaining;
                ts[3] = (byte) (0x30 | cc);
                if (stuff == 1) {
                    ts[4] = 0x00;
                } else {
                    ts[4] = (byte) (stuff - 1);
                    ts[5] = 0x00;
                    for (int k = 6; k < 4 + stuff; k++) ts[k] = (byte) 0xFF;
                }
                copyFromTwo(pesHdr, payload, offset, ts, 4 + stuff, remaining);
                offset += remaining;
            }
            appendTs(ts);
        }
    }

    private static void copyFromTwo(byte[] a, byte[] b, int srcOff, byte[] dst, int dstOff, int len) {
        int written = 0;
        if (srcOff < a.length) {
            int fromA = Math.min(len, a.length - srcOff);
            System.arraycopy(a, srcOff, dst, dstOff, fromA);
            written += fromA;
            srcOff += fromA;
        }
        if (written < len) {
            int bOff = srcOff - a.length;
            System.arraycopy(b, bOff, dst, dstOff + written, len - written);
        }
    }

    private void appendTs(byte[] ts) throws IOException {
        System.arraycopy(ts, 0, rtpBuf, 12 + rtpTsCount * TS_SIZE, TS_SIZE);
        rtpTsCount++;
        if (rtpTsCount >= MAX_TS_PER_RTP) {
            flushRtp();
        }
    }

    synchronized void flushRtp() throws IOException {
        if (rtpTsCount == 0) return;
        int seq = rtpSeq++;
        long ts = lastRtpPts90k;
        rtpBuf[0] = (byte) 0x80; // V=2
        rtpBuf[1] = 33;          // PT=33 (MP2T)
        rtpBuf[2] = (byte) (seq >> 8);
        rtpBuf[3] = (byte) seq;
        rtpBuf[4] = (byte) (ts >> 24);
        rtpBuf[5] = (byte) (ts >> 16);
        rtpBuf[6] = (byte) (ts >> 8);
        rtpBuf[7] = (byte) ts;
        rtpBuf[8] = (byte) (ssrc >> 24);
        rtpBuf[9] = (byte) (ssrc >> 16);
        rtpBuf[10] = (byte) (ssrc >> 8);
        rtpBuf[11] = (byte) ssrc;
        sink.sendRtp(rtpBuf, 12 + rtpTsCount * TS_SIZE);
        rtpTsCount = 0;
    }

    private static int crc32Mpeg(byte[] data, int off, int len) {
        int crc = 0xFFFFFFFF;
        for (int i = 0; i < len; i++) {
            crc ^= (data[off + i] & 0xFF) << 24;
            for (int b = 0; b < 8; b++) {
                if ((crc & 0x80000000) != 0) crc = (crc << 1) ^ 0x04C11DB7;
                else crc <<= 1;
            }
        }
        return crc;
    }
}
