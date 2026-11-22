package com.voicute.wakeword;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.audiofx.NoiseSuppressor;
import android.util.Log;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Audio capture with ring buffer and RMS computation.
 *
 * Runs on its own thread. Writes captured PCM into a lock-free ring buffer.
 * Inference thread reads from the ring buffer at its own pace.
 */
public class AudioCapture {

    private static final String TAG = "Voicute.Audio";

    public interface Listener {
        void onMicError(String message);
    }

    // Audio params
    static final int SAMPLE_RATE = 16000;

    // Ring buffer: ~3 seconds of 16-bit mono audio
    private final int ringSize = SAMPLE_RATE * 3;
    private final short[] ringBuffer;
    private volatile int ringPos;

    private volatile AudioRecord recorder;
    private volatile NoiseSuppressor noiseSuppressor;
    private volatile Thread captureThread;
    private volatile boolean running;
    private volatile boolean alive;
    private Listener listener;
    private volatile CountDownLatch startSignal;

    // Stats
    private volatile float latestRms;
    private volatile long lastAudioActivityMs;

    public AudioCapture() {
        ringBuffer = new short[ringSize];
    }

    public void setListener(Listener l) { this.listener = l; }

    /** Ring buffer write position (for inference thread to snapshot). */
    public int getRingPos() { return ringPos; }

    /**
     * Read the most recent `samplesNeeded` samples from the ring buffer.
     * Reads BACKWARDS from the current write position — always gets the
     * freshest audio without needing locks or atomics.
     */
    public short[] readChunk(int pos, int samplesNeeded) {
        short[] chunk = new short[samplesNeeded];
        for (int i = 0; i < samplesNeeded; i++) {
            int idx = (pos - samplesNeeded + i + ringSize) % ringSize;
            chunk[i] = ringBuffer[idx];
        }
        return chunk;
    }

    /** RMS of the most recently written chunk. */
    public float getLatestRms() { return latestRms; }

    /** Timestamp of last audio activity (RMS > 200). */
    public long getLastAudioActivityMs() { return lastAudioActivityMs; }

    /** Whether capture thread is alive and recording. */
    public boolean isAlive() { return alive; }

    /** Start capture and wait until AudioRecord is actually recording. */
    public synchronized boolean start() {
        Thread previous = captureThread;
        if (previous != null && previous.isAlive()) {
            Log.w(TAG, "Start rejected: previous capture thread is still stopping");
            return false;
        }
        running = true;
        alive = false;
        ringPos = 0;
        CountDownLatch signal = new CountDownLatch(1);
        startSignal = signal;
        captureThread = new Thread(this::captureLoop, "AudioCapture");
        captureThread.start();
        try {
            if (!signal.await(2500, TimeUnit.MILLISECONDS) || !alive) {
                if (listener != null) listener.onMicError("Microphone did not become ready");
                stop();
                return false;
            }
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            stop();
            return false;
        } finally {
            if (startSignal == signal) startSignal = null;
        }
    }

    private void signalStart() {
        CountDownLatch signal = startSignal;
        if (signal != null) signal.countDown();
    }

    /**
     * Stop capture and wait for the capture thread to release its own resources.
     * Calling AudioRecord.stop() here unblocks a pending read; release() remains
     * owned by the capture thread so it can never race an active read().
     */
    public synchronized boolean stop() {
        running = false;
        alive = false;
        signalStart();

        AudioRecord activeRecorder = recorder;
        if (activeRecorder != null) {
            try { activeRecorder.stop(); } catch (Exception ignored) {}
        }

        Thread thread = captureThread;
        if (thread != null && thread != Thread.currentThread()) {
            thread.interrupt();
            try {
                thread.join(2500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (thread.isAlive()) {
                Log.e(TAG, "Capture thread did not stop within 2500ms; refusing overlapping restart");
                return false;
            }
        }
        return true;
    }

    /** Stop the previous session completely before opening a fresh microphone. */
    public synchronized void restart() {
        if (!stop()) return;
        Thread previous = captureThread;
        if (previous != null && previous.isAlive()) {
            Log.e(TAG, "Restart aborted: previous capture thread is still alive");
            return;
        }
        start();
    }

    /** Called only by the capture thread after its read loop has exited. */
    private void releaseRecorder(AudioRecord activeRecorder, NoiseSuppressor activeSuppressor) {
        if (activeSuppressor != null) {
            try { activeSuppressor.setEnabled(false); } catch (Exception ignored) {}
            try { activeSuppressor.release(); } catch (Exception ignored) {}
        }
        if (activeRecorder != null) {
            try { activeRecorder.stop(); } catch (Exception ignored) {}
            try { activeRecorder.release(); } catch (Exception ignored) {}
        }
        if (noiseSuppressor == activeSuppressor) noiseSuppressor = null;
        if (recorder == activeRecorder) recorder = null;
    }

    // --- Capture loop ---

    private void captureLoop() {
        AudioRecord activeRecorder = null;
        NoiseSuppressor activeSuppressor = null;
        try {
            alive = false;
            int bufferSize = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT);
            bufferSize = Math.max(bufferSize, WakeWordEngine.MEL_HOP_SAMPLES * 16);

            activeRecorder = new AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSize);
            recorder = activeRecorder;

            if (activeRecorder.getState() != AudioRecord.STATE_INITIALIZED) {
                if (listener != null) listener.onMicError("麦克风初始化失败");
                running = false;
                signalStart();
                return;
            }

            if (NoiseSuppressor.isAvailable()) {
                activeSuppressor = NoiseSuppressor.create(activeRecorder.getAudioSessionId());
                noiseSuppressor = activeSuppressor;
                if (activeSuppressor != null) activeSuppressor.setEnabled(true);
            }

            activeRecorder.startRecording();
            if (activeRecorder.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                throw new IllegalStateException("AudioRecord did not enter RECORDSTATE_RECORDING");
            }
            alive = true;
            signalStart();

            short[] readChunk = new short[WakeWordEngine.MEL_HOP_SAMPLES * 8];
            long lastCaptureLog = 0;
            int zeroReadCount = 0;

            while (running && !Thread.currentThread().isInterrupted()) {
                int read = activeRecorder.read(readChunk, 0, readChunk.length);
                if (!running || Thread.currentThread().isInterrupted()) break;
                if (read <= 0) {
                    zeroReadCount++;
                    if (zeroReadCount > 10) {
                        if (listener != null) listener.onMicError("AudioRecord returned repeated empty reads");
                        running = false;
                        break;
                    }
                    continue;
                }
                zeroReadCount = 0;

                for (int i = 0; i < read; i++) {
                    ringBuffer[ringPos] = readChunk[i];
                    ringPos = (ringPos + 1) % ringSize;
                }

                float rms = rmsOf(readChunk, read);
                latestRms = rms;
                if (rms > 200) lastAudioActivityMs = System.currentTimeMillis();

                long now = System.currentTimeMillis();
                if (now - lastCaptureLog > 5000) {
                    lastCaptureLog = now;
                    Log.d(TAG, "Capture alive | ringPos=" + ringPos
                            + " rms=" + String.format(java.util.Locale.US, "%.1f", rms));
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "Capture thread crashed", e);
            running = false;
            signalStart();
            if (listener != null) listener.onMicError("Microphone startup/capture failed: " + e.getMessage());
        } finally {
            alive = false;
            running = false;
            releaseRecorder(activeRecorder, activeSuppressor);
            if (captureThread == Thread.currentThread()) captureThread = null;
            signalStart();
        }
    }

    private float rmsOf(short[] buf, int len) {
        double sum = 0;
        for (int i = 0; i < len; i++) sum += (double) buf[i] * buf[i];
        return (float) Math.sqrt(sum / len);
    }

    /** Save last N samples from ring buffer as a WAV file (for false-trigger analysis). */
    public void saveWav(int pos, int samples, String filePath) {
        short[] pcm = readChunk(pos, samples);
        try {
            java.io.DataOutputStream dos = new java.io.DataOutputStream(
                    new java.io.FileOutputStream(filePath));
            int dataLen = pcm.length * 2;
            // WAV header
            dos.writeBytes("RIFF");
            dos.writeInt(Integer.reverseBytes(36 + dataLen));
            dos.writeBytes("WAVE");
            dos.writeBytes("fmt ");
            dos.writeInt(Integer.reverseBytes(16));
            dos.writeShort(Short.reverseBytes((short) 1));      // PCM
            dos.writeShort(Short.reverseBytes((short) 1));      // mono
            dos.writeInt(Integer.reverseBytes(SAMPLE_RATE));
            dos.writeInt(Integer.reverseBytes(SAMPLE_RATE * 2)); // byte rate
            dos.writeShort(Short.reverseBytes((short) 2));      // block align
            dos.writeShort(Short.reverseBytes((short) 16));     // bits/sample
            dos.writeBytes("data");
            dos.writeInt(Integer.reverseBytes(dataLen));
            // PCM data
            for (short s : pcm) dos.writeShort(Short.reverseBytes(s));
            dos.close();
        } catch (java.io.IOException e) {
            Log.e(TAG, "saveWav failed: " + e.getMessage());
        }
    }
}
