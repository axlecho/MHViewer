package com.hippo.ehviewer.pageturn;

import android.graphics.Bitmap;
import android.graphics.Color;
import android.opengl.GLES20;
import android.opengl.GLSurfaceView;
import android.opengl.GLUtils;
import android.opengl.Matrix;
import android.util.Log;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

/**
 * GLSurfaceView renderer for the 3D page curl effect.
 *
 * All methods are expected to be called on the GL thread (normally through
 * {@code GLSurfaceView.queueEvent}). The renderer owns all GL resources.
 */
public final class PageCurlRenderer implements GLSurfaceView.Renderer {

    private static final String LOG_TAG = "PageCurlRenderer";

    private static final float CAMERA_Z = 2.0f;
    private static final float FOV_Y = 53.1301f;
    private static final float NEAR_PLANE = 0.1f;
    private static final float FAR_PLANE = 20.0f;
    private static final float SHADOW_WIDTH = 0.45f;
    private static final float SHADOW_Z = 0.004f;
    private static final float SHEET_END_PROGRESS = 0.5f;
    private static final float FALLBACK_ASPECT = 540.0f / 760.0f;

    private static final int ATTR_POSITION = 0;
    private static final int ATTR_SECONDARY = 1;
    private static final int ATTR_TEX_COORD = 2;

    private static final String PAGE_VERTEX_SHADER =
            "attribute vec3 aPosition;\n" +
            "attribute vec3 aNormal;\n" +
            "attribute vec2 aTexCoord;\n" +
            "uniform mat4 uMVP;\n" +
            "uniform mat4 uModel;\n" +
            "uniform vec3 uScale;\n" +
            "varying vec3 vWorldPos;\n" +
            "varying vec3 vNormal;\n" +
            "varying vec2 vTexCoord;\n" +
            "void main() {\n" +
            "    vec4 world = uModel * vec4(aPosition, 1.0);\n" +
            "    vWorldPos = world.xyz;\n" +
            "    vNormal = normalize(aNormal / uScale);\n" +
            "    vTexCoord = aTexCoord;\n" +
            "    gl_Position = uMVP * vec4(aPosition, 1.0);\n" +
            "}\n";

    private static final String PAGE_FRAGMENT_SHADER =
            "precision mediump float;\n" +
            "uniform sampler2D uTexture;\n" +
            "uniform vec3 uCameraPos;\n" +
            "varying vec3 vWorldPos;\n" +
            "varying vec3 vNormal;\n" +
            "varying vec2 vTexCoord;\n" +
            "void main() {\n" +
            "    vec3 normal = normalize(vNormal);\n" +
            "    vec3 viewDir = normalize(uCameraPos - vWorldPos);\n" +
            "    vec2 uv = vTexCoord;\n" +
            "    if (dot(normal, viewDir) < 0.0) {\n" +
            "        normal = -normal;\n" +
            "        uv.x = 1.0 - uv.x;\n" +
            "    }\n" +
            "    float light = clamp(dot(normal, vec3(0.25, 0.0, 1.5)) * 0.4 + 0.6, 0.0, 1.0);\n" +
            "    vec4 color = texture2D(uTexture, uv);\n" +
            "    color.rgb *= light;\n" +
            "    gl_FragColor = color;\n" +
            "}\n";

    private static final String FLAT_VERTEX_SHADER =
            "attribute vec3 aPosition;\n" +
            "attribute vec2 aTexCoord;\n" +
            "uniform mat4 uMVP;\n" +
            "varying vec2 vTexCoord;\n" +
            "void main() {\n" +
            "    vTexCoord = aTexCoord;\n" +
            "    gl_Position = uMVP * vec4(aPosition, 1.0);\n" +
            "}\n";

    private static final String FLAT_FRAGMENT_SHADER =
            "precision mediump float;\n" +
            "uniform sampler2D uTexture;\n" +
            "varying vec2 vTexCoord;\n" +
            "void main() {\n" +
            "    gl_FragColor = texture2D(uTexture, vTexCoord);\n" +
            "}\n";

    private static final String SHADOW_VERTEX_SHADER =
            "attribute vec2 aPosition;\n" +
            "attribute float aAlpha;\n" +
            "uniform mat4 uMVP;\n" +
            "varying float vAlpha;\n" +
            "void main() {\n" +
            "    gl_Position = uMVP * vec4(aPosition, " + SHADOW_Z + ", 1.0);\n" +
            "    vAlpha = aAlpha;\n" +
            "}\n";

    private static final String SHADOW_FRAGMENT_SHADER =
            "precision mediump float;\n" +
            "varying float vAlpha;\n" +
            "void main() {\n" +
            "    gl_FragColor = vec4(0.0, 0.0, 0.0, vAlpha);\n" +
            "}\n";

    public static final class RenderState {
        public int baseIndex;
        public int sheetIndex;
        public float progress;
        public boolean hingeRight;
        public int centerIndex;

        public RenderState() {
        }

        public RenderState(int baseIndex, int sheetIndex, float progress,
                           boolean hingeRight, int centerIndex) {
            this.baseIndex = baseIndex;
            this.sheetIndex = sheetIndex;
            this.progress = progress;
            this.hingeRight = hingeRight;
            this.centerIndex = centerIndex;
        }
    }

    public interface ContextListener {
        void onGLContextRecreated();
    }

    private static final class TextureInfo {
        final int id;
        final int width;
        final int height;

        TextureInfo(int id, int width, int height) {
            this.id = id;
            this.width = width;
            this.height = height;
        }
    }

    private final PageCurlGeometry mGeometry = new PageCurlGeometry();
    private final HashMap<Integer, TextureInfo> mTextures = new HashMap<>();
    private final HashMap<Integer, Bitmap> mPendingTextures = new HashMap<>();
    private boolean mSurfaceReady;
    private final float[] mProjection = new float[16];
    private final float[] mView = new float[16];
    private final float[] mViewProjection = new float[16];
    private final float[] mModel = new float[16];
    private final float[] mMVP = new float[16];
    private final float[] mScale = new float[3];

    private final FloatBuffer mFlatBuffer;
    private final FloatBuffer mShadowBuffer;

    private final float mBackgroundRed;
    private final float mBackgroundGreen;
    private final float mBackgroundBlue;

    private RenderState mState = new RenderState(0, -1, 0.0f, false, 0);
    private ContextListener mContextListener;
    private boolean mCreatedBefore;
    private int mViewportWidth = 1;
    private int mViewportHeight = 1;
    private float mViewAspect = 1.0f;

    private int mPageProgram;
    private int mFlatProgram;
    private int mShadowProgram;
    private int mPageMVP;
    private int mPageModel;
    private int mPageScale;
    private int mPageCameraPos;
    private int mPageTexture;
    private int mFlatMVP;
    private int mFlatTexture;
    private int mShadowMVP;

    public PageCurlRenderer(int backgroundColor) {
        mBackgroundRed = Color.red(backgroundColor) / 255.0f;
        mBackgroundGreen = Color.green(backgroundColor) / 255.0f;
        mBackgroundBlue = Color.blue(backgroundColor) / 255.0f;

        // Full screen quad: position(3) + texture coordinate(2).
        float[] flat = {
                -1.0f, -1.0f, 0.0f, 0.0f, 1.0f,
                 1.0f, -1.0f, 0.0f, 1.0f, 1.0f,
                -1.0f,  1.0f, 0.0f, 0.0f, 0.0f,
                 1.0f,  1.0f, 0.0f, 1.0f, 0.0f,
        };
        mFlatBuffer = ByteBuffer.allocateDirect(flat.length * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        mFlatBuffer.put(flat).position(0);

        // Shadow strip: position(2) + alpha(1).
        mShadowBuffer = ByteBuffer.allocateDirect(12 * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
    }

    public void setContextListener(ContextListener listener) {
        mContextListener = listener;
    }

    public void setRenderState(RenderState state) {
        if (state == null) {
            return;
        }
        mState.baseIndex = state.baseIndex;
        mState.sheetIndex = state.sheetIndex;
        mState.progress = clamp(state.progress, 0.0f, 1.0f);
        mState.hingeRight = state.hingeRight;
        mState.centerIndex = state.centerIndex;
        evictTextures();
    }

    public void setTexture(int index, Bitmap bitmap) {
        if (bitmap == null || bitmap.isRecycled()) {
            return;
        }
        if (!mSurfaceReady) {
            // Queued events may run before the EGL context and surface exist.
            // Keep the bitmap until onSurfaceCreated() can upload it.
            Bitmap old = mPendingTextures.put(index, bitmap);
            if (old != null && old != bitmap && !old.isRecycled()) {
                old.recycle();
            }
            return;
        }
        uploadTexture(index, bitmap);
    }

    private void uploadTexture(int index, Bitmap bitmap) {
        if (bitmap.isRecycled()) {
            return;
        }
        TextureInfo old = mTextures.get(index);
        int textureId = old != null ? old.id : 0;
        try {
            if (textureId == 0) {
                int[] ids = new int[1];
                GLES20.glGenTextures(1, ids, 0);
                textureId = ids[0];
                if (textureId == 0) {
                    return;
                }
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,
                        GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,
                        GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,
                        GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,
                        GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
                GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1);
            } else {
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId);
            }
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0);
            mTextures.put(index, new TextureInfo(textureId,
                    bitmap.getWidth(), bitmap.getHeight()));
        } catch (RuntimeException e) {
            Log.w(LOG_TAG, "Failed to upload texture " + index, e);
            if (textureId != 0) {
                mTextures.remove(index);
                deleteTextureId(textureId);
            }
        } finally {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
            if (!bitmap.isRecycled()) {
                bitmap.recycle();
            }
        }
    }

    @Override
    public void onSurfaceCreated(GL10 gl, EGLConfig config) {
        GLES20.glClearColor(mBackgroundRed, mBackgroundGreen, mBackgroundBlue, 1.0f);
        initPrograms();
        if (mCreatedBefore) {
            mTextures.clear();
            if (mContextListener != null) {
                mContextListener.onGLContextRecreated();
            }
        } else {
            mCreatedBefore = true;
        }
        mSurfaceReady = true;
        if (!mPendingTextures.isEmpty()) {
            HashMap<Integer, Bitmap> pending = new HashMap<>(mPendingTextures);
            mPendingTextures.clear();
            for (Map.Entry<Integer, Bitmap> entry : pending.entrySet()) {
                uploadTexture(entry.getKey(), entry.getValue());
            }
        }
    }

    @Override
    public void onSurfaceChanged(GL10 gl, int width, int height) {
        mViewportWidth = Math.max(1, width);
        mViewportHeight = Math.max(1, height);
        GLES20.glViewport(0, 0, mViewportWidth, mViewportHeight);
        mViewAspect = mViewportWidth / (float) mViewportHeight;
        Matrix.perspectiveM(mProjection, 0, FOV_Y, mViewAspect,
                NEAR_PLANE, FAR_PLANE);
        Matrix.setLookAtM(mView, 0,
                0.0f, 0.0f, CAMERA_Z,
                0.0f, 0.0f, 0.0f,
                0.0f, 1.0f, 0.0f);
        Matrix.multiplyMM(mViewProjection, 0, mProjection, 0, mView, 0);
    }

    @Override
    public void onDrawFrame(GL10 gl) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT | GLES20.GL_DEPTH_BUFFER_BIT);
        GLES20.glDisable(GLES20.GL_CULL_FACE);
        GLES20.glEnable(GLES20.GL_DEPTH_TEST);
        GLES20.glDepthFunc(GLES20.GL_LEQUAL);
        GLES20.glDepthMask(true);
        GLES20.glEnable(GLES20.GL_BLEND);
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA);

        TextureInfo baseTexture = mTextures.get(mState.baseIndex);
        TextureInfo aspectTexture = baseTexture;
        if (aspectTexture == null) {
            aspectTexture = mTextures.get(mState.sheetIndex);
        }
        float pageAspect = aspectTexture != null && aspectTexture.height > 0
                ? aspectTexture.width / (float) aspectTexture.height
                : FALLBACK_ASPECT;
        float sx;
        float sy;
        if (pageAspect <= mViewAspect) {
            sx = pageAspect;
            sy = 1.0f;
        } else {
            sx = mViewAspect;
            sy = mViewAspect / pageAspect;
        }
        mScale[0] = sx;
        mScale[1] = sy;
        mScale[2] = sx;
        Matrix.setIdentityM(mModel, 0);
        Matrix.scaleM(mModel, 0, sx, sy, sx);

        if (baseTexture != null) {
            drawFlat(baseTexture);
        }

        if (mState.sheetIndex >= 0 && mState.progress < SHEET_END_PROGRESS) {
            TextureInfo sheetTexture = mTextures.get(mState.sheetIndex);
            if (sheetTexture != null) {
                mGeometry.update(mState.progress, mState.hingeRight);
                drawShadow(mGeometry.getFreeEdgeX(), mState.progress, mState.hingeRight);
                drawSheet(sheetTexture);
            }
        }
    }

    private void drawFlat(TextureInfo texture) {
        GLES20.glUseProgram(mFlatProgram);
        Matrix.multiplyMM(mMVP, 0, mViewProjection, 0, mModel, 0);
        GLES20.glUniformMatrix4fv(mFlatMVP, 1, false, mMVP, 0);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture.id);
        GLES20.glUniform1i(mFlatTexture, 0);

        mFlatBuffer.position(0);
        GLES20.glEnableVertexAttribArray(ATTR_POSITION);
        GLES20.glVertexAttribPointer(ATTR_POSITION, 3, GLES20.GL_FLOAT,
                false, 20, mFlatBuffer);
        mFlatBuffer.position(3);
        GLES20.glEnableVertexAttribArray(ATTR_SECONDARY);
        GLES20.glVertexAttribPointer(ATTR_SECONDARY, 2, GLES20.GL_FLOAT,
                false, 20, mFlatBuffer);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(ATTR_POSITION);
        GLES20.glDisableVertexAttribArray(ATTR_SECONDARY);
    }

    private void drawShadow(float freeEdgeX, float progress, boolean hingeRight) {
        float direction = hingeRight ? -1.0f : 1.0f;
        float x0 = clamp(freeEdgeX, -1.0f, 1.0f);
        float x1 = clamp(freeEdgeX + direction * SHADOW_WIDTH, -1.0f, 1.0f);
        if (x1 <= x0) {
            return;
        }
        float visibleProgress = clamp(progress / SHEET_END_PROGRESS, 0.0f, 1.0f);
        float alpha = SHADOW_WIDTH
                * clamp(Math.min(visibleProgress, 1.0f - visibleProgress) * 8.0f,
                        0.0f, 1.0f);
        if (alpha <= 0.001f) {
            return;
        }

        mShadowBuffer.clear();
        mShadowBuffer.put(x0).put(-1.0f).put(alpha);
        mShadowBuffer.put(x0).put(1.0f).put(alpha);
        mShadowBuffer.put(x1).put(-1.0f).put(0.0f);
        mShadowBuffer.put(x1).put(1.0f).put(0.0f);
        mShadowBuffer.position(0);

        GLES20.glUseProgram(mShadowProgram);
        Matrix.multiplyMM(mMVP, 0, mViewProjection, 0, mModel, 0);
        GLES20.glUniformMatrix4fv(mShadowMVP, 1, false, mMVP, 0);

        GLES20.glDepthMask(false);
        GLES20.glEnableVertexAttribArray(ATTR_POSITION);
        mShadowBuffer.position(0);
        GLES20.glVertexAttribPointer(ATTR_POSITION, 2, GLES20.GL_FLOAT,
                false, 12, mShadowBuffer);
        GLES20.glEnableVertexAttribArray(ATTR_SECONDARY);
        mShadowBuffer.position(2);
        GLES20.glVertexAttribPointer(ATTR_SECONDARY, 1, GLES20.GL_FLOAT,
                false, 12, mShadowBuffer);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(ATTR_POSITION);
        GLES20.glDisableVertexAttribArray(ATTR_SECONDARY);
        GLES20.glDepthMask(true);
    }

    private void drawSheet(TextureInfo texture) {
        GLES20.glUseProgram(mPageProgram);
        Matrix.multiplyMM(mMVP, 0, mViewProjection, 0, mModel, 0);
        GLES20.glUniformMatrix4fv(mPageMVP, 1, false, mMVP, 0);
        GLES20.glUniformMatrix4fv(mPageModel, 1, false, mModel, 0);
        GLES20.glUniform3fv(mPageScale, 1, mScale, 0);
        GLES20.glUniform3f(mPageCameraPos, 0.0f, 0.0f, CAMERA_Z);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture.id);
        GLES20.glUniform1i(mPageTexture, 0);

        FloatBuffer buffer = mGeometry.getBuffer();
        GLES20.glEnableVertexAttribArray(ATTR_POSITION);
        GLES20.glEnableVertexAttribArray(ATTR_SECONDARY);
        GLES20.glEnableVertexAttribArray(ATTR_TEX_COORD);
        buffer.position(0);
        GLES20.glVertexAttribPointer(ATTR_POSITION, 3, GLES20.GL_FLOAT,
                false, PageCurlGeometry.STRIDE_BYTES, buffer);
        buffer.position(3);
        GLES20.glVertexAttribPointer(ATTR_SECONDARY, 3, GLES20.GL_FLOAT,
                false, PageCurlGeometry.STRIDE_BYTES, buffer);
        buffer.position(6);
        GLES20.glVertexAttribPointer(ATTR_TEX_COORD, 2, GLES20.GL_FLOAT,
                false, PageCurlGeometry.STRIDE_BYTES, buffer);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0,
                PageCurlGeometry.VERTEX_COUNT);
        GLES20.glDisableVertexAttribArray(ATTR_POSITION);
        GLES20.glDisableVertexAttribArray(ATTR_SECONDARY);
        GLES20.glDisableVertexAttribArray(ATTR_TEX_COORD);
    }

    private void evictTextures() {
        Iterator<Map.Entry<Integer, TextureInfo>> iterator =
                mTextures.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<Integer, TextureInfo> entry = iterator.next();
            if (!shouldKeepKey(entry.getKey())) {
                iterator.remove();
                deleteTextureId(entry.getValue().id);
            }
        }
        Iterator<Map.Entry<Integer, Bitmap>> pendingIterator =
                mPendingTextures.entrySet().iterator();
        while (pendingIterator.hasNext()) {
            Map.Entry<Integer, Bitmap> entry = pendingIterator.next();
            if (!shouldKeepKey(entry.getKey())) {
                pendingIterator.remove();
                Bitmap bitmap = entry.getValue();
                if (bitmap != null && !bitmap.isRecycled()) {
                    bitmap.recycle();
                }
            }
        }
    }

    private boolean shouldKeepKey(int key) {
        if (mState.centerIndex >= 0) {
            return key >= 0 && Math.abs(key - mState.centerIndex) <= 2;
        }
        return key < 0;
    }

    private void deleteTextureId(int id) {
        if (id != 0) {
            GLES20.glDeleteTextures(1, new int[]{id}, 0);
        }
    }

    private void initPrograms() {
        mPageProgram = createProgram(PAGE_VERTEX_SHADER, PAGE_FRAGMENT_SHADER,
                new String[]{"aPosition", "aNormal", "aTexCoord"});
        mPageMVP = GLES20.glGetUniformLocation(mPageProgram, "uMVP");
        mPageModel = GLES20.glGetUniformLocation(mPageProgram, "uModel");
        mPageScale = GLES20.glGetUniformLocation(mPageProgram, "uScale");
        mPageCameraPos = GLES20.glGetUniformLocation(mPageProgram, "uCameraPos");
        mPageTexture = GLES20.glGetUniformLocation(mPageProgram, "uTexture");

        mFlatProgram = createProgram(FLAT_VERTEX_SHADER, FLAT_FRAGMENT_SHADER,
                new String[]{"aPosition", "aTexCoord"});
        mFlatMVP = GLES20.glGetUniformLocation(mFlatProgram, "uMVP");
        mFlatTexture = GLES20.glGetUniformLocation(mFlatProgram, "uTexture");

        mShadowProgram = createProgram(SHADOW_VERTEX_SHADER, SHADOW_FRAGMENT_SHADER,
                new String[]{"aPosition", "aAlpha"});
        mShadowMVP = GLES20.glGetUniformLocation(mShadowProgram, "uMVP");
    }

    private static int createProgram(String vertexSource, String fragmentSource,
                                     String[] attributes) {
        int vertexShader = compileShader(GLES20.GL_VERTEX_SHADER, vertexSource);
        int fragmentShader = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSource);
        int program = GLES20.glCreateProgram();
        if (program == 0) {
            GLES20.glDeleteShader(vertexShader);
            GLES20.glDeleteShader(fragmentShader);
            throw new RuntimeException("Could not create GL program");
        }
        GLES20.glAttachShader(program, vertexShader);
        GLES20.glAttachShader(program, fragmentShader);
        for (int i = 0; i < attributes.length; i++) {
            GLES20.glBindAttribLocation(program, i, attributes[i]);
        }
        GLES20.glLinkProgram(program);
        int[] status = new int[1];
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0);
        if (status[0] != GLES20.GL_TRUE) {
            String log = GLES20.glGetProgramInfoLog(program);
            GLES20.glDeleteProgram(program);
            GLES20.glDeleteShader(vertexShader);
            GLES20.glDeleteShader(fragmentShader);
            throw new RuntimeException("Could not link GL program: " + log);
        }
        GLES20.glDetachShader(program, vertexShader);
        GLES20.glDetachShader(program, fragmentShader);
        GLES20.glDeleteShader(vertexShader);
        GLES20.glDeleteShader(fragmentShader);
        return program;
    }

    private static int compileShader(int type, String source) {
        int shader = GLES20.glCreateShader(type);
        if (shader == 0) {
            throw new RuntimeException("Could not create GL shader");
        }
        GLES20.glShaderSource(shader, source);
        GLES20.glCompileShader(shader);
        int[] status = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0);
        if (status[0] != GLES20.GL_TRUE) {
            String log = GLES20.glGetShaderInfoLog(shader);
            GLES20.glDeleteShader(shader);
            throw new RuntimeException("Could not compile GL shader: " + log);
        }
        return shader;
    }

    public void release() {
        for (TextureInfo texture : mTextures.values()) {
            deleteTextureId(texture.id);
        }
        mTextures.clear();
        for (Bitmap bitmap : mPendingTextures.values()) {
            if (bitmap != null && !bitmap.isRecycled()) {
                bitmap.recycle();
            }
        }
        mPendingTextures.clear();
        mSurfaceReady = false;
        if (mPageProgram != 0) {
            GLES20.glDeleteProgram(mPageProgram);
            mPageProgram = 0;
        }
        if (mFlatProgram != 0) {
            GLES20.glDeleteProgram(mFlatProgram);
            mFlatProgram = 0;
        }
        if (mShadowProgram != 0) {
            GLES20.glDeleteProgram(mShadowProgram);
            mShadowProgram = 0;
        }
    }

    private static float clamp(float value, float min, float max) {
        if (value < min) {
            return min;
        }
        if (value > max) {
            return max;
        }
        return value;
    }
}
