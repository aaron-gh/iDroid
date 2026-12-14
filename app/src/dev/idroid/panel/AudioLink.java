// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTimestamp;
import android.media.AudioTrack;
import android.os.Build;
import android.util.Log;

import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * The client end of ikernel's audio link (kernel/hostlink.h): what the phone's speaker
 * plays, played on this device. The link is up once the phone's audio server is, and sends
 * samples only while something plays there. Reconnects for as long as it runs.
 *
 * The AudioTrack is stopped while silent so AudioFlinger does not starve
 * and accumulate idle underruns, uses low-latency mode with a compact jitter buffer, and
 * publishes its live output latency so HapticLink can align concurrent haptics with the
 * acoustic output.
 */
final class AudioLink {
    private static final String TAG = "iDroidAudio";
    private static final int FORMAT = 0x55414449;  // 'IDAU'
    /** Silence after the last received PCM chunk before stopping the track to avoid underruns. */
    private static final int IDLE_MS = 50;
    /** Target jitter cushion ahead of the playback head: absorbs a 21.3 ms guest IO cycle. */
    private static final int TARGET_MS = 25;
    /** Requested track capacity, subject to Android's minimum. */
    private static final int BUFFER_MS = 60;
    /**
     * Discard oldest queued stream frames if total lag exceeds this threshold. Each underrun
     * re-primes TARGET_MS of silence that nothing takes back, so the queue climbs to this bound
     * and stays there: every sound, VoiceOver's included, is that much later.
     */
    private static final int MAX_LAG_MS = 60;
    /** Upper bound on reported audio-to-haptic sync delay. */
    private static final int MAX_SYNC_MS = 250;
    /** Conservative initial HAL output latency estimate until AudioTrack.getTimestamp locks in. */
    private static final int DEFAULT_HAL_MS = 25;

    private volatile boolean running = true;
    private boolean started;
    private int port = PanelLink.PORT + 1;
    private volatile Socket socket;
    private Thread thread;
    private volatile int latencyMs;
    /** Plays as accessibility audio (ScreenReader.ACCESSIBILITY_AUDIO) instead of media. */
    private final boolean accessibility;
    /**
     * How long the track keeps running on silence after a sound, so that the next one starts
     * without the track's start-up delay (VoiceOver speaks in short bursts). 0: it stops once
     * the sound has played.
     */
    private final long keepAliveMs;
    /** `adb shell setprop log.tag.iDroidLatency DEBUG`: when each sound's first samples arrive. */
    static final String LATENCY_TAG = "iDroidLatency";

    AudioLink() {
        this(false, 0);
    }

    AudioLink(boolean accessibility, long keepAliveMs) {
        this.accessibility = accessibility;
        this.keepAliveMs = keepAliveMs;
    }

    /**
     * Current end-to-end speaker output latency in milliseconds while audio is actively playing,
     * or 0 while silent. Used by HapticLink to keep concurrent haptics aligned with sound.
     */
    int outputLatencyMs() {
        return latencyMs;
    }

    synchronized void start(int port) {
        if (!running || started || port <= 0) return;
        this.port = port;
        started = true;
        thread = new Thread(this::run, "audio-link");
        thread.start();
    }

    void stop() {
        Socket s;
        Thread t;
        synchronized (this) {
            running = false;
            s = socket;
            t = thread;
        }
        latencyMs = 0;
        if (s != null) {
            try { s.close(); } catch (IOException ignored) { }
        }
        if (t != null) t.interrupt();
    }

    private void run() {
        byte[] header = new byte[16];
        AudioTimestamp ts = new AudioTimestamp();
        while (running) {
            AudioTrack track = null;
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress("127.0.0.1", port), 1000);  // the port after the panel's
                s.setTcpNoDelay(true);
                synchronized (this) {
                    if (!running) break;
                    socket = s;
                }
                DataInputStream in = new DataInputStream(s.getInputStream());
                in.readFully(header);
                ByteBuffer h = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
                int magic = h.getInt(), rate = h.getInt(), channels = h.getInt(), bits = h.getInt();
                if (magic != FORMAT || bits != 16 || channels < 1 || channels > 2 || rate < 8000 || rate > 192000)
                    throw new IOException("unexpected format");
                int frame = channels * 2;
                int mask = channels == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;
                int minBytes = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT);
                if (minBytes <= 0) throw new IOException("AudioTrack.getMinBufferSize: " + minBytes);
                int bufBytes = Math.max(minBytes, rate * BUFFER_MS / 1000 * frame);
                bufBytes += (frame - bufBytes % frame) % frame;
                track = new AudioTrack.Builder()
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(accessibility ? AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY
                                        : AudioAttributes.USAGE_MEDIA)
                                .setContentType(accessibility ? AudioAttributes.CONTENT_TYPE_SPEECH
                                        : AudioAttributes.CONTENT_TYPE_MUSIC).build())
                        .setAudioFormat(new AudioFormat.Builder()
                                .setSampleRate(rate).setChannelMask(mask)
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                        .setBufferSizeInBytes(bufBytes)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                        .build();
                int bufFrames = Math.max(1, track.getBufferSizeInFrames());
                int target = Math.min(rate * TARGET_MS / 1000, Math.max(1, bufFrames / 2));
                // Start as soon as the cushion is queued. A short alert may never fill the
                // whole track, which is the default start threshold on streaming tracks.
                if (Build.VERSION.SDK_INT >= 31) track.setStartThresholdInFrames(target);
                int maxLagBytes = Math.max(bufBytes, rate * MAX_LAG_MS / 1000 * frame);
                int keepBytes = (target + rate * 15 / 1000) * frame;
                byte[] buf = new byte[Math.max(frame, rate / 100 * frame)];  // up to 10 ms per read
                byte[] cushion = new byte[target * frame];
                int carry = 0;
                float level = 0;
                long written = 0;
                long played = 0;
                int lastHead = 0;
                int playing = rate;
                boolean rateAdjustable = true;
                boolean trackActive = false;
                long drainDeadline = 0;
                long idleSince = 0;  // keeping the track running on silence since then, or 0
                long quietSince = 1;  // the stream has been silent since then (latency log), or 0
                boolean logLatency = Log.isLoggable(LATENCY_TAG, Log.DEBUG);
                int halLatencyMs = DEFAULT_HAL_MS;
                while (running) {
                    if (trackActive && carry == 0) {
                        int avail = in.available();
                        int head = track.getPlaybackHeadPosition();
                        int delta = head - lastHead;
                        if (delta > 0) {
                            played += delta;
                            lastHead = head;
                        }
                        long aheadFrames = written - played;
                        long totalLagBytes = Math.max(0L, aheadFrames) * frame + avail;
                        if (totalLagBytes > maxLagBytes && avail >= frame) {
                            long skip = Math.min(avail, totalLagBytes - keepBytes);
                            skip -= skip % frame;
                            while (skip > 0) {
                                int drop = (int) Math.min(skip, buf.length);
                                in.readFully(buf, 0, drop);
                                skip -= drop;
                            }
                        }
                    }
                    int n;
                    try {
                        n = in.read(buf, carry, buf.length - carry);
                    } catch (SocketTimeoutException e) {
                        if (trackActive) {
                            // Older releases wait for a full buffer before starting. Finish
                            // priming short clips with silence so their first frames play.
                            if (Build.VERSION.SDK_INT < 31 && written < bufFrames) {
                                while (written < bufFrames) {
                                    int pad = (int) Math.min(target, bufFrames - written);
                                    writeFully(track, cushion, pad * frame);
                                    written += pad;
                                }
                            }
                            // Keep the track running until the tail has played. A new burst
                            // during this wait appends to the same stream. Bound the wait
                            // in case a route change stalls the playback head.
                            long now = android.os.SystemClock.uptimeMillis();
                            if (drainDeadline == 0) drainDeadline = now + MAX_SYNC_MS;
                            int delta = track.getPlaybackHeadPosition() - lastHead;
                            long remaining = written - played - Math.max(0, delta);
                            if (remaining > 0 && now < drainDeadline) {
                                int waitMs = (int) Math.min(IDLE_MS, (remaining * 1000 + rate - 1) / rate);
                                s.setSoTimeout(Math.max(1, waitMs));
                                continue;
                            }
                            if (keepAliveMs > 0) {
                                if (idleSince == 0) idleSince = now;
                                if (now - idleSince < keepAliveMs) {
                                    // Silence up to the cushion, so that a new sound queues behind
                                    // at most `target` frames of it.
                                    int head = track.getPlaybackHeadPosition();
                                    if (head - lastHead > 0) {
                                        played += head - lastHead;
                                        lastHead = head;
                                    }
                                    long queued = written - played;
                                    if (queued < target) {
                                        int pad = (int) (target - Math.max(0, queued));
                                        writeFully(track, cushion, pad * frame);
                                        written += pad;
                                    }
                                    latencyMs = 0;
                                    s.setSoTimeout(Math.max(1, TARGET_MS / 2));
                                    continue;
                                }
                            }
                            idleSince = 0;
                            track.stop();
                            if (rateAdjustable && playing != rate) {
                                track.setPlaybackRate(rate);
                                playing = rate;
                            }
                            trackActive = false;
                            latencyMs = 0;
                            written = 0;
                            played = 0;
                            s.setSoTimeout(0);
                        }
                        continue;
                    }
                    if (n < 0) break;
                    if (logLatency) {
                        long now = android.os.SystemClock.uptimeMillis();
                        if (!trackActive || idleSince != 0)
                            Log.d(LATENCY_TAG, "audio " + now + (trackActive ? " running" : " start"));
                        // Sound after at least 150 ms of silence: where a sound starts in the stream.
                        boolean loud = false;
                        for (int i = 0; i + 1 < carry + n && !loud; i += 2) {
                            int v = (short) ((buf[i] & 0xff) | (buf[i + 1] << 8));
                            loud = v > 300 || v < -300;
                        }
                        if (loud && quietSince != 0 && now - quietSince >= 150) {
                            Log.d(LATENCY_TAG, "sound " + now + " queued " + Math.max(0, written - played) * 1000 / rate + " ms");
                        }
                        if (loud) quietSince = 0;
                        else if (quietSince == 0) quietSince = now;
                    }
                    idleSince = 0;
                    if (drainDeadline != 0) {
                        drainDeadline = 0;
                        if (trackActive) s.setSoTimeout(IDLE_MS);
                    }
                    int total = carry + n;
                    int usable = total - (total % frame);
                    int rem = total - usable;
                    if (usable == 0) {
                        carry = rem;
                        continue;
                    }
                    if (!trackActive) {
                        lastHead = track.getPlaybackHeadPosition();
                        written = 0;
                        played = 0;
                        // Prime <= half the track buffer before play() so start never blocks
                        // and AudioFlinger sees data on its first mixer cycle (zero startup underrun).
                        int cw = writeFully(track, cushion, cushion.length);
                        written += cw / frame;
                        latencyMs = clampSyncMs(halLatencyMs + target * 1000 / rate);
                        track.play();
                        trackActive = true;
                        int w = writeFully(track, buf, usable);
                        written += w / frame;
                        level = target;
                        latencyMs = clampSyncMs(halLatencyMs + (int) (written * 1000L / rate));
                        s.setSoTimeout(IDLE_MS);
                    } else {
                        int head = track.getPlaybackHeadPosition();
                        int delta = head - lastHead;
                        if (delta > 0) {
                            played += delta;
                            lastHead = head;
                        }
                        long ahead = written - played;
                        if (ahead <= 0) {
                            // Underrun after a host stall: re-prime a short jitter cushion.
                            int cw = writeFully(track, cushion, cushion.length);
                            written += cw / frame;
                            ahead = cw / frame;
                            level = target;
                        }
                        // Clock drift compensation when AudioTrack allows playback-rate adjustment.
                        // FastMixer tracks run at fixed native rate and reject setPlaybackRate().
                        if (rateAdjustable) {
                            level += (ahead - level) / 50f;
                            float off = Math.max(-1f, Math.min(1f, (level - target) / target));
                            int now = rate + Math.round(off * 10) * rate / 2000;
                            if (now != playing) {
                                if (track.setPlaybackRate(now) == AudioTrack.SUCCESS) {
                                    playing = now;
                                } else {
                                    rateAdjustable = false;
                                    playing = rate;
                                }
                            }
                        }
                        int w = writeFully(track, buf, usable);
                        written += w / frame;
                        long queuedFrames = Math.max(0L, written - played);
                        int queuedMs = (int) (queuedFrames * 1000L / rate);
                        int measured = measureLatencyMs(track, ts, written, rate, queuedMs);
                        if (measured >= 0) {
                            halLatencyMs = Math.max(0, Math.min(MAX_SYNC_MS, measured - queuedMs));
                            latencyMs = clampSyncMs(measured);
                        } else {
                            latencyMs = clampSyncMs(halLatencyMs + queuedMs);
                        }
                    }
                    if (rem > 0) System.arraycopy(buf, usable, buf, 0, rem);
                    carry = rem;
                }
            } catch (IOException | RuntimeException e) {
                if (running) Log.d(TAG, "audio link reconnect", e);
            } finally {
                latencyMs = 0;
                synchronized (this) {
                    socket = null;
                }
                if (track != null) track.release();
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private static int writeFully(AudioTrack track, byte[] samples, int length) throws IOException {
        int offset = 0;
        while (offset < length) {
            int n = track.write(samples, offset, length - offset);
            if (n <= 0) throw new IOException("AudioTrack write: " + n);
            offset += n;
        }
        return offset;
    }

    /**
     * Computes how long until the frame at `written` leaves the speaker, using AudioTrack's
     * presentation timestamp. Returns -1 when no valid timestamp is available yet.
     */
    private static int measureLatencyMs(AudioTrack track, AudioTimestamp ts, long written, int rate, int queuedMs) {
        if (!track.getTimestamp(ts)) return -1;
        if (ts.framePosition < 0 || ts.framePosition > written) return -1;
        long nowNs = System.nanoTime();
        long presentNs = ts.nanoTime + (written - ts.framePosition) * 1_000_000_000L / rate;
        long delayMs = (presentNs - nowNs) / 1_000_000L;
        if (delayMs < queuedMs - 20 || delayMs > MAX_SYNC_MS * 2L) return -1;
        return (int) Math.max(0L, delayMs);
    }

    private static int clampSyncMs(int ms) {
        return Math.max(0, Math.min(MAX_SYNC_MS, ms));
    }
}
