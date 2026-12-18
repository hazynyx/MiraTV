package com.hazynyx.miratv;

import com.hazynyx.testing.Assert;

public final class WfdCapsTest {
    static void testEdidChecksumAndLength() {
        String edid = WfdCaps.edid();
        Assert.assertTrue(edid.startsWith("0001 "), "EDID header");
        String hex = edid.substring(5);
        Assert.assertEquals(256, hex.length(), "EDID hex length");
        int sum = 0;
        for (int i = 0; i < 256; i += 2) {
            sum += Integer.parseInt(hex.substring(i, i + 2), 16);
        }
        Assert.assertEquals(0, sum & 0xFF, "EDID checksum");
    }

    static void testDescribeNoHdcpAndSafeKeys() {
        String out = WfdCaps.describe(
                "wfd_content_protection\r\nwfd_display_edid\r\nwfd_client_rtp_ports\r\nbad\nkey\r\n",
                19000);
        Assert.assertTrue(out.contains("wfd_content_protection: none\r\n"), "no HDCP");
        Assert.assertTrue(out.contains("wfd_display_edid: 0001 "), "EDID present");
        Assert.assertTrue(out.contains("wfd_client_rtp_ports: RTP/AVP/UDP;unicast 19000 0 mode=play\r\n"), "RTP port");
        Assert.assertFalse(out.contains("bad"), "reject unsafe key");
    }
}
