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
import java.io.*;
import java.nio.ByteBuffer;
import java.util.*;

public class CameraActivity extends dev.rustglass.GlassActivity {
    static { System.loadLibrary("glasscam"); }
    private static native int nativeFrame(byte[] rgba, int w, int h);
    private static final int BURST = 4;

    private Handler handler;
    private CameraDevice device;
    private CameraCaptureSession session;
    private CameraCharacteristics info;
    private ImageReader preview, still;
    private int facing = CameraCharacteristics.LENS_FACING_BACK;
    private int exposure = 50, zoom = 0;
    private boolean resumed = false;
    private volatile boolean busy = false;
    private final List<byte[]> shots = new ArrayList<>();
    private final StringBuffer log = new StringBuffer();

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

    private void fail(String what, Throwable e) {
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
                log.append("camera ").append(id).append(" jpeg ").append(best).append('\n');
                preview = ImageReader.newInstance(640, 480, ImageFormat.YUV_420_888, 3);
                preview.setOnImageAvailableListener(this::onFrame, handler);
                still = ImageReader.newInstance(best.getWidth(), best.getHeight(), ImageFormat.JPEG, BURST + 1);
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
        float z = Math.min(1 + 3 * zoom / 100f, info.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM));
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
                    out[i] = (byte) clamp(l + ((359 * v) >> 8));
                    out[i + 1] = (byte) clamp(l - ((88 * u + 183 * v) >> 8));
                    out[i + 2] = (byte) clamp(l + ((454 * u) >> 8));
                    out[i + 3] = -1;
                }
            }
            command(nativeFrame(out, ow, oh));
        } catch (Exception e) { log.append("frame: ").append(e).append('\n'); }
    }
    private static int clamp(int v) { return v < 0 ? 0 : v > 255 ? 255 : v; }

    private void command(int packed) {
        int cmd = packed & 15, ev = (packed >> 4) & 127, z = (packed >> 11) & 127;
        if (session == null) return;
        if (ev != exposure || z != zoom) { exposure = ev; zoom = z; repeat(); }
        if (cmd == 1) shoot();
        if (cmd == 2 && !busy) { facing = 1 - facing; close(); open(); }
        if (cmd == 3) saveLog();
    }

    private void shoot() {
        if (busy) return;
        try {
            CaptureRequest.Builder b = request(CameraDevice.TEMPLATE_STILL_CAPTURE);
            b.addTarget(still.getSurface());
            b.set(CaptureRequest.JPEG_ORIENTATION, rotation());
            b.set(CaptureRequest.JPEG_QUALITY, (byte) 97);
            b.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY);
            b.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_HIGH_QUALITY);
            shots.clear();
            session.captureBurst(Collections.nCopies(BURST, b.build()), null, handler);
            busy = true;
            toast("Hold still");
        } catch (Exception e) { fail("capture", e); }
    }

    private void onPhoto(ImageReader r) {
        try (Image img = r.acquireNextImage()) {
            ByteBuffer b = img.getPlanes()[0].getBuffer();
            byte[] jpeg = new byte[b.remaining()];
            b.get(jpeg);
            shots.add(jpeg);
        } catch (Exception e) { busy = false; fail("photo", e); return; }
        if (shots.size() == BURST) {
            List<byte[]> burst = new ArrayList<>(shots);
            shots.clear();
            new Thread(() -> process(burst)).start();
        }
    }

    private static int[] pixels(byte[] jpeg, int[] size) {
        Bitmap b = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
        size[0] = b.getWidth(); size[1] = b.getHeight();
        int[] px = new int[size[0] * size[1]];
        b.getPixels(px, 0, size[0], 0, 0, size[0], size[1]);
        b.recycle();
        return px;
    }

    private static int[] align(int[] a, int[] b, int w, int h) {
        int bx = 0, by = 0;
        for (int step : new int[]{4, 1}) {
            long best = Long.MAX_VALUE;
            int cx = bx, cy = by, range = step == 4 ? 32 : 3;
            for (int dy = cy - range; dy <= cy + range; dy += step) for (int dx = cx - range; dx <= cx + range; dx += step) {
                long sum = 0;
                for (int y = 40; y < h - 40; y += 32) for (int x = 40; x < w - 40; x += 32)
                    sum += Math.abs(((a[y * w + x] >> 8) & 255) - ((b[(y + dy) * w + x + dx] >> 8) & 255));
                if (sum < best) { best = sum; bx = dx; by = dy; }
            }
        }
        return new int[]{bx, by};
    }

    /** Merges the burst, then adds mild contrast and sharpening. */
    private void process(List<byte[]> burst) {
        long start = SystemClock.elapsedRealtime();
        String name = "IMG_" + System.currentTimeMillis();
        try {
            savePhoto(name + "_original.jpg", burst.get(0));
            int[] size = new int[2];
            int[] base = pixels(burst.get(0), size);
            int w = size[0], h = size[1];
            short[] sum = new short[w * h * 3];
            byte[] count = new byte[w * h];
            for (int i = 0; i < w * h; i++) {
                sum[i * 3] = (short) ((base[i] >> 16) & 255);
                sum[i * 3 + 1] = (short) ((base[i] >> 8) & 255);
                sum[i * 3 + 2] = (short) (base[i] & 255);
                count[i] = 1;
            }
            for (int f = 1; f < burst.size(); f++) {
                int[] px = pixels(burst.get(f), size);
                int[] d = align(base, px, w, h);
                for (int y = Math.max(0, -d[1]); y < Math.min(h, h - d[1]); y++) for (int x = Math.max(0, -d[0]); x < Math.min(w, w - d[0]); x++) {
                    int i = y * w + x, q = px[(y + d[1]) * w + x + d[0]];
                    if (Math.abs(((q >> 8) & 255) - ((base[i] >> 8) & 255)) > 24) continue;
                    sum[i * 3] += (q >> 16) & 255;
                    sum[i * 3 + 1] += (q >> 8) & 255;
                    sum[i * 3 + 2] += q & 255;
                    count[i]++;
                }
            }
            for (int i = 0; i < w * h; i++) {
                int n = count[i];
                base[i] = 0xff000000 | (sum[i * 3] / n) << 16 | (sum[i * 3 + 1] / n) << 8 | (sum[i * 3 + 2] / n);
            }
            int[] curve = new int[256];
            for (int i = 0; i < 256; i++) curve[i] = clamp((int) Math.round(i - 7 * Math.sin(2 * Math.PI * i / 255)));
            Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            int[] row = new int[w];
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int i = y * w + x, v = 0xff000000;
                    boolean edge = x == 0 || y == 0 || x == w - 1 || y == h - 1;
                    for (int s = 0; s <= 16; s += 8) {
                        int c = (base[i] >> s) & 255;
                        if (!edge) c = clamp(c + (4 * c - ((base[i - 1] >> s) & 255) - ((base[i + 1] >> s) & 255) - ((base[i - w] >> s) & 255) - ((base[i + w] >> s) & 255)) / 10);
                        v |= curve[c] << s;
                    }
                    row[x] = v;
                }
                out.setPixels(row, 0, w, 0, y, w, 1);
            }
            int o = new ExifInterface(new ByteArrayInputStream(burst.get(0))).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1);
            Matrix m = new Matrix();
            m.postRotate(o == 6 ? 90 : o == 3 ? 180 : o == 8 ? 270 : 0);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            Bitmap.createBitmap(out, 0, 0, w, h, m, true).compress(Bitmap.CompressFormat.JPEG, 95, bytes);
            savePhoto(name + ".jpg", bytes.toByteArray());
            log.append("processed in ms ").append(SystemClock.elapsedRealtime() - start).append('\n');
            toast("Photo saved");
        } catch (Throwable e) { fail("processing", e); }
        busy = false;
    }

    private void savePhoto(String name, byte[] data) throws Exception {
        save(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "Pictures/GlassCam", name, "image/jpeg", data);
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
            save(MediaStore.Downloads.EXTERNAL_CONTENT_URI, "Download", "glasscam_" + System.currentTimeMillis() + ".txt", "text/plain", (Build.MODEL + "\n" + log).getBytes());
            toast("Log saved");
        } catch (Exception e) { fail("log", e); }
    }

    private void close() {
        busy = false;
        if (session != null) { session.close(); session = null; }
        if (device != null) { device.close(); device = null; }
        if (preview != null) { preview.close(); preview = null; }
        if (still != null) { still.close(); still = null; }
    }
}
