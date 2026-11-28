package sk.acecyklo;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.os.IBinder;

/** Foreground service so that Android does not stop the recording while the screen is off. */
public class TrackService extends Service {

    @Override
    public IBinder onBind(Intent i) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (Tracker.get(this).state == Tracker.IDLE) {
            stopSelf();
            return START_NOT_STICKY;
        }
        Notification n = new Notification(R.drawable.icon, App.s(R.string.ride_recording), System.currentTimeMillis());
        PendingIntent pi = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), 0);
        n.setLatestEventInfo(this, "AceCyklo", App.s(R.string.ride_recording), pi);
        n.flags |= Notification.FLAG_ONGOING_EVENT | Notification.FLAG_NO_CLEAR;
        startForeground(1, n);
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        stopForeground(true);
        super.onDestroy();
    }
}
