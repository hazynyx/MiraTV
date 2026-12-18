package com.hazynyx.miratv;

import com.hazynyx.testing.Assert;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;

public final class MiceServerTest {
    static void testParseSourceReady() throws Exception {
        byte[] name = "MyLaptop".getBytes(StandardCharsets.UTF_16LE);
        byte[] id = new byte[16];
        for (int i = 0; i < 16; i++) id[i] = (byte) (i + 1);
        int total = 4 + (3 + name.length) + (3 + 2) + (3 + 16);
        byte[] pkt = new byte[total];
        pkt[0] = (byte) (total >> 8);
        pkt[1] = (byte) total;
        pkt[2] = 0x01;
        pkt[3] = 0x01;
        int p = 4;
        pkt[p++] = 0x00; pkt[p++] = 0; pkt[p++] = (byte) name.length;
        System.arraycopy(name, 0, pkt, p, name.length); p += name.length;
        pkt[p++] = 0x02; pkt[p++] = 0; pkt[p++] = 2;
        pkt[p++] = (byte) (7236 >> 8); pkt[p++] = (byte) (7236 & 0xFF);
        pkt[p++] = 0x03; pkt[p++] = 0; pkt[p++] = 16;
        System.arraycopy(id, 0, pkt, p, 16);

        MiceServer.MiceFrame f = MiceServer.parseFrame(pkt, 0, pkt.length);
        Assert.assertEquals(1, f.version, "version");
        Assert.assertEquals(MiceServer.CMD_SOURCE_READY, f.command, "command");
        Assert.assertEquals("MyLaptop", f.sourceReady.friendlyName, "friendlyName");
        Assert.assertEquals(7236, f.sourceReady.rtspPort, "rtspPort");
        Assert.assertNotNull(f.sourceReady.sourceId, "sourceId");
        Assert.assertEquals(16, f.sourceReady.sourceId.length, "sourceId length");
    }

    static void testParseStopProjection() throws Exception {
        byte[] pkt = new byte[] { 0x00, 0x04, 0x01, 0x02 };
        MiceServer.MiceFrame f = MiceServer.parseFrame(pkt, 0, pkt.length);
        Assert.assertEquals(MiceServer.CMD_STOP_PROJECTION, f.command, "command");
        Assert.assertNull(f.sourceReady, "sourceReady");
    }

    static void testRejectTruncated() {
        byte[] pkt = new byte[] { 0x00, 0x08, 0x01, 0x01, 0x00, 0x00, 0x05, 0x41 };
        try {
            MiceServer.parseFrame(pkt, 0, pkt.length);
            Assert.assertTrue(false, "expected IOException");
        } catch (IOException expected) {
        }
    }

    static void testIsLocalLan() throws Exception {
        Assert.assertTrue(MiceServer.isLocalLanAddress(InetAddress.getByName("192.168.1.8")), "192.168");
        Assert.assertTrue(MiceServer.isLocalLanAddress(InetAddress.getByName("10.0.0.5")), "10.x");
        Assert.assertTrue(MiceServer.isLocalLanAddress(InetAddress.getByName("172.16.0.1")), "172.16");
        Assert.assertFalse(MiceServer.isLocalLanAddress(InetAddress.getByName("8.8.8.8")), "public IP");
    }
}
