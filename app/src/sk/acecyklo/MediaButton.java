package sk.acecyklo;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.view.KeyEvent;

/**
 * The headset button: a press starts / stops a voice note (also with the display off).
 * Only while AceCyklo is in use (on screen or recording) - otherwise the button stays with the music player.
 */
public class MediaButton extends BroadcastReceiver {
    private static long last;

    @Override
    public void onReceive(Context c, Intent i) {
        if (!Intent.ACTION_MEDIA_BUTTON.equals(i.getAction())) return;
        KeyEvent e = i.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
        if (e == null) return;
        int k = e.getKeyCode();
        if (k != KeyEvent.KEYCODE_HEADSETHOOK && k != KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) return;
        Tracker t = Tracker.peek();
        if (t == null || !t.inUse()) return;
        if (isOrderedBroadcast()) abortBroadcast();
        if (e.getAction() != KeyEvent.ACTION_DOWN || e.getRepeatCount() != 0) return;
        long now = System.currentTimeMillis();
        if (now - last < 700) return;          // the button bounces / down comes twice (window + AudioService)
        last = now;
        t.toggleNoteByButton();
    }
}
