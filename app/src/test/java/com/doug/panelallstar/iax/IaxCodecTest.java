package com.doug.panelallstar.iax;

import static org.junit.Assert.*;

import org.junit.Test;

public class IaxCodecTest {

    @Test public void fullFrameRoundTrip() {
        Iax.FullFrame f = new Iax.FullFrame();
        f.srcCall = 0x1234;
        f.dstCall = 0x0567;
        f.retransmit = true;
        f.timestamp = 0xDEADBEEFL;
        f.oseq = 200;
        f.iseq = 7;
        f.type = Iax.FT_IAX;
        f.subclass = Iax.NEW;
        f.payload = new Iax.Ies().addString(Iax.IE_USERNAME, "radio1").addEmpty(Iax.IE_CALLTOKEN).encode();
        byte[] b = f.encode();
        assertEquals(0x80 | 0x12, b[0] & 0xFF);
        assertEquals(0x80 | 0x05, b[2] & 0xFF);
        Iax.FullFrame g = Iax.FullFrame.parse(b, b.length);
        assertNotNull(g);
        assertEquals(f.srcCall, g.srcCall);
        assertEquals(f.dstCall, g.dstCall);
        assertTrue(g.retransmit);
        assertEquals(f.timestamp, g.timestamp);
        assertEquals(200, g.oseq);
        assertEquals(7, g.iseq);
        assertEquals(Iax.NEW, g.subclass);
        Iax.Ies ies = g.ies();
        assertEquals("radio1", ies.getString(Iax.IE_USERNAME));
        assertTrue(ies.has(Iax.IE_CALLTOKEN));
        assertEquals(0, ies.get(Iax.IE_CALLTOKEN).length);
    }

    @Test public void subclassPowerOfTwoEncoding() {
        assertEquals(0x04, Iax.encodeSubclass(Iax.FORMAT_ULAW));
        assertEquals(0x80 | 8, Iax.encodeSubclass(0x100));
        assertEquals(0x100, Iax.decodeSubclass(0x88));
        assertEquals(0x28, Iax.decodeSubclass(Iax.encodeSubclass(Iax.CALLTOKEN)));
    }

    @Test public void miniFrame() {
        byte[] data = new byte[160];
        data[0] = 1;
        byte[] m = Iax.encodeMini(0x2345, 0xABCD, data, 0, 160);
        assertEquals(164, m.length);
        assertEquals(0, m[0] & 0x80);
        assertEquals(0x2345, Iax.miniSrcCall(m));
        assertEquals(0xABCD, Iax.miniTs(m));
        assertEquals(1, m[4]);
    }

    @Test public void ieIntsAndTruncation() {
        byte[] b = new Iax.Ies().addInt(Iax.IE_FORMAT, 4).addShort(Iax.IE_REFRESH, 60).encode();
        Iax.Ies ies = Iax.Ies.parse(b, 0, b.length);
        assertEquals(4, ies.getInt(Iax.IE_FORMAT, -1));
        assertEquals(60, ies.getShort(Iax.IE_REFRESH, -1));
        Iax.Ies cut = Iax.Ies.parse(b, 0, b.length - 1);
        assertEquals(1, cut.size());
    }

    @Test public void md5MatchesRfc1321Vector() {
        // RFC 1321 test vector: MD5("abc")
        assertEquals("900150983cd24fb0d6963f7d28e17f72", IaxClient.md5Hex("abc"));
    }

    @Test public void ulawKnownValues() {
        assertEquals((byte) 0xFF, Ulaw.encode(0));
        assertEquals((byte) 0x80, Ulaw.encode(32767));
        assertEquals((byte) 0x00, Ulaw.encode(-32768));
        assertEquals(0, Ulaw.decode((byte) 0xFF));
        assertEquals(32124, Ulaw.decode((byte) 0x80));
        assertEquals(-32124, Ulaw.decode((byte) 0x00));
    }

    @Test public void ulawRoundTripIsClose() {
        for (int x = -32000; x <= 32000; x += 37) {
            int y = Ulaw.decode(Ulaw.encode(x));
            int err = Math.abs(x - y);
            assertTrue("x=" + x + " y=" + y, err <= Math.max(8, Math.abs(x) / 16));
        }
    }
}
