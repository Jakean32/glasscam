package dev.glasscam;

import android.app.AlertDialog;
import android.content.ContentValues;
import android.content.SharedPreferences;
import android.database.ContentObserver;
import android.database.Cursor;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore.Images.Media;
import android.view.Gravity;
import android.widget.*;
import java.io.*;
import java.nio.*;
import java.util.concurrent.*;
import org.tensorflow.lite.Interpreter;

/** Settings, plus an ESRGAN-upscaled copy of zoomed photos. */
public class AiActivity extends CameraActivity {
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private ContentObserver observer;
    private SharedPreferences prefs;
    private String pending = "";
    private float factor = 1;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences("glasscam", MODE_PRIVATE);
        HandlerThread t = new HandlerThread("watch");
        t.start();
        observer = new ContentObserver(new Handler(t.getLooper())) {
            @Override public void onChange(boolean self) { check(); }
        };
        getContentResolver().registerContentObserver(Media.EXTERNAL_CONTENT_URI, true, observer);
        addSettingsButton();
    }

    @Override protected void onDestroy() {
        getContentResolver().unregisterContentObserver(observer);
        super.onDestroy();
    }

    private void addSettingsButton() {
        float dp = getResources().getDisplayMetrics().density;
        TextView gear = new TextView(this);
        gear.setText("\u2699");
        gear.setTextSize(24);
        gear.setTextColor(Color.WHITE);
        gear.setGravity(Gravity.CENTER);
        GradientDrawable round = new GradientDrawable();
        round.setShape(GradientDrawable.OVAL);
        round.setColor(0x40FFFFFF);
        round.setStroke((int) dp, 0x80FFFFFF);
        gear.setBackground(round);
        gear.setOnClickListener(v -> new AlertDialog.Builder(this).setTitle("Settings")
                .setMultiChoiceItems(new String[]{"AI upscaling (zoom 2.5\u00d7 and up)", "Save only the best photo"},
                        new boolean[]{prefs.getBoolean("ai", true), prefs.getBoolean("only", true)},
                        (d, i, on) -> prefs.edit().putBoolean(i == 0 ? "ai" : "only", on).apply())
                .setPositiveButton("Done", null).show());
        FrameLayout.LayoutParams p = new FrameLayout.LayoutParams((int) (48 * dp), (int) (48 * dp), Gravity.TOP | Gravity.END);
        p.setMargins(0, (int) (36 * dp), (int) (24 * dp), 0);
        addContentView(gear, p);
    }

    private void toast(String s) { runOnUiThread(() -> Toast.makeText(this, s, Toast.LENGTH_LONG).show()); }

    private void delete(String name) {
        getContentResolver().delete(Media.EXTERNAL_CONTENT_URI, Media.DISPLAY_NAME + "=?", new String[]{name});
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
                    java.lang.reflect.Field f = CameraActivity.class.getDeclaredField("zoom");
                    f.setAccessible(true);
                    factor = 1 + 3 * f.getInt(this) / 100f;
                }
            } else if (name.equals(pending + ".jpg")) {
                Uri uri = Uri.withAppendedPath(Media.EXTERNAL_CONTENT_URI, c.getString(0));
                String base = pending;
                float z = factor;
                pending = "";
                boolean only = prefs.getBoolean("only", true);
                if (only) delete(base + "_original.jpg");
                if (prefs.getBoolean("ai", true) && z >= 2.5f) worker.execute(() -> {
                    SystemClock.sleep(2000);
                    // Only remove the normal photo once the AI one is safely written.
                    if (upscale(uri, base, z) && only) delete(base + ".jpg");
                });
            }
        } catch (Exception e) { toast("AI: " + e); }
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
        long start = SystemClock.elapsedRealtime();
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
            ByteBuffer input = ByteBuffer.allocateDirect(50 * 50 * 12).order(ByteOrder.nativeOrder());
            ByteBuffer output = ByteBuffer.allocateDirect(200 * 200 * 12).order(ByteOrder.nativeOrder());
            float sx = w / (float) sw, sy = h / (float) sh;
            Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
            for (int ty = 0; ty < sh; ty += 42) for (int tx = 0; tx < sw; tx += 42) {
                input.rewind();
                for (int y = 0; y < 50; y++) for (int x = 0; x < 50; x++) {
                    int p = px[Math.max(0, Math.min(sh - 1, ty + y - 4)) * sw + Math.max(0, Math.min(sw - 1, tx + x - 4))];
                    input.putFloat((p >> 16) & 255).putFloat((p >> 8) & 255).putFloat(p & 255);
                }
                input.rewind();
                output.rewind();
                net.run(input, output);
                output.rewind();
                for (int i = 0; i < 40000; i++) tp[i] = Color.rgb(clip(output.getFloat()), clip(output.getFloat()), clip(output.getFloat()));
                tile.setPixels(tp, 0, 200, 0, 0, 200, 200);
                canvas.drawBitmap(tile, new Rect(16, 16, 184, 184), new RectF(tx * sx, ty * sy, (tx + 42) * sx, (ty + 42) * sy), paint);
            }
            ContentValues v = new ContentValues();
            v.put(Media.DISPLAY_NAME, base + "_AI.jpg");
            v.put(Media.MIME_TYPE, "image/jpeg");
            v.put(Media.RELATIVE_PATH, "Pictures/GlassCam");
            try (OutputStream o = getContentResolver().openOutputStream(getContentResolver().insert(Media.EXTERNAL_CONTENT_URI, v))) {
                if (!out.compress(Bitmap.CompressFormat.JPEG, 95, o)) throw new IOException("write failed");
            }
            toast("AI photo saved after " + (SystemClock.elapsedRealtime() - start) / 1000 + " s");
            return true;
        } catch (Throwable e) {
            toast("AI failed: " + e);
            return false;
        }
    }

    private static int clip(float v) { return v < 0 ? 0 : v > 255 ? 255 : Math.round(v); }
}
