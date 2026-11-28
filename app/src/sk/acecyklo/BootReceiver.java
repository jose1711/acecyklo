package sk.acecyklo;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * After the phone boots: only starts the app process - App.onCreate restores the alarm volume
 * if the alarm left it at maximum (the phone was switched off/ran flat during the siren).
 */
public class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) { }
}
