package sk.acecyklo;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Alarm every 3 minutes: if a recording should be running but the process does not have it (the system killed the app), start the app. */
public class Watchdog extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent intent) {
        boolean rec = c.getSharedPreferences("cfg", Context.MODE_PRIVATE).getBoolean("rec", false);
        if (rec && Tracker.get(c).state == Tracker.IDLE) {
            Intent i = new Intent(c, MainActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            i.putExtra("crashed", true);
            c.startActivity(i);
        }
    }
}
