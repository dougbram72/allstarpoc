package com.doug.panelallstar;

import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.util.Log;

import com.doug.panelallstar.iax.Ulaw;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * 8 kHz mono 16-bit audio. Playback runs while the call is up; capture runs only while PTT is held.
 * Frames are 20 ms (160 samples).
 */
final class AudioEngine {
    interface Sink {
        void onFrame(byte[] ulaw);
        void onAudioError(String msg);
    }

    private static final String TAG = "PanelAllStar";
    static final int RATE = 8000;
    static final int FRAME = 160;
    private static final int PREBUFFER = 3;      // 60 ms of jitter allowance
    private static final int MAX_QUEUE = 25;     // 500 ms; older audio is dropped

    private final Sink sink;
    private final ArrayBlockingQueue<short[]> rxQueue = new ArrayBlockingQueue<short[]>(MAX_QUEUE + 5);

    private AudioTrack track;
    private Thread playThread;
    private volatile boolean rxRunning;

    private AudioRecord recorder;
    private Thread recThread;
    private volatile boolean txRunning;

    AudioEngine(Sink sink) { this.sink = sink; }

    // ----------------------------------------------------------- receive

    synchronized void startRx() {
        if (rxRunning) return;
        int min = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
        int bytes = Math.max(min, RATE * 2 / 5); // >= 200 ms
        try {
            track = new AudioTrack(AudioManager.STREAM_MUSIC, RATE, AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, bytes, AudioTrack.MODE_STREAM);
            if (track.getState() != AudioTrack.STATE_INITIALIZED) throw new IllegalStateException("AudioTrack init");
            track.play();
        } catch (RuntimeException e) {
            Log.e(TAG, "playback", e);
            sink.onAudioError("speaker unavailable");
            if (track != null) track.release();
            track = null;
            return;
        }
        rxQueue.clear();
        rxRunning = true;
        final AudioTrack t = track;
        playThread = new Thread(new Runnable() {
            @Override public void run() { playLoop(t); }
        }, "rx-audio");
        playThread.setPriority(Thread.MAX_PRIORITY);
        playThread.start();
    }

    private void playLoop(AudioTrack t) {
        boolean primed = false;
        while (rxRunning) {
            try {
                if (!primed) {
                    if (rxQueue.size() < PREBUFFER) {
                        Thread.sleep(10);
                        continue;
                    }
                    primed = true;
                }
                short[] f = rxQueue.poll(100, TimeUnit.MILLISECONDS);
                if (f == null) { primed = false; continue; }
                t.write(f, 0, f.length);
            } catch (InterruptedException e) {
                break;
            } catch (RuntimeException e) {
                Log.e(TAG, "play", e);
                break;
            }
        }
    }

    /** Queue received audio. Safe from any thread. */
    void play(byte[] ulaw, int off, int len) {
        if (!rxRunning) return;
        short[] pcm = new short[len];
        Ulaw.decode(ulaw, off, pcm, 0, len);
        while (rxQueue.size() >= MAX_QUEUE) rxQueue.poll();
        rxQueue.offer(pcm);
    }

    void flushRx() { rxQueue.clear(); }

    synchronized void stopRx() {
        rxRunning = false;
        if (playThread != null) {
            playThread.interrupt();
            try { playThread.join(500); } catch (InterruptedException ignored) {}
            playThread = null;
        }
        if (track != null) {
            try { track.stop(); } catch (RuntimeException ignored) {}
            track.release();
            track = null;
        }
        rxQueue.clear();
    }

    // ----------------------------------------------------------- transmit

    synchronized boolean startTx() {
        if (txRunning) return true;
        flushRx();
        if (recorder == null) {
            int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            int bytes = Math.max(min, RATE * 2 / 5) * 2;
            try {
                recorder = new AudioRecord(MediaRecorder.AudioSource.MIC, RATE, AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT, bytes);
                if (recorder.getState() != AudioRecord.STATE_INITIALIZED) throw new IllegalStateException("init");
            } catch (RuntimeException e) {
                Log.e(TAG, "record", e);
                if (recorder != null) recorder.release();
                recorder = null;
                sink.onAudioError("microphone unavailable");
                return false;
            }
        }
        try {
            recorder.startRecording();
        } catch (RuntimeException e) {
            sink.onAudioError("microphone busy");
            return false;
        }
        if (recorder.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
            sink.onAudioError("microphone busy (another app?)");
            return false;
        }
        txRunning = true;
        final AudioRecord r = recorder;
        recThread = new Thread(new Runnable() {
            @Override public void run() { recordLoop(r); }
        }, "tx-audio");
        recThread.setPriority(Thread.MAX_PRIORITY);
        recThread.start();
        return true;
    }

    private void recordLoop(AudioRecord r) {
        short[] pcm = new short[FRAME];
        while (txRunning) {
            int got = 0;
            while (got < FRAME && txRunning) {
                int n = r.read(pcm, got, FRAME - got);
                if (n <= 0) {
                    // stopTx() stops the recorder under us, which ends a blocked read: not an error.
                    if (txRunning) sink.onAudioError("microphone read failed (" + n + ")");
                    txRunning = false;
                    break;
                }
                got += n;
            }
            if (got < FRAME) break;
            byte[] u = new byte[FRAME];
            Ulaw.encode(pcm, 0, u, 0, FRAME);
            sink.onFrame(u);
        }
    }

    synchronized void stopTx() {
        if (!txRunning && recThread == null) return;
        txRunning = false;
        if (recorder != null) {
            try { recorder.stop(); } catch (RuntimeException ignored) {}
        }
        if (recThread != null) {
            try { recThread.join(300); } catch (InterruptedException ignored) {}
            recThread = null;
        }
    }

    synchronized void release() {
        stopTx();
        stopRx();
        if (recorder != null) {
            recorder.release();
            recorder = null;
        }
    }
}
