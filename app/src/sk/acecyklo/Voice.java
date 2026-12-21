package sk.acecyklo;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.media.AudioManager;
import android.media.MediaPlayer;

import java.io.File;
import java.util.LinkedList;

/**
 * Spoken prompts: pre-rendered sounds (old phones have no usable TTS).
 * Queue items are either a File (route cues) or an Integer (R.raw.* generic prompts).
 * Plays at the alarm volume, like the beeps.
 */
final class Voice implements MediaPlayer.OnCompletionListener, MediaPlayer.OnErrorListener {
    private final Context ctx;
    private final LinkedList<Object> q = new LinkedList<Object>();
    private MediaPlayer mp;
    boolean enabled = true;
    /** Quiet alerts (public transport / text only): navigation prompts are dropped. */
    boolean muted;

    Voice(Context c) { ctx = c; }

    /** Adds to the queue (skips null items). */
    void say(Object... items) {
        if (!enabled || muted) return;
        for (Object o : items) {
            if (o == null) continue;
            if (o instanceof File && !((File) o).exists()) continue;
            q.add(o);
        }
        if (mp == null) next();
    }

    /** Drops the queue and says this right away (more important prompts). */
    void sayNow(Object... items) {
        q.clear();
        stop();
        say(items);
    }

    private void stop() {
        if (mp != null) {
            try { mp.stop(); } catch (Exception e) { /* ignore */ }
            mp.release();
            mp = null;
        }
    }

    private void next() {
        stop();
        while (!q.isEmpty()) {
            Object o = q.removeFirst();
            MediaPlayer p = new MediaPlayer();
            try {
                p.setAudioStreamType(AudioManager.STREAM_ALARM);
                if (o instanceof File) {
                    p.setDataSource(((File) o).getPath());
                } else {
                    AssetFileDescriptor afd = ctx.getResources().openRawResourceFd((Integer) o);
                    p.setDataSource(afd.getFileDescriptor(), afd.getStartOffset(), afd.getLength());
                    afd.close();
                }
                p.setOnCompletionListener(this);
                p.setOnErrorListener(this);
                p.prepare();
                p.start();
                mp = p;
                return;
            } catch (Exception e) {
                p.release();
            }
        }
    }

    @Override public void onCompletion(MediaPlayer p) { next(); }

    @Override public boolean onError(MediaPlayer p, int what, int extra) { next(); return true; }
}
