package com.doug.panelallstar.iax;

/** ITU-T G.711 mu-law encode/decode for 16-bit linear PCM. */
public final class Ulaw {
    private Ulaw() {}

    private static final int BIAS = 0x84;
    private static final int CLIP = 32635;
    private static final short[] DECODE = new short[256];

    static {
        for (int i = 0; i < 256; i++) {
            int u = ~i & 0xFF;
            int sign = u & 0x80;
            int exponent = (u >> 4) & 0x07;
            int mantissa = u & 0x0F;
            int sample = (((mantissa << 3) + BIAS) << exponent) - BIAS;
            DECODE[i] = (short) (sign != 0 ? -sample : sample);
        }
    }

    public static byte encode(int pcm) {
        int sign = (pcm >> 8) & 0x80;
        if (sign != 0) pcm = -pcm;
        if (pcm > CLIP) pcm = CLIP;
        pcm += BIAS;
        int exponent = 7;
        for (int mask = 0x4000; (pcm & mask) == 0 && exponent > 0; mask >>= 1) exponent--;
        int mantissa = (pcm >> (exponent + 3)) & 0x0F;
        return (byte) ~(sign | (exponent << 4) | mantissa);
    }

    public static short decode(byte u) { return DECODE[u & 0xFF]; }

    public static void encode(short[] pcm, int pcmOff, byte[] out, int outOff, int n) {
        for (int i = 0; i < n; i++) out[outOff + i] = encode(pcm[pcmOff + i]);
    }

    public static void decode(byte[] in, int inOff, short[] out, int outOff, int n) {
        for (int i = 0; i < n; i++) out[outOff + i] = DECODE[in[inOff + i] & 0xFF];
    }
}
