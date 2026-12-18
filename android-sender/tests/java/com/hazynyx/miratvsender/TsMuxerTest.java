package com.hazynyx.miratvsender;

import com.hazynyx.testing.Assert;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

public final class TsMuxerTest {
    static void testVideoAndAudioRtpPackets() throws IOException {
        final List<byte[]> packets = new ArrayList<byte[]>();
        TsMuxer muxer = new TsMuxer(new TsMuxer.PacketSink() {
            @Override public void sendRtp(byte[] data, int length) {
                byte[] copy = new byte[length];
                System.arraycopy(data, 0, copy, 0, length);
                packets.add(copy);
            }
        }, true);

        byte[] spsPps = new byte[] { 0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1F, 0, 0, 0, 1, 0x68, (byte) 0xCE, 0x3C, (byte) 0x80 };
        muxer.setVideoCsd(spsPps);
        byte[] idr = new byte[] { 0, 0, 0, 1, 0x65, (byte) 0x88, (byte) 0x84, 0x21 };
        muxer.writeVideo(idr, 0, idr.length, 33_333L, true);

        byte[] aac = new byte[] { 0x21, 0x10, 0x04, 0x60 };
        muxer.writeAudioAdts(aac, 0, aac.length, 33_333L, TsMuxer.adtsSampleRateIndex(48000), 2);

        Assert.assertTrue(packets.size() >= 2, "expected RTP packets");
        ByteArrayOutputStream tsAll = new ByteArrayOutputStream();
        for (byte[] p : packets) {
            Assert.assertEquals(0x80, p[0] & 0xFF, "RTP v2");
            Assert.assertEquals(33, p[1] & 0x7F, "RTP PT=33 MP2T");
            Assert.assertEquals(0, (p.length - 12) % 188, "whole 188-byte TS packets");
            Assert.assertEquals(0x47, p[12] & 0xFF, "TS sync byte");
            tsAll.write(p, 12, p.length - 12);
        }

        byte[] ts = tsAll.toByteArray();
        boolean sawPat = false, sawPmt = false, sawVideo = false, sawAudio = false;
        for (int i = 0; i < ts.length; i += 188) {
            int pid = ((ts[i + 1] & 0x1F) << 8) | (ts[i + 2] & 0xFF);
            if (pid == TsMuxer.PID_PAT) sawPat = true;
            if (pid == TsMuxer.PID_PMT) sawPmt = true;
            if (pid == TsMuxer.PID_VIDEO) sawVideo = true;
            if (pid == TsMuxer.PID_AUDIO) sawAudio = true;
        }
        Assert.assertTrue(sawPat, "PAT present");
        Assert.assertTrue(sawPmt, "PMT present");
        Assert.assertTrue(sawVideo, "Video PID present");
        Assert.assertTrue(sawAudio, "Audio PID present");
    }

    static void testAdtsSampleRateLookup() {
        Assert.assertEquals(3, TsMuxer.adtsSampleRateIndex(48000), "48kHz index");
        Assert.assertEquals(4, TsMuxer.adtsSampleRateIndex(44100), "44.1kHz index");
    }
}
