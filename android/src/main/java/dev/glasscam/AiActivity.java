package dev.glasscam;

import android.Manifest;
import android.content.ContentValues;
import android.content.SharedPreferences;
import android.database.ContentObserver;
import android.database.Cursor;
import android.graphics.*;
import android.hardware.camera2.*;
import android.media.ImageReader;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import android.provider.MediaStore.Images.Media;
import android.view.Surface;
import android.widget.Toast;
import java.io.*;
import java.nio.*;
import java.util.Arrays;
import java.util.concurrent.*;
import org.tensorflow.lite.Interpreter;

/** Level video recording, plus an ESRGAN-upscaled copy of zoomed photos. */
public class AiActivity extends CameraActivity {
    private static native int nativePoll(int arg);

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private ContentObserver observer;
    private SharedPreferences prefs;
    private String pending = "";
    private float factor = 1;
    private boolean wanted = false;
    private MediaRecorder recorder;
    private Level level;
    private CameraCaptureSession videoSession;
    private ParcelFileDescriptor file;

    private final Runnable poll = new Runnable() {
        public void run() {
            int s = nativePoll(-1);
            prefs.edit().putInt("bits", s & ~4).apply();
            boolean record = (s & 4) != 0;
            if (record != wanted) {
                wanted = record;
                if (!record) camera(AiActivity.this::stopVideo);
                else if ((s & 16) != 0 && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != 0) {
                    requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 2);
                    nativePoll(-2);
                    wanted = false;
                } else camera(() -> startVideo(s));
            }
            ui.postDelayed(this, 150);
        }
    };

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences("glasscam", MODE_PRIVATE);
        nativePoll(prefs.getInt("bits", 27));
        HandlerThread t = new HandlerThread("watch");
        t.start();
        observer = new ContentObserver(new Handler(t.getLooper())) {
            @Override public void onChange(boolean self) { check(); }
        };
        getContentResolver().registerContentObserver(Media.EXTERNAL_CONTENT_URI, true, observer);
    }

    @Override protected void onResume() { super.onResume(); ui.post(poll); }
    @Override protected void onPause() {
        ui.removeCallbacks(poll);
        nativePoll(-2);
        wanted = false;
        camera(this::stopVideo);
        super.onPause();
    }
    @Override protected void onDestroy() {
        getContentResolver().unregisterContentObserver(observer);
        super.onDestroy();
    }

    private void toast(String s) { runOnUiThread(() -> Toast.makeText(this, s, Toast.LENGTH_LONG).show()); }

    private static java.lang.reflect.Field field(String n) throws Exception {
        java.lang.reflect.Field f = CameraActivity.class.getDeclaredField(n);
        f.setAccessible(true);
        return f;
    }
    private Object call(String n, Class<?> type, Object... args) throws Exception {
        java.lang.reflect.Method m = type == null ? CameraActivity.class.getDeclaredMethod(n) : CameraActivity.class.getDeclaredMethod(n, type);
        m.setAccessible(true);
        return m.invoke(this, args);
    }
    private void camera(Runnable r) {
        try { ((Handler) field("handler").get(this)).post(r); } catch (Exception e) { toast("Camera: " + e); }
    }

    private void startVideo(int s) {
        try {
            CameraDevice device = (CameraDevice) field("device").get(this);
            ImageReader preview = (ImageReader) field("preview").get(this);
            boolean hd = (s & 8) != 0;
            int w = hd ? 1920 : 1280, h = hd ? 1080 : 720;
            ContentValues v = new ContentValues();
            v.put(Media.DISPLAY_NAME, "VID_" + System.currentTimeMillis() + ".mp4");
            v.put(Media.MIME_TYPE, "video/mp4");
            v.put(Media.RELATIVE_PATH, "Movies/GlassCam");
            file = getContentResolver().openFileDescriptor(getContentResolver().insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v), "rw");
            recorder = new MediaRecorder();
            if ((s & 16) != 0) recorder.setAudioSource(MediaRecorder.AudioSource.CAMCORDER);
            recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE);
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            recorder.setOutputFile(file.getFileDescriptor());
            recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264);
            recorder.setVideoSize(w, h);
            recorder.setVideoFrameRate(30);
            recorder.setVideoEncodingBitRate(hd ? 14000000 : 8000000);
            if ((s & 16) != 0) {
                recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
                recorder.setAudioEncodingBitRate(128000);
                recorder.setAudioSamplingRate(48000);
            }
            recorder.setOrientationHint((Integer) call("rotation", null));
            recorder.prepare();
            level = new Level(this, recorder.getSurface(), w, h, field("facing").getInt(this) == CameraCharacteristics.LENS_FACING_FRONT);
            Surface target = level.input();
            field("session").set(this, null);
            device.createCaptureSession(Arrays.asList(preview.getSurface(), target), new CameraCaptureSession.StateCallback() {
                public void onConfigured(CameraCaptureSession c) {
                    try {
                        videoSession = c;
                        CaptureRequest.Builder b = (CaptureRequest.Builder) call("request", int.class, CameraDevice.TEMPLATE_RECORD);
                        b.addTarget(preview.getSurface());
                        b.addTarget(target);
                        recorder.start();
                        c.setRepeatingRequest(b.build(), null, null);
                    } catch (Exception e) { videoFailed(e); }
                }
                public void onConfigureFailed(CameraCaptureSession c) { videoFailed(null); }
            }, (Handler) field("handler").get(this));
        } catch (Exception e) { videoFailed(e); }
    }

    private void videoFailed(Exception e) {
        toast("Recording failed: " + e);
        nativePoll(-2);
        stopVideo();
    }

    private void stopVideo() {
        if (recorder == null) return;
        if (videoSession != null) { videoSession.close(); videoSession = null; }
        if (level != null) { level.release(); level = null; }
        try { recorder.stop(); toast("Video saved"); } catch (Exception e) { toast("No video recorded"); }
        recorder.release();
        recorder = null;
        try { file.close(); } catch (Exception ignored) { }
        try { call("start", null); } catch (Exception e) { toast("Camera: " + e); }
    }

    private void check() {
        try (Cursor c = getContentResolver().query(Media.EXTERNAL_CONTENT_URI, new String[]{Media._ID, Media.DISPLAY_NAME},
                Media.RELATIVE_PATH + " LIKE 'Pictures/GlassCam%'", null, Media._ID + " DESC")) {
            if (c == null || !c.moveToFirst()) return;
            String name = c.getString(1);
            if (name.endsWith("_original.jpg")) {
                String base = name.replace("_original.jpg", "");
                if (!base.equals(pending)) {
                    pending = base;
                    factor = 1 + 3 * field("zoom").getInt(this) / 100f;
                }
            } else if (name.equals(pending + ".jpg")) {
                Uri uri = Uri.withAppendedPath(Media.EXTERNAL_CONTENT_URI, c.getString(0));
                String base = pending;
                float z = factor;
                pending = "";
                int bits = prefs.getInt("bits", 27);
                boolean only = (bits & 2) != 0;
                if (only) delete(base + "_original.jpg");
                if ((bits & 1) != 0 && z >= 2.5f) worker.execute(() -> {
                    SystemClock.sleep(2000);
                    if (upscale(uri, base, z) && only) delete(base + ".jpg");
                });
            }
        } catch (Exception e) { toast("AI: " + e); }
    }

    private void delete(String name) {
        getContentResolver().delete(Media.EXTERNAL_CONTENT_URI, Media.DISPLAY_NAME + "=?", new String[]{name});
    }

    private ByteBuffer model() throws IOException {
        try (InputStream in = getAssets().open("esrgan.tflite")) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] buf = new byte[65536];
            for (int n; (n = in.read(buf)) > 0; ) o.write(buf, 0, n);
            ByteBuffer m = ByteBuffer.allocateDirect(o.size()).order(ByteOrder.nativeOrder());
            m.put(o.toByteArray());
            m.rewind();
            return m;
        }
    }

    private boolean upscale(Uri uri, String base, float z) {
        toast("AI upscaling, keep the app open");
        try (Interpreter net = new Interpreter(model(), new Interpreter.Options().setNumThreads(4));
             InputStream in = getContentResolver().openInputStream(uri)) {
            Bitmap src = BitmapFactory.decodeStream(in);
            int w = src.getWidth(), h = src.getHeight(), sw = Math.round(w / z), sh = Math.round(h / z);
            Bitmap small = Bitmap.createScaledBitmap(src, sw, sh, true);
            src.recycle();
            int[] px = new int[sw * sh];
            small.getPixels(px, 0, sw, 0, 0, sw, sh);
            Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(out);
            Bitmap tile = Bitmap.createBitmap(200, 200, Bitmap.Config.ARGB_8888);
            int[] tp = new int[40000];
            float[] o = new float[120000];
            ByteBuffer input = ByteBuffer.allocateDirect(50 * 50 * 12).order(ByteOrder.nativeOrder());
            ByteBuffer output = ByteBuffer.allocateDirect(200 * 200 * 12).order(ByteOrder.nativeOrder());
            float sx = w / (float) sw, sy = h / (float) sh;
            Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
            for (int ty = 0; ty < sh; ty += 42) for (int tx = 0; tx < sw; tx += 42) {
                input.rewind();
                float[] shift = new float[3];
                for (int y = 0; y < 50; y++) for (int x = 0; x < 50; x++) {
                    int p = px[Math.max(0, Math.min(sh - 1, ty + y - 4)) * sw + Math.max(0, Math.min(sw - 1, tx + x - 4))];
                    input.putFloat((p >> 16) & 255).putFloat((p >> 8) & 255).putFloat(p & 255);
                    if (x >= 4 && x < 46 && y >= 4 && y < 46) for (int k = 0; k < 3; k++) shift[k] += ((p >> (16 - 8 * k)) & 255) / 1764f;
                }
                input.rewind();
                output.rewind();
                net.run(input, output);
                output.rewind();
                output.asFloatBuffer().get(o);
                // Colour match: give the AI tile the same average colour as the camera's pixels.
                for (int y = 16; y < 184; y++) for (int x = 16; x < 184; x++) for (int k = 0; k < 3; k++) shift[k] -= o[(y * 200 + x) * 3 + k] / 28224f;
                for (int y = 16; y < 184; y++) for (int x = 16; x < 184; x++) {
                    int j = (y * 200 + x) * 3;
                    int rgb = 0xff000000;
                    for (int k = 0; k < 3; k++) {
                        float v = o[j + k];
                        float detail = v - (o[j + k - 3] + o[j + k + 3] + o[j + k - 600] + o[j + k + 600]) / 4;
                        rgb |= clip(v + shift[k] + 0.5f * detail) << (16 - 8 * k);
                    }
                    tp[y * 200 + x] = rgb;
                }
                tile.setPixels(tp, 0, 200, 0, 0, 200, 200);
                canvas.drawBitmap(tile, new Rect(16, 16, 184, 184), new RectF(tx * sx, ty * sy, (tx + 42) * sx, (ty + 42) * sy), paint);
            }
            ContentValues v = new ContentValues();
            v.put(Media.DISPLAY_NAME, base + "_AI.jpg");
            v.put(Media.MIME_TYPE, "image/jpeg");
            v.put(Media.RELATIVE_PATH, "Pictures/GlassCam");
            try (OutputStream os = getContentResolver().openOutputStream(getContentResolver().insert(Media.EXTERNAL_CONTENT_URI, v))) {
                if (!out.compress(Bitmap.CompressFormat.JPEG, 97, os)) throw new IOException("write failed");
            }
            toast("AI photo saved");
            return true;
        } catch (Throwable e) {
            toast("AI failed: " + e);
            return false;
        }
    }

    private static int clip(float v) { return v < 0 ? 0 : v > 255 ? 255 : Math.round(v); }
}
