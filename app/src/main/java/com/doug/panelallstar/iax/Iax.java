package com.doug.panelallstar.iax;

import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;

/**
 * IAX2 wire format (RFC 5456): constants, full frames, mini frames and information elements.
 * Pure Java so it can be unit tested on the JVM.
 */
public final class Iax {
    private Iax() {}

    public static final Charset UTF8 = Charset.forName("UTF-8");
    public static final int DEFAULT_PORT = 4569;
    public static final int PROTOCOL_VERSION = 2;

    // Frame types (RFC 5456 section 8.2)
    public static final int FT_DTMF_END = 0x01;
    public static final int FT_VOICE = 0x02;
    public static final int FT_VIDEO = 0x03;
    public static final int FT_CONTROL = 0x04;
    public static final int FT_NULL = 0x05;
    public static final int FT_IAX = 0x06;
    public static final int FT_TEXT = 0x07;
    public static final int FT_IMAGE = 0x08;
    public static final int FT_HTML = 0x09;
    public static final int FT_CNG = 0x0A;
    public static final int FT_MODEM = 0x0B;
    public static final int FT_DTMF_BEGIN = 0x0C;

    // IAX frame subclasses (RFC 5456 section 8.4, plus CALLTOKEN from RFC 5456 errata / Asterisk)
    public static final int NEW = 0x01;
    public static final int PING = 0x02;
    public static final int PONG = 0x03;
    public static final int ACK = 0x04;
    public static final int HANGUP = 0x05;
    public static final int REJECT = 0x06;
    public static final int ACCEPT = 0x07;
    public static final int AUTHREQ = 0x08;
    public static final int AUTHREP = 0x09;
    public static final int INVAL = 0x0A;
    public static final int LAGRQ = 0x0B;
    public static final int LAGRP = 0x0C;
    public static final int REGREQ = 0x0D;
    public static final int REGAUTH = 0x0E;
    public static final int REGACK = 0x0F;
    public static final int REGREJ = 0x10;
    public static final int REGREL = 0x11;
    public static final int VNAK = 0x12;
    public static final int DPREQ = 0x13;
    public static final int DPREP = 0x14;
    public static final int DIAL = 0x15;
    public static final int TXREQ = 0x16;
    public static final int TXCNT = 0x17;
    public static final int TXACC = 0x18;
    public static final int TXREADY = 0x19;
    public static final int TXREL = 0x1A;
    public static final int TXREJ = 0x1B;
    public static final int QUELCH = 0x1C;
    public static final int UNQUELCH = 0x1D;
    public static final int POKE = 0x1E;
    public static final int MWI = 0x20;
    public static final int UNSUPPORT = 0x21;
    public static final int TRANSFER = 0x22;
    public static final int CALLTOKEN = 0x28;

    // Control frame subclasses (RFC 5456 section 8.3; 12/13 are Asterisk radio key/unkey)
    public static final int CTL_HANGUP = 0x01;
    public static final int CTL_RINGING = 0x03;
    public static final int CTL_ANSWER = 0x04;
    public static final int CTL_BUSY = 0x05;
    public static final int CTL_CONGESTION = 0x08;
    public static final int CTL_KEY = 0x0C;
    public static final int CTL_UNKEY = 0x0D;
    public static final int CTL_PROGRESS = 0x0E;
    public static final int CTL_PROCEEDING = 0x0F;
    public static final int CTL_HOLD = 0x10;
    public static final int CTL_UNHOLD = 0x11;

    // Information elements (RFC 5456 section 8.6)
    public static final int IE_CALLED_NUMBER = 0x01;
    public static final int IE_CALLING_NUMBER = 0x02;
    public static final int IE_CALLING_ANI = 0x03;
    public static final int IE_CALLING_NAME = 0x04;
    public static final int IE_CALLED_CONTEXT = 0x05;
    public static final int IE_USERNAME = 0x06;
    public static final int IE_PASSWORD = 0x07;
    public static final int IE_CAPABILITY = 0x08;
    public static final int IE_FORMAT = 0x09;
    public static final int IE_LANGUAGE = 0x0A;
    public static final int IE_VERSION = 0x0B;
    public static final int IE_ADSICPE = 0x0C;
    public static final int IE_DNID = 0x0D;
    public static final int IE_AUTHMETHODS = 0x0E;
    public static final int IE_CHALLENGE = 0x0F;
    public static final int IE_MD5_RESULT = 0x10;
    public static final int IE_RSA_RESULT = 0x11;
    public static final int IE_APPARENT_ADDR = 0x12;
    public static final int IE_REFRESH = 0x13;
    public static final int IE_DPSTATUS = 0x14;
    public static final int IE_CALLNO = 0x15;
    public static final int IE_CAUSE = 0x16;
    public static final int IE_DATETIME = 0x1F;
    public static final int IE_CAUSECODE = 0x2A;
    public static final int IE_CALLTOKEN = 0x36;

    public static final int AUTH_PLAINTEXT = 0x0001;
    public static final int AUTH_MD5 = 0x0002;
    public static final int AUTH_RSA = 0x0004;

    /** G.711 mu-law, the only codec this client offers. */
    public static final int FORMAT_ULAW = 0x00000004;

    /** RFC 5456 section 8.1.1: subclass values of 0x80 and above are sent as a power of two. */
    public static int encodeSubclass(int value) {
        if (value < 0x80) return value;
        if (Integer.bitCount(value) != 1) throw new IllegalArgumentException("subclass not a power of 2: " + value);
        return 0x80 | Integer.numberOfTrailingZeros(value);
    }

    public static int decodeSubclass(int b) {
        b &= 0xFF;
        if ((b & 0x80) != 0) {
            int shift = b & 0x7F;
            return shift < 31 ? (1 << shift) : 0;
        }
        return b;
    }

    /** True for frames that do not consume a sequence number (RFC 5456 section 7). */
    public static boolean isUncounted(int type, int subclass) {
        return type == FT_IAX && (subclass == ACK || subclass == INVAL || subclass == VNAK
                || subclass == TXCNT || subclass == TXACC);
    }

    public static String iaxName(int subclass) {
        switch (subclass) {
            case NEW: return "NEW";
            case PING: return "PING";
            case PONG: return "PONG";
            case ACK: return "ACK";
            case HANGUP: return "HANGUP";
            case REJECT: return "REJECT";
            case ACCEPT: return "ACCEPT";
            case AUTHREQ: return "AUTHREQ";
            case AUTHREP: return "AUTHREP";
            case INVAL: return "INVAL";
            case LAGRQ: return "LAGRQ";
            case LAGRP: return "LAGRP";
            case REGREQ: return "REGREQ";
            case REGAUTH: return "REGAUTH";
            case REGACK: return "REGACK";
            case REGREJ: return "REGREJ";
            case REGREL: return "REGREL";
            case VNAK: return "VNAK";
            case POKE: return "POKE";
            case CALLTOKEN: return "CALLTOKEN";
            default: return "IAX#" + subclass;
        }
    }

    public static String describe(FullFrame f) {
        String what;
        switch (f.type) {
            case FT_IAX: what = iaxName(f.subclass); break;
            case FT_VOICE: what = "VOICE fmt=" + f.subclass; break;
            case FT_CONTROL: what = "CONTROL " + f.subclass; break;
            default: what = "TYPE" + f.type + "/" + f.subclass;
        }
        return what + " s=" + f.srcCall + " d=" + f.dstCall + " ts=" + f.timestamp
                + " o=" + f.oseq + " i=" + f.iseq + (f.retransmit ? " R" : "");
    }

    /** Ordered list of information elements. */
    public static final class Ies {
        private final List<int[]> ids = new ArrayList<int[]>();
        private final List<byte[]> values = new ArrayList<byte[]>();

        public Ies add(int id, byte[] value) {
            if (value.length > 255) throw new IllegalArgumentException("IE too long");
            ids.add(new int[]{id});
            values.add(value);
            return this;
        }

        public Ies addString(int id, String s) { return add(id, s.getBytes(UTF8)); }

        public Ies addShort(int id, int v) { return add(id, new byte[]{(byte) (v >> 8), (byte) v}); }

        public Ies addInt(int id, int v) {
            return add(id, new byte[]{(byte) (v >>> 24), (byte) (v >>> 16), (byte) (v >>> 8), (byte) v});
        }

        public Ies addEmpty(int id) { return add(id, new byte[0]); }

        public byte[] get(int id) {
            for (int i = 0; i < ids.size(); i++) if (ids.get(i)[0] == id) return values.get(i);
            return null;
        }

        public boolean has(int id) { return get(id) != null; }

        public String getString(int id) {
            byte[] v = get(id);
            return v == null ? null : new String(v, UTF8);
        }

        public int getShort(int id, int def) {
            byte[] v = get(id);
            if (v == null || v.length < 2) return def;
            return ((v[0] & 0xFF) << 8) | (v[1] & 0xFF);
        }

        public int getInt(int id, int def) {
            byte[] v = get(id);
            if (v == null || v.length < 4) return def;
            return ((v[0] & 0xFF) << 24) | ((v[1] & 0xFF) << 16) | ((v[2] & 0xFF) << 8) | (v[3] & 0xFF);
        }

        public int size() { return ids.size(); }

        public byte[] encode() {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            for (int i = 0; i < ids.size(); i++) {
                byte[] v = values.get(i);
                out.write(ids.get(i)[0]);
                out.write(v.length);
                out.write(v, 0, v.length);
            }
            return out.toByteArray();
        }

        public static Ies parse(byte[] buf, int off, int len) {
            Ies ies = new Ies();
            int p = off, end = off + len;
            while (p + 2 <= end) {
                int id = buf[p] & 0xFF;
                int l = buf[p + 1] & 0xFF;
                p += 2;
                if (p + l > end) break; // truncated IE: stop, keep what we have
                byte[] v = new byte[l];
                System.arraycopy(buf, p, v, 0, l);
                ies.add(id, v);
                p += l;
            }
            return ies;
        }
    }

    /** RFC 5456 section 8.1.1 full frame. */
    public static final class FullFrame {
        public int srcCall;
        public int dstCall;
        public boolean retransmit;
        public long timestamp; // unsigned 32 bit
        public int oseq;
        public int iseq;
        public int type;
        public int subclass;
        public byte[] payload = new byte[0];

        public static final int HEADER = 12;

        public Ies ies() { return Ies.parse(payload, 0, payload.length); }

        public byte[] encode() {
            byte[] out = new byte[HEADER + payload.length];
            out[0] = (byte) (0x80 | ((srcCall >> 8) & 0x7F));
            out[1] = (byte) srcCall;
            out[2] = (byte) ((retransmit ? 0x80 : 0) | ((dstCall >> 8) & 0x7F));
            out[3] = (byte) dstCall;
            out[4] = (byte) (timestamp >>> 24);
            out[5] = (byte) (timestamp >>> 16);
            out[6] = (byte) (timestamp >>> 8);
            out[7] = (byte) timestamp;
            out[8] = (byte) oseq;
            out[9] = (byte) iseq;
            out[10] = (byte) type;
            out[11] = (byte) encodeSubclass(subclass);
            System.arraycopy(payload, 0, out, HEADER, payload.length);
            return out;
        }

        /** Returns null if the buffer is not a full frame. */
        public static FullFrame parse(byte[] b, int len) {
            if (len < HEADER || (b[0] & 0x80) == 0) return null;
            FullFrame f = new FullFrame();
            f.srcCall = ((b[0] & 0x7F) << 8) | (b[1] & 0xFF);
            f.retransmit = (b[2] & 0x80) != 0;
            f.dstCall = ((b[2] & 0x7F) << 8) | (b[3] & 0xFF);
            f.timestamp = ((long) (b[4] & 0xFF) << 24) | ((b[5] & 0xFF) << 16) | ((b[6] & 0xFF) << 8) | (b[7] & 0xFF);
            f.oseq = b[8] & 0xFF;
            f.iseq = b[9] & 0xFF;
            f.type = b[10] & 0xFF;
            f.subclass = decodeSubclass(b[11]);
            f.payload = new byte[len - HEADER];
            System.arraycopy(b, HEADER, f.payload, 0, len - HEADER);
            return f;
        }
    }

    /** RFC 5456 section 8.1.2 mini frame: 15-bit source call, 16-bit timestamp, then voice data. */
    public static byte[] encodeMini(int srcCall, int ts16, byte[] data, int off, int len) {
        byte[] out = new byte[4 + len];
        out[0] = (byte) ((srcCall >> 8) & 0x7F);
        out[1] = (byte) srcCall;
        out[2] = (byte) (ts16 >> 8);
        out[3] = (byte) ts16;
        System.arraycopy(data, off, out, 4, len);
        return out;
    }

    public static int miniSrcCall(byte[] b) { return ((b[0] & 0x7F) << 8) | (b[1] & 0xFF); }

    public static int miniTs(byte[] b) { return ((b[2] & 0xFF) << 8) | (b[3] & 0xFF); }
}
