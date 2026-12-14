package com.curreta.jetion;

import android.graphics.Bitmap;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.opengl.GLUtils;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/** Draws bitmaps to a caller-owned encoder Surface. All calls use the same worker thread. */
final class EncoderInput implements AutoCloseable {
    private static final int EGL_RECORDABLE_ANDROID = 0x3142;
    private static final String VERTEX_SHADER = """
            attribute vec2 position;
            attribute vec2 texCoord;
            uniform vec2 fit;
            varying mediump vec2 uv;
            void main() {
                gl_Position = vec4(position * fit, 0.0, 1.0);
                uv = texCoord;
            }
            """;
    private static final String FRAGMENT_SHADER = """
            precision mediump float;
            uniform sampler2D frameTexture;
            varying mediump vec2 uv;
            void main() {
                gl_FragColor = texture2D(frameTexture, uv);
            }
            """;

    private final Thread worker = Thread.currentThread();
    private final int width;
    private final int height;
    private final FloatBuffer vertices;
    private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
    private EGLContext context = EGL14.EGL_NO_CONTEXT;
    private EGLSurface window = EGL14.EGL_NO_SURFACE;
    private boolean initialized;
    private boolean current;
    private boolean closed;
    private int fit;

    EncoderInput(Surface surface, int width, int height) {
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException("Encoder dimensions must be positive");
        }
        this.width = width;
        this.height = height;
        // GLUtils uploads the bitmap's first (top) row at v=0.
        float[] quad = {
                -1, -1, 0, 1,
                 1, -1, 1, 1,
                -1,  1, 0, 0,
                 1,  1, 1, 0
        };
        vertices = ByteBuffer.allocateDirect(quad.length * Float.BYTES)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        vertices.put(quad).position(0);
        try {
            startEgl(surface);
            startGl();
        } catch (RuntimeException | Error failure) {
            try {
                close();
            } catch (RuntimeException | Error cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
    }

    private void startEgl(Surface surface) {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        requireEgl(display != EGL14.EGL_NO_DISPLAY, "eglGetDisplay");
        requireEgl(EGL14.eglInitialize(display, new int[2], 0, new int[2], 0),
                "eglInitialize");
        initialized = true;
        int[] attributes = {
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE
        };
        EGLConfig[] configs = new EGLConfig[1];
        int[] count = new int[1];
        requireEgl(EGL14.eglChooseConfig(display, attributes, 0, configs, 0, configs.length,
                count, 0), "eglChooseConfig");
        if (count[0] == 0) {
            throw new IllegalStateException("No recordable GLES2 window config");
        }
        context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
                new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        requireEgl(context != EGL14.EGL_NO_CONTEXT, "eglCreateContext");
        window = EGL14.eglCreateWindowSurface(display, configs[0], surface,
                new int[]{EGL14.EGL_NONE}, 0);
        requireEgl(window != EGL14.EGL_NO_SURFACE, "eglCreateWindowSurface");
        requireEgl(EGL14.eglMakeCurrent(display, window, window, context), "eglMakeCurrent");
        current = true;
    }

    private void startGl() {
        // The EGL context owns these objects and frees them even if setup fails.
        int vertex = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER);
        int fragment = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER);
        int program = GLES20.glCreateProgram();
        GLES20.glAttachShader(program, vertex);
        GLES20.glAttachShader(program, fragment);
        GLES20.glLinkProgram(program);
        int[] linked = new int[1];
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0);
        if (linked[0] == 0) {
            checkGl("Link encoder program");
            throw new IllegalStateException("Link encoder program: "
                    + GLES20.glGetProgramInfoLog(program));
        }
        GLES20.glDeleteShader(vertex);
        GLES20.glDeleteShader(fragment);
        GLES20.glUseProgram(program);

        int position = GLES20.glGetAttribLocation(program, "position");
        int texCoord = GLES20.glGetAttribLocation(program, "texCoord");
        fit = GLES20.glGetUniformLocation(program, "fit");
        int sampler = GLES20.glGetUniformLocation(program, "frameTexture");
        if (position < 0 || texCoord < 0 || fit < 0 || sampler < 0) {
            throw new IllegalStateException("Missing encoder shader inputs");
        }
        GLES20.glVertexAttribPointer(position, 2, GLES20.GL_FLOAT, false,
                4 * Float.BYTES, vertices);
        GLES20.glEnableVertexAttribArray(position);
        vertices.position(2);
        GLES20.glVertexAttribPointer(texCoord, 2, GLES20.GL_FLOAT, false,
                4 * Float.BYTES, vertices);
        GLES20.glEnableVertexAttribArray(texCoord);
        GLES20.glUniform1i(sampler, 0);

        int[] texture = new int[1];
        GLES20.glGenTextures(1, texture, 0);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture[0]);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER,
                GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER,
                GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S,
                GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T,
                GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glViewport(0, 0, width, height);
        GLES20.glClearColor(0, 0, 0, 1);
        checkGl("Initialize encoder drawing");
    }

    void draw(Bitmap frame, long presentationTimeNs) {
        checkWorker();
        if (closed) {
            throw new IllegalStateException("Encoder input is closed");
        }
        double relativeAspect = (double) frame.getWidth() * height
                / ((double) frame.getHeight() * width);
        GLES20.glUniform2f(fit, (float) Math.min(1, relativeAspect),
                (float) Math.min(1, 1 / relativeAspect));
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, frame, 0);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        checkGl("Draw encoder frame");
        requireEgl(EGLExt.eglPresentationTimeANDROID(display, window, presentationTimeNs),
                "eglPresentationTimeANDROID");
        requireEgl(EGL14.eglSwapBuffers(display, window), "eglSwapBuffers");
    }

    @Override
    public void close() {
        checkWorker();
        if (closed) {
            return;
        }
        closed = true;
        IllegalStateException failure = null;
        if (current) {
            failure = cleanup(failure, EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT), "eglMakeCurrent (detach)");
        }
        if (window != EGL14.EGL_NO_SURFACE) {
            failure = cleanup(failure, EGL14.eglDestroySurface(display, window), "eglDestroySurface");
        }
        if (context != EGL14.EGL_NO_CONTEXT) {
            failure = cleanup(failure, EGL14.eglDestroyContext(display, context), "eglDestroyContext");
        }
        if (initialized) {
            failure = cleanup(failure, EGL14.eglTerminate(display), "eglTerminate");
        }
        if (failure != null) {
            throw failure;
        }
    }

    private void checkWorker() {
        if (Thread.currentThread() != worker) {
            throw new IllegalStateException("Encoder input must be used on its creating thread");
        }
    }

    private static int compileShader(int type, String source) {
        int shader = GLES20.glCreateShader(type);
        GLES20.glShaderSource(shader, source);
        GLES20.glCompileShader(shader);
        int[] compiled = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0);
        if (compiled[0] == 0) {
            checkGl("Compile encoder shader");
            throw new IllegalStateException("Compile encoder shader: "
                    + GLES20.glGetShaderInfoLog(shader));
        }
        return shader;
    }

    private static void checkGl(String operation) {
        int error = GLES20.glGetError();
        if (error != GLES20.GL_NO_ERROR) {
            throw new IllegalStateException(operation + ": GL error 0x" + Integer.toHexString(error));
        }
    }

    private static void requireEgl(boolean success, String operation) {
        if (!success) {
            throw eglFailure(operation);
        }
    }

    private static IllegalStateException cleanup(IllegalStateException first, boolean success,
            String operation) {
        if (!success) {
            IllegalStateException failure = eglFailure(operation);
            if (first == null) {
                return failure;
            }
            first.addSuppressed(failure);
        }
        return first;
    }

    private static IllegalStateException eglFailure(String operation) {
        return new IllegalStateException(operation + ": EGL error 0x"
                + Integer.toHexString(EGL14.eglGetError()));
    }
}
