package dev.glasscam;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.hardware.*;
import android.opengl.*;
import android.os.*;
import android.view.*;
import java.nio.*;

/** Full 360 degree horizon lock: rotates camera frames against the tablet's roll on the GPU. */
class Level implements SensorEventListener {
    private final HandlerThread thread = new HandlerThread("level");
    private final SensorManager sensors;
    private final int screen;
    private final boolean front;
    private volatile float roll = 0;
    private boolean first = true;
    private EGLDisplay display;
    private EGLContext context;
    private EGLSurface surface;
    private SurfaceTexture texture;
    private Surface input;

    Level(Context c, Surface out, int w, int h, boolean front) throws Exception {
        this.front = front;
        screen = c.getSystemService(WindowManager.class).getDefaultDisplay().getRotation();
        sensors = c.getSystemService(SensorManager.class);
        thread.start();
        Handler handler = new Handler(thread.getLooper());
        Exception[] error = {null};
        run(handler, () -> {
            try { setup(out, w, h, handler); } catch (Exception e) { error[0] = e; }
        });
        if (error[0] != null) { thread.quitSafely(); throw error[0]; }
        sensors.registerListener(this, sensors.getDefaultSensor(Sensor.TYPE_GRAVITY), SensorManager.SENSOR_DELAY_GAME);
    }

    Surface input() { return input; }

    private static void run(Handler h, Runnable r) throws InterruptedException {
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        h.post(() -> { try { r.run(); } finally { done.countDown(); } });
        done.await();
    }

    private static int shader(int type, String source) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, source);
        GLES20.glCompileShader(s);
        return s;
    }

    private void setup(Surface out, int w, int h, Handler handler) {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] v = new int[2];
        EGL14.eglInitialize(display, v, 0, v, 1);
        EGLConfig[] config = new EGLConfig[1];
        EGL14.eglChooseConfig(display, new int[]{EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, 0x3142, 1, EGL14.EGL_NONE}, 0, config, 0, 1, new int[1], 0);
        context = EGL14.eglCreateContext(display, config[0], EGL14.EGL_NO_CONTEXT, new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        surface = EGL14.eglCreateWindowSurface(display, config[0], out, new int[]{EGL14.EGL_NONE}, 0);
        if (!EGL14.eglMakeCurrent(display, surface, surface, context)) throw new IllegalStateException("EGL failed");
        int program = GLES20.glCreateProgram();
        GLES20.glAttachShader(program, shader(GLES20.GL_VERTEX_SHADER,
                "attribute vec2 pos; varying vec2 p; void main(){ p = pos; gl_Position = vec4(pos, 0.0, 1.0); }"));
        GLES20.glAttachShader(program, shader(GLES20.GL_FRAGMENT_SHADER,
                "#extension GL_OES_EGL_image_external : require\nprecision mediump float; varying vec2 p;"
                + "uniform samplerExternalOES image; uniform mat4 tm; uniform float angle; uniform float aspect;"
                + "void main(){ float c = cos(angle), s = sin(angle);"
                // Fixed crop: the output stays inside the source at any angle.
                + "float k = 1.0 / sqrt(aspect * aspect + 1.0); vec2 q = p * vec2(aspect, 1.0) * k;"
                + "q = vec2(c * q.x + s * q.y, -s * q.x + c * q.y);"
                + "vec2 uv = q / vec2(aspect, 1.0) * 0.5 + 0.5;"
                + "gl_FragColor = texture2D(image, (tm * vec4(uv, 0.0, 1.0)).xy); }"));
        GLES20.glLinkProgram(program);
        int[] ok = new int[1];
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, ok, 0);
        if (ok[0] == 0) throw new IllegalStateException("shader failed");
        GLES20.glUseProgram(program);
        FloatBuffer quad = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer();
        quad.put(new float[]{-1, -1, 1, -1, -1, 1, 1, 1}).position(0);
        int pos = GLES20.glGetAttribLocation(program, "pos");
        GLES20.glEnableVertexAttribArray(pos);
        GLES20.glVertexAttribPointer(pos, 2, GLES20.GL_FLOAT, false, 0, quad);
        int[] id = new int[1];
        GLES20.glGenTextures(1, id, 0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, id[0]);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glViewport(0, 0, w, h);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "aspect"), w / (float) h);
        int angle = GLES20.glGetUniformLocation(program, "angle");
        int tm = GLES20.glGetUniformLocation(program, "tm");
        texture = new SurfaceTexture(id[0]);
        texture.setDefaultBufferSize(w, h);
        input = new Surface(texture);
        float[] matrix = new float[16];
        texture.setOnFrameAvailableListener(t -> {
            if (surface == null) return;
            t.updateTexImage();
            t.getTransformMatrix(matrix);
            GLES20.glUniformMatrix4fv(tm, 1, false, matrix, 0);
            GLES20.glUniform1f(angle, roll);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            EGLExt.eglPresentationTimeANDROID(display, surface, t.getTimestamp());
            EGL14.eglSwapBuffers(display, surface);
        }, handler);
    }

    private static double wrap(double a) { return Math.atan2(Math.sin(a), Math.cos(a)); }

    @Override public void onSensorChanged(SensorEvent e) {
        float x = e.values[0], y = e.values[1];
        if (x * x + y * y < 9) return; // lying flat: keep the last angle
        double a = wrap(Math.atan2(x, y) - screen * Math.PI / 2);
        if (front) a = -a;
        // Smooth along the shortest way, so passing upside down does not spin.
        roll = (float) (first ? a : wrap(roll + wrap(a - roll) * 0.3));
        first = false;
    }
    @Override public void onAccuracyChanged(Sensor s, int a) { }

    void release() {
        sensors.unregisterListener(this);
        try {
            run(new Handler(thread.getLooper()), () -> {
                texture.setOnFrameAvailableListener(null);
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                EGL14.eglDestroySurface(display, surface);
                EGL14.eglDestroyContext(display, context);
                surface = null;
                input.release();
                texture.release();
            });
        } catch (InterruptedException ignored) { }
        thread.quitSafely();
    }
}
