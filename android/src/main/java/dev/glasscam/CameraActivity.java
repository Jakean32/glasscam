package dev.glasscam;

import android.Manifest;
import android.content.ContentValues;
import android.graphics.*;
import android.hardware.camera2.*;
import android.media.*;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import android.util.Size;
import android.widget.Toast;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;

public class CameraActivity extends dev.rustglass.GlassActivity {
    static { System.loadLibrary("glasscam"); }
    private static native int nativeFrame(byte[] rgba, int w, int h);

    private Handler handler;
    private CameraDevice device;
    private CameraCaptureSession session;
    private CameraCharacteristics info;
    private ImageReader preview, still;
    private int facing = CameraCharacteristics.LENS_FACING_BACK;
    private int exposure = 50, zoom = 0, frames = 0;
    private boolean resumed = false;
    private final StringBuilder log = new StringBuilder();

    @Override protected void onCreate(Bundle b) {
        HandlerThread t = new HandlerThread("camera");
        t.start();
        handler = new Handler(t.getLooper());
        super.onCreate(b);
        if (checkSelfPermission(Manifest.permission.CAMERA) != 0) requestPermissions(new String[]{Manifest.permission.CAMERA}, 1);
    }
    @Override protected void onResume() { super.onResume(); resumed = true; handler.post(this::open); }
    @Override protected void onPause() { resumed = false; handler.post(this::close); super.onPause(); }
    @Override public void onRequestPermissionsResult(int c, String[] p, int[] r) {
        super.onRequestPermissionsResult(c, p, r);
        handler.post(this::open);
    }

    private void fail(String what, Exception e) {
        log.append(what).append(": ").append(e).append('\n');
        toast(what + " failed");
    }
    private void toast(String s) { runOnUiThread(() -> Toast.makeText(this, s, Toast.LENGTH_SHORT).show()); }

    private void open() {
        if (!resumed || device != null || checkSelfPermission(Manifest.permission.CAMERA) != 0) return;
        try {
            CameraManager m = getSystemService(CameraManager.class);
            for (String id : m.getCameraIdList()) {
                CameraCharacteristics c = m.getCameraCharacteristics(id);
                if (c.get(CameraCharacteristics.LENS_FACING) != facing) continue;
                info = c;
                Size[] sizes = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP).getOutputSizes(ImageFormat.JPEG);
                Size best = sizes[0];
                for (Size s : sizes) if ((long) s.getWidth() * s.getHeight() > (long) best.getWidth() * best.getHeight()) best = s;
                log.append("camera ").append(id).append(" jpeg ").append(best)
                   .append(" level ").append(c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL))
                   .append(" sensor ").append(c.get(CameraCharacteristics.SENSOR_ORIENTATION)).append('\n');
                preview = ImageReader.newInstance(640, 480, ImageFormat.YUV_420_888, 3);
                preview.setOnImageAvailableListener(this::onFrame, handler);
                still = ImageReader.newInstance(best.getWidth(), best.getHeight(), ImageFormat.JPEG, 2);
                still.setOnImageAvailableListener(this::onPhoto, handler);
                m.openCamera(id, new CameraDevice.StateCallback() {
                    public void onOpened(CameraDevice d) { device = d; start(); }
                    public void onDisconnected(CameraDevice d) { d.close(); device = null; }
                    public void onError(CameraDevice d, int e) { d.close(); device = null; log.append("camera error ").append(e).append('\n'); }
                }, handler);
                return;
            }
        } catch (Exception e) { fail("open", e); }
    }

    private void start() {
        try {
            device.createCaptureSession(Arrays.asList(preview.getSurface(), still.getSurface()), new CameraCaptureSession.StateCallback() {
                public void onConfigured(CameraCaptureSession s) { session = s; repeat(); }
                public void onConfigureFailed(CameraCaptureSession s) { toast("session failed"); }
            }, handler);
        } catch (Exception e) { fail("session", e); }
    }

    private CaptureRequest.Builder request(int template) throws CameraAccessException {
        CaptureRequest.Builder b = device.createCaptureRequest(template);
        android.util.Range<Integer> ev = info.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
        b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, ev.getLower() + Math.round((ev.getUpper() - ev.getLower()) * exposure / 100f));
        Rect a = info.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        float z = 1 + (info.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) - 1) * zoom / 100f;
        int dx = (int) (a.width() * (1 - 1 / z) / 2), dy = (int) (a.height() * (1 - 1 / z) / 2);
        b.set(CaptureRequest.SCALER_CROP_REGION, new Rect(dx, dy, a.width() - dx, a.height() - dy));
        return b;
    }

    private void repeat() {
        try {
            CaptureRequest.Builder b = request(CameraDevice.TEMPLATE_PREVIEW);
            b.addTarget(preview.getSurface());
            session.setRepeatingRequest(b.build(), null, handler);
        } catch (Exception e) { fail("preview", e); }
    }

    private int rotation() {
        int screen = getWindowManager().getDefaultDisplay().getRotation() * 90;
        int sensor = info.get(CameraCharacteristics.SENSOR_ORIENTATION);
        return facing == CameraCharacteristics.LENS_FACING_FRONT ? (sensor + screen) % 360 : (sensor - screen + 360) % 360;
    }

    private void onFrame(ImageReader r) {
        try (Image img = r.acquireLatestImage()) {
            if (img == null) return;
            frames++;
            int w = img.getWidth(), h = img.getHeight(), rot = rotation();
            int ow = rot % 180 == 0 ? w : h, oh = rot % 180 == 0 ? h : w;
            Image.Plane[] p = img.getPlanes();
            ByteBuffer yb = p[0].getBuffer(), ub = p[1].getBuffer(), vb = p[2].getBuffer();
            byte[] ys = new byte[yb.remaining()], us = new byte[ub.remaining()], vs = new byte[vb.remaining()];
            yb.get(ys); ub.get(us); vb.get(vs);
            int yr = p[0].getRowStride(), cr = p[1].getRowStride(), cp = p[1].getPixelStride();
            byte[] out = new byte[w * h * 4];
            boolean mirror = facing == CameraCharacteristics.LENS_FACING_FRONT;
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int c = (y / 2) * cr + (x / 2) * cp;
                    int l = ys[y * yr + x] & 255, u = (us[c] & 255) - 128, v = (vs[c] & 255) - 128;
                    int ox = rot == 0 ? x : rot == 90 ? h - 1 - y : rot == 180 ? w - 1 - x : y;
                    int oy = rot == 0 ? y : rot == 90 ? x : rot == 180 ? h - 1 - y : w - 1 - x;
                    if (mirror) ox = ow - 1 - ox;
                    int i = (oy * ow + ox) * 4;
                    out[i] = clamp(l + ((359 * v) >> 8));
                    out[i + 1] = clamp(l - ((88 * u + 183 * v) >> 8));
                    out[i + 2] = clamp(l + ((454 * u) >> 8));
                    out[i + 3] = -1;
                }
            }
            command(nativeFrame(out, ow, oh));
        } catch (Exception e) { log.append("frame: ").append(e).append('\n'); }
    }
    private static byte clamp(int v) { return (byte) (v < 0 ? 0 : v > 255 ? 255 : v); }

    private void command(int packed) {
        int cmd = packed & 15, ev = (packed >> 4) & 127, z = (packed >> 11) & 127;
        if (session == null) return;
        if (ev != exposure || z != zoom) { exposure = ev; zoom = z; repeat(); }
        if (cmd == 1) shoot();
        if (cmd == 2) { facing = 1 - facing; close(); open(); }
        if (cmd == 3) saveLog();
    }

    private void shoot() {
        try {
            CaptureRequest.Builder b = request(CameraDevice.TEMPLATE_STILL_CAPTURE);
            b.addTarget(still.getSurface());
            b.set(CaptureRequest.JPEG_ORIENTATION, rotation());
            session.capture(b.build(), null, handler);
        } catch (Exception e) { fail("capture", e); }
    }

    private void onPhoto(ImageReader r) {
        try (Image img = r.acquireNextImage()) {
            ByteBuffer b = img.getPlanes()[0].getBuffer();
            byte[] jpeg = new byte[b.remaining()];
            b.get(jpeg);
            save(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "Pictures/GlassCam", "IMG_" + System.currentTimeMillis() + ".jpg", "image/jpeg", jpeg);
            toast("Photo saved");
        } catch (Exception e) { fail("save", e); }
    }

    private void save(Uri where, String dir, String name, String mime, byte[] data) throws Exception {
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, dir);
        try (OutputStream o = getContentResolver().openOutputStream(getContentResolver().insert(where, v))) { o.write(data); }
    }

    private void saveLog() {
        try {
            String text = Build.MODEL + "\npreview frames " + frames + "\n" + log;
            save(MediaStore.Downloads.EXTERNAL_CONTENT_URI, "Download", "glasscam_" + System.currentTimeMillis() + ".txt", "text/plain", text.getBytes());
            toast("Log saved");
        } catch (Exception e) { fail("log", e); }
    }

    private void close() {
        if (session != null) { session.close(); session = null; }
        if (device != null) { device.close(); device = null; }
        if (preview != null) { preview.close(); preview = null; }
        if (still != null) { still.close(); still = null; }
    }
}
