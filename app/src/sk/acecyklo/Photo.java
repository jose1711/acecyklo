package sk.acecyklo;

import android.hardware.Camera;
import android.location.Location;
import android.os.Handler;
import android.view.SurfaceHolder;
import android.view.SurfaceView;

import java.io.File;
import java.io.FileOutputStream;
import java.util.List;

/**
 * Photos without the camera app (holding the Note button) with a preview: open() starts the preview
 * in a SurfaceView (the app enlarges it over the map), shoot() focuses and takes the photo, the preview
 * keeps running for the next photo, close() releases the camera. The SurfaceView is in the window only
 * during the preview (otherwise it would keep the window at 8888).
 * The position is written to EXIF (setGps*), the photo is saved as JPG.
 */
final class Photo implements SurfaceHolder.Callback {
    interface Done { void done(File f, String err); }
    interface Opened { void opened(String err); }

    private static final int MAX_PIXELS = 3200000;     // ~3 Mpx is enough, smaller files and faster
    private static final long TIMEOUT_MS = 10000;

    final SurfaceView view;
    private boolean ready, busy, wantOpen;
    private Camera cam;
    private final Handler h = new Handler();
    private Done cb;
    private Opened openCb;
    private File out;
    private boolean af;
    /** the camera has a flash (FLASH_MODE_ON or at least the flash-mode parameter) */
    boolean hasFlash;
    /** aspect ratio of the preview (height / width with the phone upright), for the SurfaceView size */
    float aspect = 4f / 3f;

    @SuppressWarnings("deprecation")
    Photo(android.content.Context c) {
        view = new SurfaceView(c);
        view.getHolder().addCallback(this);
        view.getHolder().setType(SurfaceHolder.SURFACE_TYPE_PUSH_BUFFERS);   // required on 2.3
    }

    @Override public void surfaceCreated(SurfaceHolder holder) { ready = true; }

    @Override public void surfaceChanged(SurfaceHolder holder, int f, int w, int hh) {
        // preview only on the enlarged surface (change from 1x1)
        if (wantOpen && w > 1 && hh > 1) { wantOpen = false; startPreview(); }
    }

    @Override public void surfaceDestroyed(SurfaceHolder holder) {
        ready = false;
        if (busy) fail(App.s(R.string.photo_interrupted));
        close();
    }

    boolean busy() { return busy; }
    boolean isOpen() { return cam != null || wantOpen; }

    /** Opens the camera and prepares the preview; it starts when the app enlarges the view (surfaceChanged). */
    void open(Opened done) {
        if (isOpen()) return;
        openCb = done;
        try {
            cam = Camera.open();
            if (cam == null) throw new RuntimeException(App.s(R.string.camera_unavailable));
            Camera.Parameters p = cam.getParameters();
            Camera.Size best = null;
            for (Camera.Size s : p.getSupportedPictureSizes()) {
                int px = s.width * s.height;
                if (px <= MAX_PIXELS && (best == null || px > best.width * best.height)) best = s;
            }
            if (best != null) p.setPictureSize(best.width, best.height);
            // preview with the same ratio as the photo, at most ~800x480 (the Ace has a 480x320 display)
            Camera.Size pv = null;
            double want = best != null ? (double) best.width / best.height : 4.0 / 3;
            for (Camera.Size s : p.getSupportedPreviewSizes()) {
                if (s.width > 800) continue;
                double d = Math.abs((double) s.width / s.height - want);
                if (pv == null || d < Math.abs((double) pv.width / pv.height - want) - 0.01
                        || Math.abs(d - Math.abs((double) pv.width / pv.height - want)) <= 0.01 && s.width > pv.width) pv = s;
            }
            if (pv != null) { p.setPreviewSize(pv.width, pv.height); aspect = (float) pv.width / pv.height; }
            p.setJpegQuality(88);
            p.setRotation(rotation());
            // the Galaxy Ace reports flash-mode-values=off, although it has an LED flash and accepts "on" - the parameter existing is enough
            List<String> fl = p.getSupportedFlashModes();
            hasFlash = fl != null && fl.contains(Camera.Parameters.FLASH_MODE_ON) || p.get("flash-mode") != null;
            if (hasFlash) p.set("flash-mode", Camera.Parameters.FLASH_MODE_OFF);
            List<String> fm = p.getSupportedFocusModes();
            af = fm != null && fm.contains(Camera.Parameters.FOCUS_MODE_AUTO);
            if (af) p.setFocusMode(Camera.Parameters.FOCUS_MODE_AUTO);
            try {
                cam.setParameters(p);
            } catch (RuntimeException e) {
                Camera.Parameters q = cam.getParameters();    // Samsung rejects some combinations
                q.setRotation(rotation());
                cam.setParameters(q);
                Camera.Size s = cam.getParameters().getPreviewSize();
                aspect = (float) s.width / s.height;
            }
            try { cam.setDisplayOrientation(rotation()); } catch (RuntimeException e) { /* sideways preview */ }
            wantOpen = true;
        } catch (Exception e) {
            close();
            if (done != null) done.opened(App.s(R.string.camera_error, e.getMessage()));
        }
    }

    private void startPreview() {
        if (cam == null || !ready) return;
        try {
            cam.setPreviewDisplay(view.getHolder());
            cam.startPreview();
            if (openCb != null) openCb.opened(null);
        } catch (Exception e) {
            close();
            if (openCb != null) openCb.opened(App.s(R.string.preview_error, e.getMessage()));
        }
        openCb = null;
    }

    /** Focuses and takes a photo (with the flash only this one); position into EXIF. The preview keeps running. */
    void shoot(Location fix, File file, boolean flash, Done done) {
        if (busy || cam == null) return;
        busy = true;
        cb = done;
        out = file;
        try {
            Camera.Parameters p = cam.getParameters();
            p.removeGpsData();
            if (hasFlash) p.set("flash-mode", flash ? Camera.Parameters.FLASH_MODE_ON : Camera.Parameters.FLASH_MODE_OFF);
            if (fix != null) {
                p.setGpsLatitude(fix.getLatitude());
                p.setGpsLongitude(fix.getLongitude());
                if (fix.hasAltitude()) p.setGpsAltitude(fix.getAltitude());
                p.setGpsTimestamp(fix.getTime() / 1000);
                p.setGpsProcessingMethod("GPS");
            }
            try { cam.setParameters(p); } catch (RuntimeException e) { /* no GPS in EXIF, the position is in notes.txt */ }
            h.postDelayed(timeout, TIMEOUT_MS);
            if (af) {
                try {
                    cam.autoFocus(new Camera.AutoFocusCallback() {
                        @Override public void onAutoFocus(boolean ok, Camera c) { take(); }
                    });
                    return;
                } catch (RuntimeException e) { /* without focusing */ }
            }
            take();
        } catch (Exception e) {
            fail(App.s(R.string.camera_error, e.getMessage()));
        }
    }

    private final Runnable timeout = new Runnable() {
        @Override public void run() { if (busy) fail(App.s(R.string.camera_not_responding)); }
    };

    private void take() {
        if (cam == null) return;
        try {
            cam.takePicture(null, null, new Camera.PictureCallback() {
                @Override public void onPictureTaken(byte[] data, Camera c) {
                    h.removeCallbacks(timeout);
                    try {
                        FileOutputStream o = new FileOutputStream(out);
                        o.write(data);
                        o.getFD().sync();
                        o.close();
                    } catch (Exception e) {
                        out.delete();
                        fail(App.s(R.string.photo_save_failed));
                        return;
                    }
                    // after takePicture the preview stops - restart it for the next photo
                    try { if (cam != null) cam.startPreview(); } catch (RuntimeException e) { /* ignore */ }
                    File f = out;
                    Done d = cb;
                    busy = false;
                    cb = null;
                    d.done(f, null);
                }
            });
        } catch (RuntimeException e) {
            fail(App.s(R.string.camera_error, e.getMessage()));
        }
    }

    /** Rotation of the JPG and the preview for the phone upright (the app is portrait only). */
    private static int rotation() {
        try {
            Camera.CameraInfo ci = new Camera.CameraInfo();
            Camera.getCameraInfo(0, ci);
            return ci.orientation;
        } catch (Throwable t) {
            return 90;
        }
    }

    private void fail(String msg) {
        h.removeCallbacks(timeout);
        Done d = cb;
        busy = false;
        cb = null;
        try { if (cam != null) cam.startPreview(); } catch (RuntimeException e) { /* ignore */ }
        if (d != null) d.done(null, msg);
    }

    /** Stops the preview and releases the camera. */
    void close() {
        h.removeCallbacksAndMessages(null);
        wantOpen = false;
        openCb = null;
        busy = false;
        cb = null;
        if (cam == null) return;
        try { cam.stopPreview(); } catch (Exception e) { }
        cam.release();
        cam = null;
    }
}
