package com.stastyle.gptwatchbridge;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.util.Log;

/**
 * A minimal voice session owned by the privileged process: MODE_IN_COMMUNICATION plus a silent
 * VOICE_COMMUNICATION playback track, optionally a VOICE_COMMUNICATION recorder. Used to test
 * (and, if confirmed, to work around) the observation that HFP audio to the watch holds only while
 * some process is in a voice session. Everything here is best effort: a failure is reported in the
 * returned summary, never thrown.
 */
final class VoiceSession {

    private static final String TAG = BridgeService.TAG;
    private static final int RATE = 16000;

    private final Context ctx;
    private AudioManager audio;
    private int previousMode = AudioManager.MODE_NORMAL;
    private boolean modeSet;
    private AudioTrack track;
    private AudioRecord record;
    private Thread feeder;
    private volatile boolean running;

    VoiceSession(Context ctx) {
        this.ctx = ctx;
    }

    /** Starts the session; returns a short summary like "mode:ok,track:ok,record:denied". */
    synchronized String begin(int level) {
        if (running) return "already";
        StringBuilder sb = new StringBuilder();
        running = true;
        try {
            audio = ctx.getSystemService(AudioManager.class);
            if (audio == null) return "no_audio_manager";
            previousMode = audio.getMode();
            audio.setMode(AudioManager.MODE_IN_COMMUNICATION);
            modeSet = audio.getMode() == AudioManager.MODE_IN_COMMUNICATION;
            sb.append("mode:").append(modeSet ? "ok" : "refused(" + audio.getMode() + ")");
        } catch (Throwable t) {
            sb.append("mode:").append(t.getClass().getSimpleName());
        }
        try {
            int min = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
            track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .setAudioFormat(new AudioFormat.Builder().setSampleRate(RATE)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setBufferSizeInBytes(Math.max(min, RATE))
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();
            track.play();
            final byte[] silence = new byte[RATE / 10 * 2]; // 100 ms
            feeder = new Thread(() -> {
                while (running) {
                    try {
                        track.write(silence, 0, silence.length);
                    } catch (Throwable t) {
                        break;
                    }
                }
            }, "gwb-voice-feed");
            feeder.setDaemon(true);
            feeder.start();
            sb.append(",track:ok");
        } catch (Throwable t) {
            sb.append(",track:").append(t.getClass().getSimpleName());
            Log.w(TAG, "voice track failed: " + t);
        }
        if (level >= BridgeRequest.COMM_MODE_TRACK_AND_RECORD) {
            try {
                int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
                record = new AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, RATE,
                        AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(min, RATE));
                if (record.getState() != AudioRecord.STATE_INITIALIZED) throw new IllegalStateException("uninitialized");
                record.startRecording();
                final byte[] buf = new byte[RATE / 10 * 2];
                Thread drain = new Thread(() -> {
                    while (running) {
                        try {
                            if (record.read(buf, 0, buf.length) < 0) break;
                        } catch (Throwable t) {
                            break;
                        }
                    }
                }, "gwb-voice-drain");
                drain.setDaemon(true);
                drain.start();
                sb.append(",record:").append(record.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING ? "ok" : "not_recording");
            } catch (Throwable t) {
                sb.append(",record:").append(t.getClass().getSimpleName());
                Log.w(TAG, "voice record failed: " + t);
            }
        }
        Log.i(TAG, "voice session begun: " + sb);
        return sb.toString();
    }

    synchronized void end() {
        if (!running) return;
        running = false;
        try {
            if (record != null) {
                record.stop();
                record.release();
            }
        } catch (Throwable ignore) {
        }
        record = null;
        try {
            if (track != null) {
                track.pause();
                track.flush();
                track.release();
            }
        } catch (Throwable ignore) {
        }
        track = null;
        feeder = null;
        try {
            if (modeSet && audio != null) audio.setMode(previousMode);
        } catch (Throwable t) {
            Log.w(TAG, "restore audio mode failed: " + t);
        }
        modeSet = false;
        Log.i(TAG, "voice session ended");
    }
}
