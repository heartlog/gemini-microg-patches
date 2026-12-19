package app.geminipatch.extension;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.media.AudioTrack;
import android.media.MediaPlayer;
import android.media.PlaybackParams;
import android.os.Build;
import android.os.Bundle;
import android.speech.tts.TextToSpeech;
import android.util.Log;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;

/**
 * Runtime playback-speed controller for Gemini's Listen / Read Aloud audio.
 *
 * Keeps weak references to active AudioTrack, MediaPlayer, and TextToSpeech instances
 * so changing speed updates currently playing audio immediately while preserving pitch.
 * At the default 1.0x speed, playback calls run completely unmodified.
 */
public final class GeminiListenSpeed {
    private static final String TAG = "GeminiListenSpeed";
    private static final String PREFS = "gemini_listen_speed_prefs";
    private static final String KEY_SPEED = "speed_f";
    private static final float DEFAULT_SPEED = 1.0f;
    private static final float MIN_SPEED = 0.5f;
    private static final float MAX_SPEED = 3.0f;

    public static final float[] PRESETS = new float[] {
            0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f, 2.5f, 3.0f
    };

    private static final Object LOCK = new Object();
    private static volatile float currentSpeed = DEFAULT_SPEED;
    private static volatile boolean prefsLoaded = false;

    private static final List<WeakReference<AudioTrack>> TRACKS = new ArrayList<WeakReference<AudioTrack>>();
    private static final List<WeakReference<MediaPlayer>> PLAYERS = new ArrayList<WeakReference<MediaPlayer>>();
    private static final List<WeakReference<TextToSpeech>> TTS_ENGINES = new ArrayList<WeakReference<TextToSpeech>>();

    private GeminiListenSpeed() {}

    public static float getSpeed(Context context) {
        ensureLoaded(context);
        return currentSpeed;
    }

    public static float setSpeed(Context context, float speed) {
        float clamped = clampSpeed(speed);
        currentSpeed = clamped;
        prefsLoaded = true;
        if (context != null) {
            try {
                context.getApplicationContext()
                        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                        .edit()
                        .putFloat(KEY_SPEED, clamped)
                        .apply();
            } catch (RuntimeException ignored) {
                // Best-effort preference persistence.
            }
        }
        applyToActiveInstances(clamped);
        Log.i(TAG, "Updated Listen speed=" + formatSpeed(clamped));
        return clamped;
    }

    public static String formatSpeed(float speed) {
        if (Math.abs(speed - Math.round(speed)) < 0.01f) {
            return String.format(Locale.US, "%dx", Integer.valueOf(Math.round(speed)));
        }
        if (Math.abs(speed * 10f - Math.round(speed * 10f)) < 0.05f) {
            return String.format(Locale.US, "%.1fx", Float.valueOf(speed));
        }
        return String.format(Locale.US, "%.2fx", Float.valueOf(speed));
    }

    private static void ensureLoaded(Context context) {
        if (prefsLoaded || context == null) return;
        synchronized (LOCK) {
            if (prefsLoaded) return;
            prefsLoaded = true;
            try {
                SharedPreferences prefs = context.getApplicationContext()
                        .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
                currentSpeed = clampSpeed(prefs.getFloat(KEY_SPEED, DEFAULT_SPEED));
            } catch (RuntimeException ignored) {
                currentSpeed = DEFAULT_SPEED;
            }
        }
    }

    private static float clampSpeed(float speed) {
        if (Float.isNaN(speed) || Float.isInfinite(speed)) return DEFAULT_SPEED;
        if (speed < MIN_SPEED) return MIN_SPEED;
        if (speed > MAX_SPEED) return MAX_SPEED;
        return speed;
    }

    private static boolean isDefault(float speed) {
        return Math.abs(speed - DEFAULT_SPEED) < 0.01f;
    }

    /** Replacement for AudioTrack.play(). */
    public static void onAudioTrackPlay(AudioTrack track) {
        if (track == null) return;
        boolean trackable = shouldControlTrack(track);
        if (trackable) {
            rememberTrack(track);
        }
        track.play();
        float speed = currentSpeed;
        if (trackable && !isDefault(speed)) {
            applySpeedToTrack(track, speed);
        }
    }

    /** Replacement for AudioTrack.setPlaybackParams(PlaybackParams). */
    public static void onAudioTrackSetPlaybackParams(AudioTrack track, PlaybackParams params) {
        if (track == null) return;
        boolean trackable = shouldControlTrack(track);
        if (trackable) {
            rememberTrack(track);
        }
        float speed = currentSpeed;
        if (trackable && !isDefault(speed)) {
            PlaybackParams adjusted = cloneWithSpeed(params, speed);
            try {
                track.setPlaybackParams(adjusted);
                return;
            } catch (RuntimeException ignored) {
                // Fall through to caller's original params if rejected.
            }
        }
        track.setPlaybackParams(params);
    }

    /** Replacement for MediaPlayer.start(). */
    public static void onMediaPlayerStart(MediaPlayer player) {
        if (player == null) return;
        rememberPlayer(player);
        float speed = currentSpeed;
        if (!isDefault(speed)) {
            applySpeedToPlayer(player, speed);
        }
        player.start();
    }

    /** Replacement for MediaPlayer.setPlaybackParams(PlaybackParams). */
    public static void onMediaPlayerSetPlaybackParams(MediaPlayer player, PlaybackParams params) {
        if (player == null) return;
        rememberPlayer(player);
        float speed = currentSpeed;
        if (!isDefault(speed)) {
            PlaybackParams adjusted = cloneWithSpeed(params, speed);
            try {
                player.setPlaybackParams(adjusted);
                return;
            } catch (RuntimeException ignored) {
                // Fall through to caller's original params if rejected.
            }
        }
        player.setPlaybackParams(params);
    }

    /** Replacement for TextToSpeech.speak(CharSequence, int, Bundle, String). */
    public static int onTtsSpeak(
            TextToSpeech tts,
            CharSequence text,
            int queueMode,
            Bundle params,
            String utteranceId
    ) {
        if (tts == null) return TextToSpeech.ERROR;
        rememberTts(tts);
        float speed = currentSpeed;
        if (!isDefault(speed)) {
            try {
                tts.setSpeechRate(speed);
            } catch (RuntimeException ignored) {}
        }
        return tts.speak(text, queueMode, params, utteranceId);
    }

    private static boolean shouldControlTrack(AudioTrack track) {
        try {
            if (track.getState() != AudioTrack.STATE_INITIALIZED) return false;
            int sampleRate = track.getSampleRate();
            int bufferFrames = track.getBufferSizeInFrames();
            // Skip tiny UI click/chime buffers (< 250ms).
            if (sampleRate > 0 && bufferFrames > 0 && bufferFrames < sampleRate / 4) {
                return false;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                AudioAttributes attrs = track.getAudioAttributes();
                if (attrs != null) {
                    int usage = attrs.getUsage();
                    if (usage == AudioAttributes.USAGE_VOICE_COMMUNICATION
                            || usage == AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING
                            || usage == AudioAttributes.USAGE_NOTIFICATION
                            || usage == AudioAttributes.USAGE_NOTIFICATION_EVENT
                            || usage == AudioAttributes.USAGE_NOTIFICATION_RINGTONE
                            || usage == AudioAttributes.USAGE_ALARM) {
                        return false;
                    }
                }
            }
            return true;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private static PlaybackParams cloneWithSpeed(PlaybackParams base, float speed) {
        PlaybackParams p = new PlaybackParams();
        try {
            if (base != null) {
                p.setAudioFallbackMode(base.getAudioFallbackMode());
                p.setPitch(base.getPitch() > 0f ? base.getPitch() : 1.0f);
            } else {
                p.setPitch(1.0f);
            }
        } catch (RuntimeException ignored) {
            p.setPitch(1.0f);
        }
        p.setSpeed(speed);
        return p;
    }

    private static void applySpeedToTrack(AudioTrack track, float speed) {
        try {
            if (track.getState() != AudioTrack.STATE_INITIALIZED) return;
            PlaybackParams existing = null;
            try { existing = track.getPlaybackParams(); } catch (RuntimeException ignored) {}
            track.setPlaybackParams(cloneWithSpeed(existing, speed));
        } catch (Throwable ignored) {
            // Device/track may reject extreme speeds or non-media tracks.
        }
    }

    private static void applySpeedToPlayer(MediaPlayer player, float speed) {
        try {
            PlaybackParams existing = null;
            try { existing = player.getPlaybackParams(); } catch (RuntimeException ignored) {}
            player.setPlaybackParams(cloneWithSpeed(existing, speed));
        } catch (Throwable ignored) {
            // Player state may not yet accept playback params.
        }
    }

    private static void applyToActiveInstances(float speed) {
        List<AudioTrack> activeTracks = new ArrayList<AudioTrack>();
        List<MediaPlayer> activePlayers = new ArrayList<MediaPlayer>();
        List<TextToSpeech> activeTts = new ArrayList<TextToSpeech>();
        synchronized (LOCK) {
            collectAndPrune(TRACKS, activeTracks);
            collectAndPrune(PLAYERS, activePlayers);
            collectAndPrune(TTS_ENGINES, activeTts);
        }
        for (AudioTrack track : activeTracks) {
            try {
                if (track.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) {
                    applySpeedToTrack(track, speed);
                }
            } catch (Throwable ignored) {}
        }
        for (MediaPlayer player : activePlayers) {
            try {
                if (player.isPlaying()) {
                    applySpeedToPlayer(player, speed);
                }
            } catch (Throwable ignored) {}
        }
        for (TextToSpeech tts : activeTts) {
            try {
                tts.setSpeechRate(speed);
            } catch (Throwable ignored) {}
        }
    }

    private static void rememberTrack(AudioTrack track) {
        synchronized (LOCK) {
            addWeakUnique(TRACKS, track);
        }
    }

    private static void rememberPlayer(MediaPlayer player) {
        synchronized (LOCK) {
            addWeakUnique(PLAYERS, player);
        }
    }

    private static void rememberTts(TextToSpeech tts) {
        synchronized (LOCK) {
            addWeakUnique(TTS_ENGINES, tts);
        }
    }

    private static <T> void addWeakUnique(List<WeakReference<T>> list, T target) {
        Iterator<WeakReference<T>> it = list.iterator();
        boolean found = false;
        while (it.hasNext()) {
            T existing = it.next().get();
            if (existing == null) {
                it.remove();
            } else if (existing == target) {
                found = true;
            }
        }
        if (!found) {
            if (list.size() >= 16) list.remove(0);
            list.add(new WeakReference<T>(target));
        }
    }

    private static <T> void collectAndPrune(List<WeakReference<T>> list, List<T> out) {
        Iterator<WeakReference<T>> it = list.iterator();
        while (it.hasNext()) {
            T item = it.next().get();
            if (item == null) {
                it.remove();
            } else {
                out.add(item);
            }
        }
    }
}
