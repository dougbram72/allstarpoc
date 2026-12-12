package com.doug.panelallstar.iax;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Random;

/**
 * One IAX2 registration plus one ongoing call, written from RFC 5456.
 *
 * Everything that touches the socket runs on one network thread, except outgoing voice, which is
 * sent from the caller's (audio) thread. All protocol state is guarded by {@link #lock}.
 *
 * Flow: REGREQ (call token, MD5) -> REGACK -> NEW (call token, MD5) -> ACCEPT -> ANSWER.
 * Any failure tears everything down and retries after an exponential backoff.
 */
public final class IaxClient {

    public enum Phase { OFFLINE, REGISTERING, REGISTERED, CONNECTED, ERROR }

    public interface Listener {
        void onPhase(Phase phase, String detail);
        /** One received voice payload (mu-law). Called on the network thread. */
        void onVoice(byte[] ulaw, int off, int len);
        /** Far end sent a radio KEY (true) or UNKEY (false) control frame. */
        void onRemoteKey(boolean keyed);
        void onLog(String line);
    }

    public static final class Config {
        public String host = "";
        public int port = Iax.DEFAULT_PORT;
        public String username = "";
        public String password = "";
        public String dialString = "";
        /** Send Asterisk radio KEY/UNKEY control frames around each transmission. */
        public boolean sendKeyFrames = true;
        public int refreshSeconds = 60;
        public boolean debug = false;
    }

    // Tunables
    private static final int RETRANSMIT_FIRST_MS = 500;
    private static final int MAX_TRIES = 5;          // 0.5+1+2+4+8 s before giving up
    private static final int BACKOFF_MAX_S = 60;
    private static final int CALL_PING_MS = 20000;
    private static final int LINK_TIMEOUT_MS = 65000;
    private static final int STABLE_CALL_MS = 30000;
    private static final int SHUTDOWN_MAX_MS = 3000;
    private static final int TICK_MS = 20;

    private static final int KIND_REG = 1;
    private static final int KIND_CALL = 2;

    // Call states
    private static final int C_NEW_SENT = 1;
    private static final int C_ACCEPTED = 2;
    private static final int C_UP = 3;
    private static final int C_HANGUP_SENT = 4;

    private final Config cfg;
    private final Listener listener;
    private final Object lock = new Object();
    private final Random rnd = new SecureRandom();

    private DatagramSocket socket;
    private InetSocketAddress server;
    private Thread thread;
    private volatile boolean running;
    private volatile boolean shutdownRequested;
    private volatile boolean pttWanted;

    // --- state below guarded by lock ---
    private Session reg;              // registration transaction in progress, or null
    private Session call;             // the call, or null
    private boolean registered;
    private long nextRegisterAt;
    private long retryAt = 0;         // when to (re)start after a failure; 0 = now
    private boolean waitingRetry = true;
    private int failures;
    private Phase phase = Phase.OFFLINE;
    private String phaseDetail = "";
    private boolean shuttingDown;
    private long shutdownDeadline;
    private boolean pttSent;
    private boolean voiceBurstStart = true;
    private long lastVoiceTs = -20;
    private long upSince;
    private long lastPingAt;

    private final class Pending {
        byte[] data;
        int oseq;
        int tries;
        long nextAt;
        String what;
    }

    private final class Session {
        final int kind;
        final int localCall;
        int remoteCall;
        int oseq;
        int iseq;
        long startMs;
        long lastTs = -1;
        long lastRx;
        byte[] token;
        int tokenRounds;
        boolean authSent;
        boolean release;      // registration session that is a REGREL
        int state;
        final List<Pending> pending = new ArrayList<Pending>();

        Session(int kind) {
            this.kind = kind;
            this.localCall = newCallNumber();
            this.startMs = now();
            this.lastRx = startMs;
        }

        long nextTs() {
            long t = now() - startMs;
            if (t <= lastTs) t = lastTs + 1;
            lastTs = t;
            return t;
        }

        void resetForToken() {
            oseq = 0;
            iseq = 0;
            pending.clear();
            remoteCall = 0;
        }

        String name() { return kind == KIND_REG ? (release ? "unreg" : "reg") : "call"; }
    }

    public IaxClient(Config cfg, Listener listener) {
        this.cfg = cfg;
        this.listener = listener;
    }

    // ------------------------------------------------------------------ public API

    public void start() {
        if (running) return;
        running = true;
        thread = new Thread(new Runnable() {
            @Override public void run() { loop(); }
        }, "iax2");
        thread.start();
    }

    /** Hang up, unregister, then stop. Returns immediately; the thread exits within ~3 s. */
    public void shutdown() { shutdownRequested = true; }

    /** Waits for the network thread to finish after {@link #shutdown()}. */
    public void join(long millis) {
        Thread t = thread;
        if (t == null) return;
        try { t.join(millis); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
    }

    public boolean isRunning() { return running; }

    /** PTT state; the network thread sends KEY/UNKEY within one tick. */
    public void setPtt(boolean down) { pttWanted = down; }

    public boolean isCallUp() {
        synchronized (lock) { return call != null && call.state == C_UP; }
    }

    /**
     * Send one 20 ms mu-law frame (160 bytes). Safe to call from the audio thread.
     * The first frame of each transmission is a full frame; the rest are mini frames.
     */
    public void sendVoice(byte[] ulaw, int off, int len) {
        synchronized (lock) {
            Session s = call;
            if (s == null || s.state != C_UP || shuttingDown) return;
            long nowTs = now() - s.startMs;
            long ts;
            if (voiceBurstStart) {
                ts = Math.max(roundUp20(nowTs), lastVoiceTs + 20);
            } else {
                ts = lastVoiceTs + 20;
                if (ts < nowTs - 200) ts = roundUp20(nowTs); // capture stalled: resync to the clock
            }
            boolean full = voiceBurstStart || ((ts >>> 16) != (lastVoiceTs >>> 16)) || lastVoiceTs < 0;
            byte[] data = new byte[len];
            System.arraycopy(ulaw, off, data, 0, len);
            if (full) {
                sendFull(s, Iax.FT_VOICE, Iax.FORMAT_ULAW, data, ts);
            } else {
                transmit(Iax.encodeMini(s.localCall, (int) (ts & 0xFFFF), data, 0, len));
            }
            if (ts > s.lastTs) s.lastTs = ts;
            lastVoiceTs = ts;
            voiceBurstStart = false;
        }
    }

    // ------------------------------------------------------------------ network loop

    private void loop() {
        byte[] buf = new byte[2048];
        DatagramPacket pkt = new DatagramPacket(buf, buf.length);
        try {
            socket = new DatagramSocket();
            socket.setSoTimeout(TICK_MS);
        } catch (IOException e) {
            setPhase(Phase.ERROR, "socket: " + e.getMessage());
            running = false;
            return;
        }
        log("local UDP port " + socket.getLocalPort());
        while (running) {
            boolean got = false;
            try {
                pkt.setLength(buf.length);
                socket.receive(pkt);
                got = true;
            } catch (SocketTimeoutException ignored) {
            } catch (IOException e) {
                if (!running) break;
                synchronized (lock) { fail("network: " + e.getMessage()); }
            }
            synchronized (lock) {
                try {
                    if (got) onPacket(buf, pkt.getLength(), pkt.getAddress(), pkt.getPort());
                    tick();
                } catch (RuntimeException e) {
                    log("internal error: " + e);
                    fail("internal: " + e.getClass().getSimpleName());
                }
            }
        }
        socket.close();
        synchronized (lock) { setPhase(Phase.OFFLINE, ""); }
    }

    private void tick() {
        long now = now();

        if (shutdownRequested && !shuttingDown) beginShutdown(now);
        if (shuttingDown) {
            retransmitAll(now);
            boolean callDone = call == null || call.pending.isEmpty();
            boolean regDone = reg == null;
            if ((callDone && regDone) || now >= shutdownDeadline) {
                if (call != null && !call.pending.isEmpty()) log("hangup not acknowledged");
                if (reg != null) log("unregister not confirmed");
                call = null;
                reg = null;
                running = false;
            }
            return;
        }

        if (waitingRetry) {
            if (now >= retryAt) {
                waitingRetry = false;
                beginRegistration(false);
            }
            return;
        }

        retransmitAll(now);

        if (registered && reg == null && now >= nextRegisterAt) beginRegistration(false);

        Session c = call;
        if (c != null && c.state == C_UP) {
            if (pttWanted != pttSent) {
                pttSent = pttWanted;
                if (pttSent) voiceBurstStart = true;
                if (cfg.sendKeyFrames) {
                    sendFull(c, Iax.FT_CONTROL, pttSent ? Iax.CTL_KEY : Iax.CTL_UNKEY, new byte[0], -1);
                }
            }
            if (now - lastPingAt >= CALL_PING_MS) {
                lastPingAt = now;
                sendFull(c, Iax.FT_IAX, Iax.PING, new byte[0], -1);
            }
            if (now - c.lastRx > LINK_TIMEOUT_MS) {
                fail("link timeout");
                return;
            }
            if (failures > 0 && now - upSince > STABLE_CALL_MS) failures = 0;
        }
    }

    private void retransmitAll(long now) {
        if (reg != null && !retransmit(reg, now)) {
            Session s = reg;
            reg = null;
            if (s.release) log("unregister timed out");
            else fail("no answer from server (registration)");
            return;
        }
        if (call != null && !retransmit(call, now)) {
            if (shuttingDown) { call = null; return; }
            fail("no answer from server (call)");
        }
    }

    /** Returns false if a frame ran out of retries. */
    private boolean retransmit(Session s, long now) {
        for (Pending p : s.pending) {
            if (now < p.nextAt) continue;
            if (p.tries >= MAX_TRIES) {
                log(s.name() + ": gave up on " + p.what);
                return false;
            }
            p.data[2] |= (byte) 0x80; // R bit
            transmit(p.data);
            p.tries++;
            p.nextAt = now + ((long) RETRANSMIT_FIRST_MS << p.tries);
            if (cfg.debug) log("retransmit " + p.what + " try " + p.tries);
        }
        return true;
    }

    // ------------------------------------------------------------------ registration

    private void beginRegistration(boolean release) {
        if (!release) {
            if (!resolve()) return;
            if (!registered) setPhase(Phase.REGISTERING, cfg.username + "@" + cfg.host);
        }
        reg = new Session(KIND_REG);
        reg.release = release;
        sendRegRequest(reg, null);
    }

    private void sendRegRequest(Session s, String md5) {
        Iax.Ies ies = new Iax.Ies().addString(Iax.IE_USERNAME, cfg.username);
        if (md5 != null) ies.addString(Iax.IE_MD5_RESULT, md5);
        if (!s.release) ies.addShort(Iax.IE_REFRESH, cfg.refreshSeconds);
        if (s.remoteCall == 0) {
            if (s.token != null) ies.add(Iax.IE_CALLTOKEN, s.token);
            else ies.addEmpty(Iax.IE_CALLTOKEN);
        }
        sendFull(s, Iax.FT_IAX, s.release ? Iax.REGREL : Iax.REGREQ, ies.encode(), -1);
    }

    private void onRegFrame(Session s, Iax.FullFrame f) {
        if (f.type != Iax.FT_IAX) { sendAck(s, f); return; }
        Iax.Ies ies = f.ies();
        switch (f.subclass) {
            case Iax.REGAUTH: {
                int methods = ies.getShort(Iax.IE_AUTHMETHODS, 0);
                String challenge = ies.getString(Iax.IE_CHALLENGE);
                if (s.authSent) {
                    regFailed(s, "registration: password refused");
                    return;
                }
                if ((methods & Iax.AUTH_MD5) == 0 || challenge == null) {
                    regFailed(s, "server does not offer MD5 auth");
                    return;
                }
                s.authSent = true;
                sendRegRequest(s, md5Hex(challenge + cfg.password));
                break;
            }
            case Iax.REGACK: {
                sendAck(s, f);
                reg = null;
                if (s.release) {
                    log("unregistered");
                    return;
                }
                int refresh = ies.getShort(Iax.IE_REFRESH, cfg.refreshSeconds);
                if (refresh < 10) refresh = 10;
                nextRegisterAt = now() + refresh * 750L;
                boolean first = !registered;
                registered = true;
                if (first) {
                    log("registered, refresh " + refresh + " s");
                    if (call == null) {
                        setPhase(Phase.REGISTERED, "calling " + cfg.dialString);
                        beginCall();
                    }
                }
                break;
            }
            case Iax.REGREJ: {
                sendAck(s, f);
                String cause = ies.getString(Iax.IE_CAUSE);
                regFailed(s, "registration rejected" + (cause != null ? ": " + cause : ""));
                break;
            }
            case Iax.HANGUP:
            case Iax.REJECT:
                sendAck(s, f);
                regFailed(s, "registration refused");
                break;
            default:
                sendAck(s, f);
        }
    }

    private void regFailed(Session s, String reason) {
        reg = null;
        if (s.release) { log("unregister: " + reason); return; }
        fail(reason);
    }

    // ------------------------------------------------------------------ call

    private void beginCall() {
        call = new Session(KIND_CALL);
        call.state = C_NEW_SENT;
        pttSent = false;
        lastVoiceTs = -20;
        voiceBurstStart = true;
        sendNew(call);
    }

    private void sendNew(Session s) {
        String number = cfg.dialString;
        String context = null;
        int at = number.indexOf('@');
        if (at >= 0) {
            context = number.substring(at + 1);
            number = number.substring(0, at);
        }
        Iax.Ies ies = new Iax.Ies()
                .addShort(Iax.IE_VERSION, Iax.PROTOCOL_VERSION)
                .addString(Iax.IE_CALLED_NUMBER, number);
        if (context != null && context.length() > 0) ies.addString(Iax.IE_CALLED_CONTEXT, context);
        ies.addString(Iax.IE_USERNAME, cfg.username)
                .addInt(Iax.IE_CAPABILITY, Iax.FORMAT_ULAW)
                .addInt(Iax.IE_FORMAT, Iax.FORMAT_ULAW);
        if (s.token != null) ies.add(Iax.IE_CALLTOKEN, s.token);
        else ies.addEmpty(Iax.IE_CALLTOKEN);
        sendFull(s, Iax.FT_IAX, Iax.NEW, ies.encode(), -1);
    }

    private void onCallFrame(Session s, Iax.FullFrame f) {
        switch (f.type) {
            case Iax.FT_VOICE:
                sendAck(s, f);
                if (f.subclass != Iax.FORMAT_ULAW) {
                    if (cfg.debug) log("dropping voice in format " + f.subclass);
                    return;
                }
                if (s.state == C_ACCEPTED) callUp(s, "media");
                if (s.state == C_UP && f.payload.length > 0) listener.onVoice(f.payload, 0, f.payload.length);
                return;
            case Iax.FT_CONTROL:
                sendAck(s, f);
                onControl(s, f.subclass);
                return;
            case Iax.FT_IAX:
                break;
            default:
                // DTMF, text, video, images, HTML, comfort noise: not supported, just acknowledge.
                sendAck(s, f);
                return;
        }
        Iax.Ies ies = f.ies();
        switch (f.subclass) {
            case Iax.AUTHREQ: {
                int methods = ies.getShort(Iax.IE_AUTHMETHODS, 0);
                String challenge = ies.getString(Iax.IE_CHALLENGE);
                if (s.authSent) { fail("call: password refused"); return; }
                if ((methods & Iax.AUTH_MD5) == 0 || challenge == null) {
                    hangupAndFail("server does not offer MD5 auth");
                    return;
                }
                s.authSent = true;
                Iax.Ies rep = new Iax.Ies().addString(Iax.IE_MD5_RESULT, md5Hex(challenge + cfg.password));
                sendFull(s, Iax.FT_IAX, Iax.AUTHREP, rep.encode(), -1);
                break;
            }
            case Iax.ACCEPT: {
                sendAck(s, f);
                int fmt = ies.getInt(Iax.IE_FORMAT, Iax.FORMAT_ULAW);
                if (fmt != Iax.FORMAT_ULAW) {
                    hangupAndFail("server chose codec " + fmt + ", need ulaw");
                    return;
                }
                if (s.state == C_NEW_SENT) {
                    s.state = C_ACCEPTED;
                    setPhase(Phase.REGISTERED, "call accepted, waiting for answer");
                }
                break;
            }
            case Iax.REJECT: {
                sendAck(s, f);
                String cause = ies.getString(Iax.IE_CAUSE);
                call = null;
                fail("call rejected" + (cause != null ? ": " + cause : ""));
                break;
            }
            case Iax.HANGUP: {
                sendAck(s, f);
                String cause = ies.getString(Iax.IE_CAUSE);
                call = null;
                fail("far end hung up" + (cause != null ? ": " + cause : ""));
                break;
            }
            case Iax.PING:
                sendFull(s, Iax.FT_IAX, Iax.PONG, new byte[0], f.timestamp, false);
                break;
            case Iax.LAGRQ:
                sendFull(s, Iax.FT_IAX, Iax.LAGRP, new byte[0], f.timestamp, false);
                break;
            case Iax.TXREQ:
                // Media path transfers are not supported: stay on the server.
                sendFull(s, Iax.FT_IAX, Iax.TXREJ, new byte[0], -1);
                break;
            default:
                sendAck(s, f);
        }
    }

    private void onControl(Session s, int sub) {
        switch (sub) {
            case Iax.CTL_ANSWER:
                callUp(s, "answer");
                break;
            case Iax.CTL_RINGING:
                if (s.state != C_UP) setPhase(Phase.REGISTERED, "ringing " + cfg.dialString);
                break;
            case Iax.CTL_BUSY:
                hangupAndFail("busy");
                break;
            case Iax.CTL_CONGESTION:
                hangupAndFail("congestion");
                break;
            case Iax.CTL_HANGUP:
                hangupAndFail("far end hung up");
                break;
            case Iax.CTL_KEY:
                listener.onRemoteKey(true);
                break;
            case Iax.CTL_UNKEY:
                listener.onRemoteKey(false);
                break;
            default:
                break;
        }
    }

    private void callUp(Session s, String why) {
        if (s.state == C_UP) return;
        s.state = C_UP;
        upSince = now();
        lastPingAt = upSince;
        log("call up (" + why + ")");
        setPhase(Phase.CONNECTED, cfg.dialString);
    }

    private void hangupAndFail(String reason) {
        Session c = call;
        if (c != null) {
            Iax.Ies ies = new Iax.Ies().addString(Iax.IE_CAUSE, reason);
            sendFull(c, Iax.FT_IAX, Iax.HANGUP, ies.encode(), -1);
            call = null;
        }
        fail(reason);
    }

    // ------------------------------------------------------------------ failure / shutdown

    /** Drop everything and retry after a backoff. */
    private void fail(String reason) {
        if (shuttingDown) { log("during shutdown: " + reason); return; }
        Session c = call;
        if (c != null && c.state != C_HANGUP_SENT) {
            // Best-effort hangup; not tracked because the session is being discarded.
            Iax.Ies ies = new Iax.Ies().addString(Iax.IE_CAUSE, "client reset");
            Iax.FullFrame f = frame(c, Iax.FT_IAX, Iax.HANGUP, ies.encode(), -1);
            transmit(f.encode());
        }
        call = null;
        reg = null;
        registered = false;
        pttSent = false;
        failures++;
        int delay = Math.min(BACKOFF_MAX_S, 1 << Math.min(failures, 6));
        retryAt = now() + delay * 1000L;
        waitingRetry = true;
        log("failed: " + reason + "; retry in " + delay + " s");
        setPhase(Phase.ERROR, reason + " (retry " + delay + "s)");
    }

    private void beginShutdown(long now) {
        shuttingDown = true;
        shutdownDeadline = now + SHUTDOWN_MAX_MS;
        if (call != null) {
            Session c = call;
            c.pending.clear();
            if (c.remoteCall != 0) {
                Iax.Ies ies = new Iax.Ies().addString(Iax.IE_CAUSE, "Normal Clearing");
                sendFull(c, Iax.FT_IAX, Iax.HANGUP, ies.encode(), -1);
                c.state = C_HANGUP_SENT;
            } else {
                call = null;
            }
        }
        boolean wasRegistered = registered || reg != null;
        reg = null;
        registered = false;
        if (wasRegistered && server != null) beginRegistration(true);
        setPhase(Phase.OFFLINE, "disconnecting");
    }

    // ------------------------------------------------------------------ packet input

    private void onPacket(byte[] b, int len, InetAddress addr, int port) {
        if (server == null || !addr.equals(server.getAddress()) || port != server.getPort()) {
            if (cfg.debug) log("ignored packet from " + addr + ":" + port);
            return;
        }
        if (len < 4) return;
        if ((b[0] & 0x80) == 0) {
            int src = Iax.miniSrcCall(b);
            if (src == 0) return; // meta frame (trunk/video): unsupported
            Session c = call;
            if (c != null && c.remoteCall == src) {
                c.lastRx = now();
                if (c.state == C_ACCEPTED) callUp(c, "media");
                if (c.state == C_UP && len > 4) {
                    byte[] data = new byte[len - 4];
                    System.arraycopy(b, 4, data, 0, data.length);
                    listener.onVoice(data, 0, data.length);
                }
            }
            return;
        }
        Iax.FullFrame f = Iax.FullFrame.parse(b, len);
        if (f == null) return;
        if (cfg.debug) log("<- " + Iax.describe(f));

        Session s = null;
        if (reg != null && f.dstCall == reg.localCall) s = reg;
        else if (call != null && f.dstCall == call.localCall) s = call;

        if (s == null) {
            onStrayFrame(f);
            return;
        }
        s.lastRx = now();

        if (f.type == Iax.FT_IAX && f.subclass == Iax.CALLTOKEN) {
            onCallToken(s, f);
            return;
        }
        if (s.remoteCall == 0 && f.srcCall != 0) s.remoteCall = f.srcCall;

        ackUpTo(s, f.iseq);

        if (Iax.isUncounted(f.type, f.subclass)) {
            if (f.subclass == Iax.INVAL) {
                if (s == reg) regFailed(s, "server reset registration");
                else if (shuttingDown) call = null;
                else { call = null; fail("server dropped the call"); }
            } else if (f.subclass == Iax.VNAK) {
                for (Pending p : s.pending) p.nextAt = 0;
            }
            return;
        }

        int diff = (f.oseq - s.iseq) & 0xFF;
        if (diff >= 128) {           // already seen: our ACK was probably lost
            sendAck(s, f);
            return;
        }
        s.iseq = (f.oseq + 1) & 0xFF;

        if (shuttingDown) {
            // Only acknowledge; the session is closing.
            if (!(f.type == Iax.FT_IAX && f.subclass == Iax.REGAUTH && s == reg)) {
                sendAck(s, f);
                if (s == reg && f.type == Iax.FT_IAX
                        && (f.subclass == Iax.REGACK || f.subclass == Iax.REGREJ)) reg = null;
                return;
            }
        }
        if (s.kind == KIND_REG) onRegFrame(s, f);
        else onCallFrame(s, f);
    }

    private void onCallToken(Session s, Iax.FullFrame f) {
        byte[] token = f.ies().get(Iax.IE_CALLTOKEN);
        if (token == null || token.length == 0) return;
        if (++s.tokenRounds > 2) {
            if (s == reg) regFailed(s, "call token refused");
            else { call = null; fail("call token refused"); }
            return;
        }
        log(s.name() + ": got call token (" + token.length + " bytes)");
        s.token = token;
        s.resetForToken();
        if (s.kind == KIND_REG) sendRegRequest(s, null);
        else sendNew(s);
    }

    /** Frames for calls we do not track (old sessions, qualify POKEs). */
    private void onStrayFrame(Iax.FullFrame f) {
        if (f.type == Iax.FT_IAX && f.subclass == Iax.POKE) {
            Iax.FullFrame r = new Iax.FullFrame();
            r.srcCall = newCallNumber();
            r.dstCall = f.srcCall;
            r.timestamp = f.timestamp;
            r.oseq = 0;
            r.iseq = 1;
            r.type = Iax.FT_IAX;
            r.subclass = Iax.PONG;
            transmit(r.encode());
            return;
        }
        if (Iax.isUncounted(f.type, f.subclass) || f.srcCall == 0) return;
        Iax.FullFrame a = new Iax.FullFrame();
        a.srcCall = f.dstCall;
        a.dstCall = f.srcCall;
        a.timestamp = f.timestamp;
        a.oseq = f.iseq;
        a.iseq = (f.oseq + 1) & 0xFF;
        a.type = Iax.FT_IAX;
        a.subclass = Iax.ACK;
        transmit(a.encode());
    }

    private void ackUpTo(Session s, int theirIseq) {
        Iterator<Pending> it = s.pending.iterator();
        while (it.hasNext()) {
            Pending p = it.next();
            int d = (theirIseq - p.oseq) & 0xFF;
            if (d >= 1 && d <= 128) it.remove();
        }
    }

    // ------------------------------------------------------------------ output

    private Iax.FullFrame frame(Session s, int type, int sub, byte[] payload, long ts) {
        Iax.FullFrame f = new Iax.FullFrame();
        f.srcCall = s.localCall;
        f.dstCall = s.remoteCall;
        f.timestamp = ts >= 0 ? ts : s.nextTs();
        f.oseq = s.oseq;
        f.iseq = s.iseq;
        f.type = type;
        f.subclass = sub;
        f.payload = payload;
        return f;
    }

    /** Send a counted, reliable full frame and keep it for retransmission until acknowledged. */
    private void sendFull(Session s, int type, int sub, byte[] payload, long ts) {
        sendFull(s, type, sub, payload, ts, true);
    }

    /**
     * Replies such as PONG and LAGRP consume a sequence number but are not tracked: if one is lost the
     * server simply asks again, and a server that never ACKs them must not make us drop the call.
     */
    private void sendFull(Session s, int type, int sub, byte[] payload, long ts, boolean reliable) {
        Iax.FullFrame f = frame(s, type, sub, payload, ts);
        byte[] data = f.encode();
        if (!Iax.isUncounted(type, sub) && !reliable) {
            s.oseq = (s.oseq + 1) & 0xFF;
        } else if (!Iax.isUncounted(type, sub)) {
            Pending p = new Pending();
            p.data = data;
            p.oseq = s.oseq;
            p.nextAt = now() + RETRANSMIT_FIRST_MS;
            p.what = Iax.describe(f);
            s.pending.add(p);
            s.oseq = (s.oseq + 1) & 0xFF;
        }
        if (cfg.debug && type != Iax.FT_VOICE) log("-> " + Iax.describe(f));
        transmit(data);
    }

    private void sendAck(Session s, Iax.FullFrame in) {
        Iax.FullFrame a = frame(s, Iax.FT_IAX, Iax.ACK, new byte[0], in.timestamp);
        transmit(a.encode());
    }

    private void transmit(byte[] data) {
        InetSocketAddress to = server;
        DatagramSocket sock = socket;
        if (to == null || sock == null) return;
        try {
            sock.send(new DatagramPacket(data, data.length, to));
        } catch (IOException e) {
            if (cfg.debug) log("send failed: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------------ helpers

    private boolean resolve() {
        try {
            InetAddress a = InetAddress.getByName(cfg.host.trim());
            server = new InetSocketAddress(a, cfg.port);
            return true;
        } catch (UnknownHostException e) {
            fail("cannot resolve " + cfg.host);
            return false;
        } catch (SecurityException e) {
            fail("no network permission");
            return false;
        }
    }

    private int newCallNumber() {
        int n;
        do {
            n = 1 + rnd.nextInt(0x7FFE);
        } while ((reg != null && reg.localCall == n) || (call != null && call.localCall == n));
        return n;
    }

    private void setPhase(Phase p, String detail) {
        if (detail == null) detail = "";
        if (p == phase && detail.equals(phaseDetail)) return;
        phase = p;
        phaseDetail = detail;
        listener.onPhase(p, detail);
    }

    private void log(String s) { listener.onLog(s); }

    private static long roundUp20(long t) { return ((t + 19) / 20) * 20; }

    private static long now() { return System.nanoTime() / 1000000L; }

    static String md5Hex(String s) {
        try {
            byte[] d = MessageDigest.getInstance("MD5").digest(s.getBytes(Iax.UTF8));
            StringBuilder sb = new StringBuilder(32);
            for (byte x : d) {
                sb.append(Character.forDigit((x >> 4) & 0xF, 16));
                sb.append(Character.forDigit(x & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
