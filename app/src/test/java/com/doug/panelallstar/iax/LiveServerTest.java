package com.doug.panelallstar.iax;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.Test;

/**
 * Runs only when IAX_HOST is set, e.g. against test-asterisk/:
 *   IAX_HOST=127.0.0.1 IAX_USER=radio1 IAX_PASS=... IAX_DIAL=1999 ./gradlew :app:testDebugUnitTest
 * Registers, calls the echo extension, transmits a 2 s tone, checks it comes back, then hangs up and
 * unregisters.
 */
public class LiveServerTest {

    @Test public void registerCallEchoHangup() throws Exception {
        String host = System.getenv("IAX_HOST");
        assumeTrue("IAX_HOST not set", host != null && host.length() > 0);

        IaxClient.Config cfg = new IaxClient.Config();
        cfg.host = host;
        cfg.username = System.getenv("IAX_USER");
        cfg.password = System.getenv("IAX_PASS");
        cfg.dialString = System.getenv("IAX_DIAL") != null ? System.getenv("IAX_DIAL") : "1999";
        cfg.debug = true;

        final StringBuffer phases = new StringBuffer();
        final AtomicInteger rxFrames = new AtomicInteger();
        final AtomicLong rxEnergy = new AtomicLong();
        final AtomicInteger keys = new AtomicInteger();
        IaxClient c = new IaxClient(cfg, new IaxClient.Listener() {
            @Override public void onPhase(IaxClient.Phase p, String d) {
                phases.append(p).append('(').append(d).append(") ");
                System.out.println("PHASE " + p + " " + d);
            }
            @Override public void onVoice(byte[] u, int off, int len) {
                rxFrames.incrementAndGet();
                long e = 0;
                for (int i = 0; i < len; i++) { int s = Ulaw.decode(u[off + i]); e += Math.abs(s); }
                rxEnergy.addAndGet(e / Math.max(1, len));
            }
            @Override public void onRemoteKey(boolean k) { keys.incrementAndGet(); System.out.println("REMOTE KEY " + k); }
            @Override public void onLog(String s) { if (!s.contains("VOICE") && !s.startsWith("-> ACK") && !s.startsWith("<- ACK")) System.out.println("LOG " + s); }
        });
        c.start();
        long until = System.currentTimeMillis() + 15000;
        while (!c.isCallUp() && System.currentTimeMillis() < until) Thread.sleep(50);
        assertTrue("call did not come up: " + phases, c.isCallUp());

        // Transmit 2 s of 1 kHz tone, paced at 20 ms.
        c.setPtt(true);
        Thread.sleep(60);
        short[] pcm = new short[160];
        byte[] u = new byte[160];
        int n = 0;
        long t0 = System.nanoTime();
        for (int frame = 0; frame < 100; frame++) {
            for (int i = 0; i < 160; i++, n++) pcm[i] = (short) (8000 * Math.sin(2 * Math.PI * 1000 * n / 8000.0));
            Ulaw.encode(pcm, 0, u, 0, 160);
            c.sendVoice(u, 0, 160);
            long next = t0 + (frame + 1) * 20000000L;
            long wait = (next - System.nanoTime()) / 1000000L;
            if (wait > 0) Thread.sleep(wait);
        }
        c.setPtt(false);
        Thread.sleep(1500);
        int frames = rxFrames.get();
        long avg = frames == 0 ? 0 : rxEnergy.get() / frames;
        System.out.println("received frames=" + frames + " avg|pcm|=" + avg + " remoteKeyEvents=" + keys.get());
        assertTrue("call dropped during test: " + phases, c.isCallUp());

        c.shutdown();
        c.join(5000);
        assertFalse(c.isRunning());
        System.out.println("phases: " + phases);
        assertTrue("expected echoed audio", frames >= 50 && avg > 1000);
    }
}
