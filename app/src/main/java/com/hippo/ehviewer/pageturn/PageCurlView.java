package com.hippo.ehviewer.pageturn;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.opengl.GLSurfaceView;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.Log;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.ViewConfiguration;
import android.view.animation.Interpolator;
import android.view.animation.LinearInterpolator;
import android.view.animation.PathInterpolator;
import com.hippo.android.resource.AttrResources;
import com.hippo.ehviewer.R;
import com.hippo.ehviewer.gallery.GalleryProvider2;
import com.hippo.glgallery.GalleryProvider;
import com.hippo.glgallery.GalleryView;
import com.hippo.glview.image.ImageWrapper;
import com.hippo.yorozuya.ResourcesUtils;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.microedition.khronos.egl.EGL10;
import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.egl.EGLDisplay;

/**
 * Clean-room 3D page curl view backed by the gallery provider.
 *
 * This view deliberately does not depend on GalleryView or GLRootView. All
 * provider notifications are received directly through
 * {@link GalleryProvider2.OnPageImageListener} on their original callback
 * thread and are marshalled to the main thread or the single background image
 * conversion thread where appropriate.
 */
public final class PageCurlView extends GLSurfaceView
        implements GalleryProvider2.OnPageImageListener {

    private static final String LOG_TAG = "PageCurlView";

    public interface Listener {
        void onUpdateCurrentIndex(int index);
        void onTapSliderArea();
        void onTapMenuArea();
        void onLongPressPage(int index);
        void onPageCountChanged();
    }

    private static final int TURN_NONE = 0;
    private static final int TURN_NEXT = 1;
    private static final int TURN_PREV = 2;

    private static final int TOUCH_NONE = 0;
    private static final int TOUCH_TAP = 1;
    private static final int TOUCH_DRAG = 2;
    private static final int TOUCH_IGNORE = 3;

    private static final int PAGE_NOT_LOADED = 0;
    private static final int PAGE_REQUESTED = 1;
    private static final int PAGE_READY = 2;
    private static final int PAGE_ERROR = 3;

    private static final int WINDOW_RADIUS = 2;
    // The sheet has wrapped around the spine by the time the geometry
    // progress reaches 0.5; the remaining profiles lie beyond the spine.
    private static final float SHEET_PROGRESS_SCALE = 0.5f;
    private static final int TARGET_MAX_SIZE = 1440;
    private static final int TILE_SIZE = 1024;
    private static final long TURN_DURATION = 350L;
    private static final float SWIPE_COMPLETE_FRACTION = 0.35f;
    private static final float FLING_VELOCITY_THRESHOLD = 500.0f;

    private static final int GLOBAL_LOADING = -1000;
    private static final int GLOBAL_ERROR = -1001;
    private static final int GLOBAL_EMPTY = -1002;

    private static final int PLACEHOLDER_WIDTH = 540;
    private static final int PLACEHOLDER_HEIGHT = 760;

    // Same timing as the gallery's GLProgressView spinner.
    private static final long SPINNER_FRAME_INTERVAL = 40L;
    private static final long SPINNER_ARC_DURATION = 1333L;
    private static final long SPINNER_ROTATION_DURATION = 6665L;
    private static final Interpolator SPINNER_TRIM_START =
            createSpinnerInterpolator(true);
    private static final Interpolator SPINNER_TRIM_END =
            createSpinnerInterpolator(false);

    private static Interpolator createSpinnerInterpolator(boolean start) {
        Path path = new Path();
        if (start) {
            path.moveTo(0.0f, 0.0f);
            path.lineTo(0.5f, 0.0f);
            path.cubicTo(0.7f, 0.0f, 0.6f, 1.0f, 1.0f, 1.0f);
        } else {
            path.moveTo(0.0f, 0.0f);
            path.cubicTo(0.2f, 0.0f, 0.1f, 1.0f, 0.5f, 1.0f);
            path.lineTo(1.0f, 1.0f);
        }
        return new PathInterpolator(path);
    }

    private static final class PageEntry {
        volatile int state = PAGE_NOT_LOADED;
        volatile int token = 0;
        volatile float percent = 0.0f;
        volatile String error;
        // -1 means the indeterminate spinner, otherwise the shown fraction.
        volatile float placeholderPercent = -1.0f;
        volatile boolean placeholderShown = false;
    }

    private final GalleryProvider2 mProvider;
    private final PageCurlRenderer mRenderer;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService mExecutor = Executors.newSingleThreadExecutor();
    private final ConcurrentHashMap<Integer, PageEntry> mPages =
            new ConcurrentHashMap<>();

    private Listener mListener;
    private volatile boolean mDestroyed;

    private int mLayoutMode;
    private volatile int mSize = Integer.MIN_VALUE;
    private int mCurrentPage;
    private volatile int mCenterPage = -1;

    private int mTurn = TURN_NONE;
    private float mTurnProgress = 0.0f;
    private ValueAnimator mAnimator;

    private boolean mGlobalUploaded = false;
    private int mGlobalUploadedKey = Integer.MIN_VALUE;
    private String mGlobalUploadedMessage;

    private final int mBackgroundColor;
    private final int mProgressColor;
    private final int mPageTextColor;
    private final int mPageTextSize;
    private final int mProgressSize;
    private final int mInfoInterval;

    private boolean mPlaceholderAnimationScheduled = false;
    private final Runnable mPlaceholderAnimationRunnable = new Runnable() {
        @Override
        public void run() {
            mPlaceholderAnimationScheduled = false;
            if (mDestroyed) {
                return;
            }
            long now = SystemClock.uptimeMillis();
            boolean any = false;
            if (mSize <= 0) {
                if (mSize == GalleryProvider.STATE_WAIT) {
                    Bitmap bitmap = createLoadingPlaceholderBitmap(-1, -1.0f, now);
                    if (bitmap != null) {
                        queueTexture(GLOBAL_LOADING, bitmap);
                    }
                    any = true;
                }
            } else {
                int current = clampInt(mCurrentPage, 0, mSize - 1);
                int baseKey;
                int sheetKey = -1;
                if (mTurn == TURN_NEXT && current + 1 < mSize) {
                    baseKey = current + 1;
                    sheetKey = current;
                } else if (mTurn == TURN_PREV && current > 0) {
                    baseKey = current;
                    sheetKey = current - 1;
                } else {
                    baseKey = current;
                }
                any |= animateLoadingPlaceholder(baseKey, now);
                if (sheetKey >= 0) {
                    any |= animateLoadingPlaceholder(sheetKey, now);
                }
            }
            if (any) {
                schedulePlaceholderAnimation();
            }
        }
    };

    private final int mTouchSlop;
    private final int mLongPressTimeout;
    private int mTouchState = TOUCH_NONE;
    private float mDownX;
    private float mDownY;
    private int mActivePointerId = -1;
    private int mDragDirectionSign = 0;
    private boolean mLongPressTriggered = false;
    private VelocityTracker mVelocityTracker;

    private final Runnable mLongPressRunnable = new Runnable() {
        @Override
        public void run() {
            if (mDestroyed) {
                return;
            }
            if (mTouchState == TOUCH_TAP && !mLongPressTriggered && mSize > 0) {
                mLongPressTriggered = true;
                mTouchState = TOUCH_IGNORE;
                if (mListener != null) {
                    mListener.onLongPressPage(mCurrentPage);
                }
            }
        }
    };

    /**
     * Prefers an 8-bit color buffer with a 24-bit depth buffer. The default
     * GLSurfaceView configuration uses RGB565 with a 16-bit depth buffer,
     * which can make the curled sheet z-fight with the page below it.
     */
    private static final class ConfigChooser implements GLSurfaceView.EGLConfigChooser {
        @Override
        public EGLConfig chooseConfig(EGL10 egl, EGLDisplay display) {
            EGLConfig config = findConfig(egl, display, 8, 8, 8, 0, 24, 0);
            if (config == null) {
                config = findConfig(egl, display, 5, 6, 5, 0, 16, 0);
            }
            if (config == null) {
                throw new RuntimeException("No suitable EGL config");
            }
            return config;
        }

        private static EGLConfig findConfig(EGL10 egl, EGLDisplay display,
                int red, int green, int blue, int alpha, int depth, int stencil) {
            int[] attribs = {
                    EGL10.EGL_RED_SIZE, red,
                    EGL10.EGL_GREEN_SIZE, green,
                    EGL10.EGL_BLUE_SIZE, blue,
                    EGL10.EGL_ALPHA_SIZE, alpha,
                    EGL10.EGL_DEPTH_SIZE, depth,
                    EGL10.EGL_STENCIL_SIZE, stencil,
                    EGL10.EGL_RENDERABLE_TYPE, 4, // EGL_OPENGL_ES2_BIT
                    EGL10.EGL_NONE,
            };
            int[] count = new int[1];
            if (!egl.eglChooseConfig(display, attribs, null, 0, count) || count[0] <= 0) {
                return null;
            }
            EGLConfig[] configs = new EGLConfig[count[0]];
            if (!egl.eglChooseConfig(display, attribs, configs, count[0], count)) {
                return null;
            }
            for (int i = 0; i < count[0]; i++) {
                EGLConfig config = configs[i];
                if (value(egl, display, config, EGL10.EGL_RED_SIZE) >= red
                        && value(egl, display, config, EGL10.EGL_GREEN_SIZE) >= green
                        && value(egl, display, config, EGL10.EGL_BLUE_SIZE) >= blue
                        && value(egl, display, config, EGL10.EGL_ALPHA_SIZE) >= alpha
                        && value(egl, display, config, EGL10.EGL_DEPTH_SIZE) >= depth
                        && value(egl, display, config, EGL10.EGL_STENCIL_SIZE) >= stencil) {
                    return config;
                }
            }
            return null;
        }

        private static int value(EGL10 egl, EGLDisplay display,
                                 EGLConfig config, int attribute) {
            int[] result = new int[1];
            return egl.eglGetConfigAttrib(display, config, attribute, result)
                    ? result[0] : 0;
        }
    }

    public PageCurlView(Context context, GalleryProvider2 provider,
                        int layoutMode, int startPage, int backgroundColor) {
        super(context);
        mProvider = provider;
        mLayoutMode = sanitizeLayoutMode(layoutMode);
        mCurrentPage = Math.max(0, startPage);
        mBackgroundColor = backgroundColor;
        mProgressColor = ResourcesUtils.getAttrColor(context, R.attr.colorPrimary);
        mPageTextColor = AttrResources.getAttrColor(
                context, android.R.attr.textColorSecondary);
        android.content.res.Resources resources = context.getResources();
        mPageTextSize = resources.getDimensionPixelOffset(
                R.dimen.gallery_page_text_size);
        mProgressSize = resources.getDimensionPixelOffset(
                R.dimen.gallery_progress_size);
        mInfoInterval = resources.getDimensionPixelOffset(
                R.dimen.gallery_page_info_interval);
        mRenderer = new PageCurlRenderer(backgroundColor);
        mRenderer.setContextListener(new PageCurlRenderer.ContextListener() {
            @Override
            public void onGLContextRecreated() {
                mHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        handleGLContextRecreated();
                    }
                });
            }
        });

        setEGLContextClientVersion(2);
        setEGLConfigChooser(new ConfigChooser());
        setPreserveEGLContextOnPause(true);
        setRenderer(mRenderer);
        setRenderMode(GLSurfaceView.RENDERMODE_WHEN_DIRTY);

        ViewConfiguration configuration = ViewConfiguration.get(context);
        mTouchSlop = configuration.getScaledTouchSlop();
        mLongPressTimeout = ViewConfiguration.getLongPressTimeout();
        setFocusable(true);
    }

    public void setListener(Listener listener) {
        mListener = listener;
    }

    public int getCurrentPage() {
        return mCurrentPage;
    }

    @Override
    public void onResume() {
        super.onResume();
        requestRender();
        updateLoadingAnimation();
    }

    @Override
    public void onPause() {
        super.onPause();
        stopPlaceholderAnimation();
    }

    public void setLayoutMode(int layoutMode) {
        int mode = sanitizeLayoutMode(layoutMode);
        if (mode == mLayoutMode) {
            return;
        }
        cancelAnimatorOnly();
        mTurn = TURN_NONE;
        mTurnProgress = 0.0f;
        mLayoutMode = mode;
        publishState();
    }

    public void refreshProviderState() {
        if (!isMainThread()) {
            mHandler.post(new Runnable() {
                @Override
                public void run() {
                    refreshProviderState();
                }
            });
            return;
        }
        refreshData();
    }

    public void pageLeft() {
        startTurn(isRtl());
    }

    public void pageRight() {
        startTurn(!isRtl());
    }

    public void setCurrentPage(final int page) {
        if (!isMainThread()) {
            mHandler.post(new Runnable() {
                @Override
                public void run() {
                    setCurrentPage(page);
                }
            });
            return;
        }
        if (mDestroyed) {
            return;
        }
        int oldPage = mCurrentPage;
        cancelAnimatorOnly();
        mTurn = TURN_NONE;
        mTurnProgress = 0.0f;
        if (mSize > 0) {
            mCurrentPage = clampInt(page, 0, mSize - 1);
            mCenterPage = mCurrentPage;
            ensureWindowLoaded();
        } else {
            mCurrentPage = Math.max(0, page);
        }
        publishState();
        if (mCurrentPage != oldPage && mListener != null) {
            mListener.onUpdateCurrentIndex(mCurrentPage);
        }
    }

    public void refreshPage(final int index) {
        if (!isMainThread()) {
            mHandler.post(new Runnable() {
                @Override
                public void run() {
                    refreshPage(index);
                }
            });
            return;
        }
        if (mDestroyed || mSize <= 0 || index < 0 || index >= mSize) {
            return;
        }
        int center = mCenterPage;
        if (center < 0 || Math.abs(index - center) > WINDOW_RADIUS) {
            return;
        }
        PageEntry entry = mPages.get(index);
        if (entry == null) {
            entry = new PageEntry();
            mPages.put(index, entry);
        }
        mProvider.removeCache(index);
        startRequest(index, entry, true);
        publishState();
    }

    public void destroy() {
        if (mDestroyed) {
            return;
        }
        mDestroyed = true;
        removeLongPressCallback();
        mPlaceholderAnimationScheduled = false;
        mHandler.removeCallbacksAndMessages(null);
        cancelAnimatorOnly();
        recycleVelocityTracker();
        mExecutor.shutdown();
        mProvider.setOnPageImageListener(null);
        mListener = null;
        queueEvent(new Runnable() {
            @Override
            public void run() {
                mRenderer.release();
            }
        });
    }

    // ---------------------------------------------------------------------
    // GalleryProvider2.OnPageImageListener
    // ---------------------------------------------------------------------

    @Override
    public void onDataChanged() {
        if (mDestroyed) {
            return;
        }
        mHandler.post(new Runnable() {
            @Override
            public void run() {
                refreshData();
            }
        });
    }

    @Override
    public void onDataChanged(final int index) {
        if (mDestroyed) {
            return;
        }
        mHandler.post(new Runnable() {
            @Override
            public void run() {
                handleDataChanged(index);
            }
        });
    }

    @Override
    public void onPageWait(final int index) {
        if (mDestroyed) {
            return;
        }
        mHandler.post(new Runnable() {
            @Override
            public void run() {
                handlePageWait(index);
            }
        });
    }

    @Override
    public void onPagePercent(final int index, final float percent) {
        if (mDestroyed) {
            return;
        }
        final PageEntry entry = mPages.get(index);
        if (entry == null || entry.state != PAGE_REQUESTED) {
            return;
        }
        final float value = clamp(percent, 0.0f, 1.0f);
        entry.percent = value;
        float shown = entry.placeholderPercent;
        if (shown < 0.0f || value - shown >= 0.02f
                || (value >= 1.0f && shown < 1.0f)) {
            final int token = entry.token;
            mHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (mDestroyed) {
                        return;
                    }
                    PageEntry current = mPages.get(index);
                    if (current != entry || current.token != token
                            || current.state != PAGE_REQUESTED) {
                        return;
                    }
                    if (current.placeholderPercent >= 0.0f
                            && (value <= current.placeholderPercent
                            || value - current.placeholderPercent < 0.02f)) {
                        return;
                    }
                    uploadLoadingPlaceholder(index, current, value);
                }
            });
        }
    }

    @Override
    public void onPageSucceed(final int index, ImageWrapper image) {
        if (mDestroyed || image == null) {
            return;
        }
        int center = mCenterPage;
        if (center < 0 || Math.abs(index - center) > WINDOW_RADIUS) {
            return;
        }
        final PageEntry entry = mPages.get(index);
        if (entry == null || entry.state != PAGE_REQUESTED) {
            return;
        }
        final int token = entry.token;
        if (!image.obtain()) {
            mHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (mDestroyed) {
                        return;
                    }
                    PageEntry current = mPages.get(index);
                    if (current != entry || current.token != token
                            || current.state != PAGE_REQUESTED) {
                        return;
                    }
                    mProvider.removeCache(index);
                    PageEntry replacement = new PageEntry();
                    mPages.put(index, replacement);
                    startRequest(index, replacement, false);
                }
            });
            return;
        }
        try {
            mExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    convertAndDeliver(index, entry, token, image);
                }
            });
        } catch (RuntimeException e) {
            image.release();
        }
    }

    @Override
    public void onPageFailed(final int index, final String error) {
        if (mDestroyed) {
            return;
        }
        final PageEntry entry = mPages.get(index);
        if (entry == null || entry.state == PAGE_READY) {
            return;
        }
        entry.state = PAGE_ERROR;
        entry.error = error;
        entry.placeholderPercent = -1.0f;
        entry.placeholderShown = false;
        mHandler.post(new Runnable() {
            @Override
            public void run() {
                if (mDestroyed) {
                    return;
                }
                PageEntry current = mPages.get(index);
                if (current != entry || current.state != PAGE_ERROR) {
                    return;
                }
                uploadErrorPlaceholder(index, current);
                publishState();
            }
        });
    }

    // ---------------------------------------------------------------------
    // Provider data / window management
    // ---------------------------------------------------------------------

    private void refreshData() {
        if (mDestroyed) {
            return;
        }
        int newSize = mProvider.size();
        int oldSize = mSize;
        int oldCenter = mCenterPage;
        mSize = newSize;
        if (newSize > 0) {
            resetGlobalUpload();
            int clamped = clampInt(mCurrentPage, 0, newSize - 1);
            boolean currentChanged = clamped != mCurrentPage || oldCenter != clamped;
            boolean sizeChanged = newSize != oldSize;
            if (oldSize <= 0 || currentChanged || sizeChanged) {
                cancelAnimatorOnly();
                mTurn = TURN_NONE;
                mTurnProgress = 0.0f;
            }
            mCurrentPage = clamped;
            mCenterPage = clamped;
            ensureWindowLoaded();
            publishState();
            if (sizeChanged && mListener != null) {
                mListener.onPageCountChanged();
            }
            if (currentChanged && mListener != null) {
                mListener.onUpdateCurrentIndex(clamped);
            }
        } else {
            cancelAnimatorOnly();
            mTurn = TURN_NONE;
            mTurnProgress = 0.0f;
            mCenterPage = -1;
            updateGlobalPlaceholder();
            publishState();
            if (oldSize != newSize && mListener != null) {
                mListener.onPageCountChanged();
            }
        }
    }

    private void handleDataChanged(int index) {
        if (mDestroyed || mSize <= 0 || index < 0 || index >= mSize) {
            return;
        }
        int center = mCenterPage;
        if (center < 0 || Math.abs(index - center) > WINDOW_RADIUS) {
            return;
        }
        PageEntry entry = mPages.get(index);
        if (entry == null) {
            return;
        }
        if (entry.state == PAGE_NOT_LOADED || entry.state == PAGE_ERROR) {
            startRequest(index, entry, false);
        } else if (entry.state == PAGE_REQUESTED) {
            // EhGalleryProvider reports a finished download through
            // notifyDataChanged(index). Requesting the page again lets the
            // provider hand out the cached image or queue it for decoding.
            // Do not reset the entry here so the placeholder, progress and
            // request token stay intact.
            mProvider.request(index);
        }
    }

    private void handlePageWait(int index) {
        if (mDestroyed || mSize <= 0 || index < 0 || index >= mSize) {
            return;
        }
        int center = mCenterPage;
        if (center < 0 || Math.abs(index - center) > WINDOW_RADIUS) {
            return;
        }
        PageEntry entry = mPages.get(index);
        // A wait notification normally follows our own request, which has
        // already moved the entry to PAGE_REQUESTED and bumped its token.
        // Bumping the token again here would discard an image that arrives
        // before this runnable is processed.
        if (entry == null || entry.state == PAGE_REQUESTED) {
            return;
        }
        entry.state = PAGE_REQUESTED;
        entry.token++;
        entry.percent = 0.0f;
        entry.error = null;
        entry.placeholderPercent = -1.0f;
        entry.placeholderShown = false;
        uploadLoadingPlaceholder(index, entry, -1.0f);
        publishState();
    }

    private void handleGLContextRecreated() {
        if (mDestroyed) {
            return;
        }
        cancelAnimatorOnly();
        mTurn = TURN_NONE;
        mTurnProgress = 0.0f;
        Iterator<Map.Entry<Integer, PageEntry>> iterator =
                mPages.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<Integer, PageEntry> item = iterator.next();
            int key = item.getKey();
            if (item.getValue().state == PAGE_REQUESTED) {
                mProvider.cancelRequest(key);
            }
            iterator.remove();
        }
        resetGlobalUpload();
        if (mSize > 0) {
            int clamped = clampInt(mCurrentPage, 0, mSize - 1);
            boolean changed = clamped != mCurrentPage || mCenterPage != clamped;
            mCurrentPage = clamped;
            mCenterPage = clamped;
            ensureWindowLoaded();
            publishState();
            if (changed && mListener != null) {
                mListener.onUpdateCurrentIndex(clamped);
            }
        } else {
            mCenterPage = -1;
            updateGlobalPlaceholder();
            publishState();
        }
    }

    private void ensureWindowLoaded() {
        if (mSize <= 0) {
            return;
        }
        int center = mCenterPage;
        if (center < 0) {
            return;
        }
        int low = Math.max(0, center - WINDOW_RADIUS);
        int high = Math.min(mSize - 1, center + WINDOW_RADIUS);

        Iterator<Map.Entry<Integer, PageEntry>> iterator =
                mPages.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<Integer, PageEntry> item = iterator.next();
            int index = item.getKey();
            if (index < low || index > high) {
                PageEntry entry = item.getValue();
                iterator.remove();
                if (entry.state == PAGE_REQUESTED) {
                    mProvider.cancelRequest(index);
                }
            }
        }

        for (int i = low; i <= high; i++) {
            PageEntry entry = mPages.get(i);
            if (entry == null) {
                entry = new PageEntry();
                mPages.put(i, entry);
            }
            if (entry.state == PAGE_NOT_LOADED) {
                startRequest(i, entry, false);
            }
        }
    }

    private void startRequest(int index, PageEntry entry, boolean force) {
        entry.state = PAGE_REQUESTED;
        entry.token++;
        entry.percent = 0.0f;
        entry.error = null;
        entry.placeholderPercent = -1.0f;
        entry.placeholderShown = false;
        uploadLoadingPlaceholder(index, entry, -1.0f);
        if (force) {
            mProvider.forceRequest(index);
        } else {
            mProvider.request(index);
        }
    }

    private void uploadLoadingPlaceholder(int index, PageEntry entry, float percent) {
        if (mDestroyed || mPages.get(index) != entry) {
            return;
        }
        entry.placeholderPercent = percent;
        Bitmap bitmap = createLoadingPlaceholderBitmap(
                index, percent, SystemClock.uptimeMillis());
        if (bitmap != null) {
            entry.placeholderShown = true;
            queueTexture(index, bitmap);
        }
        updateLoadingAnimation();
    }

    private void uploadErrorPlaceholder(int index, PageEntry entry) {
        if (mDestroyed || mPages.get(index) != entry) {
            return;
        }
        entry.placeholderPercent = -1.0f;
        Bitmap bitmap = createMessagePlaceholderBitmap(index, buildErrorText(entry.error));
        if (bitmap != null) {
            entry.placeholderShown = true;
            queueTexture(index, bitmap);
        }
        updateLoadingAnimation();
    }

    private void updateGlobalPlaceholder() {
        if (mDestroyed || mSize > 0) {
            return;
        }
        int key;
        String message;
        if (mSize == GalleryProvider.STATE_WAIT) {
            key = GLOBAL_LOADING;
            message = getString(R.string.page_curl_loading);
        } else if (mSize == GalleryProvider.STATE_ERROR) {
            key = GLOBAL_ERROR;
            String error = mProvider.getError();
            if (TextUtils.isEmpty(error)) {
                error = getString(R.string.page_curl_unknown_error);
            }
            message = buildErrorText(error);
        } else {
            key = GLOBAL_EMPTY;
            message = getString(R.string.error_empty);
        }
        if (!mGlobalUploaded || key != mGlobalUploadedKey
                || !TextUtils.equals(message, mGlobalUploadedMessage)) {
            Bitmap bitmap = key == GLOBAL_LOADING
                    ? createLoadingPlaceholderBitmap(-1, -1.0f, SystemClock.uptimeMillis())
                    : createMessagePlaceholderBitmap(-1, message);
            if (bitmap != null) {
                mGlobalUploaded = true;
                mGlobalUploadedKey = key;
                mGlobalUploadedMessage = message;
                queueTexture(key, bitmap);
            }
        }
    }

    private void resetGlobalUpload() {
        mGlobalUploaded = false;
        mGlobalUploadedKey = Integer.MIN_VALUE;
        mGlobalUploadedMessage = null;
    }

    // ---------------------------------------------------------------------
    // Render state / animation
    // ---------------------------------------------------------------------

    private void queueTexture(final int key, final Bitmap bitmap) {
        if (bitmap == null) {
            return;
        }
        if (mDestroyed) {
            if (!bitmap.isRecycled()) {
                bitmap.recycle();
            }
            return;
        }
        queueEvent(new Runnable() {
            @Override
            public void run() {
                if (mDestroyed) {
                    if (!bitmap.isRecycled()) {
                        bitmap.recycle();
                    }
                    return;
                }
                mRenderer.setTexture(key, bitmap);
                requestRender();
            }
        });
    }

    private void publishState() {
        if (mDestroyed) {
            return;
        }
        final PageCurlRenderer.RenderState state =
                new PageCurlRenderer.RenderState();
        state.hingeRight = isRtl();
        if (mSize <= 0) {
            state.baseIndex = globalKeyForSize(mSize);
            state.sheetIndex = -1;
            state.progress = 0.0f;
            state.centerIndex = -1;
        } else {
            int current = clampInt(mCurrentPage, 0, mSize - 1);
            int center = mCenterPage >= 0
                    ? clampInt(mCenterPage, 0, mSize - 1) : current;
            state.centerIndex = center;
            if (mTurn == TURN_NEXT && current + 1 < mSize) {
                state.baseIndex = current + 1;
                state.sheetIndex = current;
                state.progress = clamp(mTurnProgress, 0.0f, 1.0f)
                        * SHEET_PROGRESS_SCALE;
            } else if (mTurn == TURN_PREV && current > 0) {
                state.baseIndex = current;
                state.sheetIndex = current - 1;
                state.progress = (1.0f - clamp(mTurnProgress, 0.0f, 1.0f))
                        * SHEET_PROGRESS_SCALE;
            } else {
                state.baseIndex = current;
                state.sheetIndex = -1;
                state.progress = 0.0f;
            }
        }
        queueEvent(new Runnable() {
            @Override
            public void run() {
                if (mDestroyed) {
                    return;
                }
                mRenderer.setRenderState(state);
                requestRender();
            }
        });
        updateLoadingAnimation();
    }

    private void updateLoadingAnimation() {
        if (mDestroyed) {
            stopPlaceholderAnimation();
            return;
        }
        if (hasIndeterminateLoadingPlaceholder()) {
            schedulePlaceholderAnimation();
        } else {
            stopPlaceholderAnimation();
        }
    }

    private void schedulePlaceholderAnimation() {
        if (!mPlaceholderAnimationScheduled && !mDestroyed) {
            mPlaceholderAnimationScheduled = true;
            mHandler.postDelayed(mPlaceholderAnimationRunnable, SPINNER_FRAME_INTERVAL);
        }
    }

    private void stopPlaceholderAnimation() {
        if (mPlaceholderAnimationScheduled) {
            mPlaceholderAnimationScheduled = false;
            mHandler.removeCallbacks(mPlaceholderAnimationRunnable);
        }
    }

    private boolean hasIndeterminateLoadingPlaceholder() {
        if (mSize <= 0) {
            return mSize == GalleryProvider.STATE_WAIT && mGlobalUploaded;
        }
        int current = clampInt(mCurrentPage, 0, mSize - 1);
        if (mTurn == TURN_NEXT && current + 1 < mSize) {
            return isIndeterminateLoading(current)
                    || isIndeterminateLoading(current + 1);
        } else if (mTurn == TURN_PREV && current > 0) {
            return isIndeterminateLoading(current)
                    || isIndeterminateLoading(current - 1);
        }
        return isIndeterminateLoading(current);
    }

    private boolean isIndeterminateLoading(int index) {
        PageEntry entry = mPages.get(index);
        return entry != null && entry.state == PAGE_REQUESTED
                && entry.placeholderPercent < 0.0f;
    }

    private boolean animateLoadingPlaceholder(int key, long now) {
        if (key < 0) {
            return false;
        }
        PageEntry entry = mPages.get(key);
        if (entry == null || entry.state != PAGE_REQUESTED
                || entry.placeholderPercent >= 0.0f) {
            return false;
        }
        Bitmap bitmap = createLoadingPlaceholderBitmap(key, -1.0f, now);
        if (bitmap != null) {
            entry.placeholderShown = true;
            queueTexture(key, bitmap);
        }
        return true;
    }

    private int globalKeyForSize(int size) {
        if (size == GalleryProvider.STATE_ERROR) {
            return GLOBAL_ERROR;
        }
        if (size == 0) {
            return GLOBAL_EMPTY;
        }
        return GLOBAL_LOADING;
    }

    private void startTurn(boolean next) {
        if (mDestroyed || mSize <= 0 || mTurn != TURN_NONE || mAnimator != null) {
            return;
        }
        int target = next ? mCurrentPage + 1 : mCurrentPage - 1;
        if (target < 0 || target >= mSize) {
            return;
        }
        mTurn = next ? TURN_NEXT : TURN_PREV;
        mTurnProgress = 0.0f;
        publishState();
        animateTurnTo(1.0f);
    }

    private void animateTurnTo(final float target) {
        cancelAnimatorOnly();
        final float from = mTurnProgress;
        long duration = Math.max(80L,
                (long) (TURN_DURATION * Math.abs(target - from)));
        final ValueAnimator animation = ValueAnimator.ofFloat(from, target);
        animation.setDuration(duration);
        animation.setInterpolator(new LinearInterpolator());
        animation.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animator) {
                if (mAnimator != animation) {
                    return;
                }
                mTurnProgress = (Float) animator.getAnimatedValue();
                publishState();
            }
        });
        animation.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animator) {
                if (mAnimator != animation) {
                    return;
                }
                mAnimator = null;
                if (target >= 1.0f - 0.0001f) {
                    commitTurn();
                } else {
                    cancelTurn();
                }
            }
        });
        mAnimator = animation;
        animation.start();
    }

    private void cancelAnimatorOnly() {
        if (mAnimator != null) {
            ValueAnimator old = mAnimator;
            mAnimator = null;
            old.cancel();
        }
    }

    private void commitTurn() {
        int old = mCurrentPage;
        if (mTurn == TURN_NEXT) {
            mCurrentPage = Math.min(mSize - 1, old + 1);
        } else if (mTurn == TURN_PREV) {
            mCurrentPage = Math.max(0, old - 1);
        }
        mTurn = TURN_NONE;
        mTurnProgress = 0.0f;
        mAnimator = null;
        if (mSize > 0) {
            mCurrentPage = clampInt(mCurrentPage, 0, mSize - 1);
            mCenterPage = mCurrentPage;
            ensureWindowLoaded();
        } else {
            mCenterPage = -1;
        }
        publishState();
        if (mCurrentPage != old && mListener != null) {
            mListener.onUpdateCurrentIndex(mCurrentPage);
        }
    }

    private void cancelTurn() {
        mTurn = TURN_NONE;
        mTurnProgress = 0.0f;
        mAnimator = null;
        publishState();
    }

    private void bounceTurnBack() {
        if (mTurn != TURN_NONE && mSize > 0) {
            animateTurnTo(0.0f);
        } else {
            mTurn = TURN_NONE;
            mTurnProgress = 0.0f;
            publishState();
        }
    }

    private int sanitizeLayoutMode(int layoutMode) {
        return layoutMode == GalleryView.LAYOUT_RIGHT_TO_LEFT
                ? GalleryView.LAYOUT_RIGHT_TO_LEFT
                : GalleryView.LAYOUT_LEFT_TO_RIGHT;
    }

    private boolean isRtl() {
        return mLayoutMode == GalleryView.LAYOUT_RIGHT_TO_LEFT;
    }

    private int nextSign() {
        return isRtl() ? 1 : -1;
    }

    private static boolean isMainThread() {
        return Looper.myLooper() == Looper.getMainLooper();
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

    private static int clampInt(int value, int min, int max) {
        if (value < min) {
            return min;
        }
        if (value > max) {
            return max;
        }
        return value;
    }

    private String getString(int resId) {
        Context context = getContext();
        return context != null ? context.getString(resId) : "";
    }

    // ---------------------------------------------------------------------
    // Image conversion and placeholders
    // ---------------------------------------------------------------------

    private void convertAndDeliver(int index, PageEntry entry, int token,
                                   ImageWrapper image) {
        Bitmap bitmap = null;
        boolean failed = false;
        try {
            bitmap = convertImage(image);
            if (bitmap == null) {
                failed = true;
            }
        } catch (OutOfMemoryError e) {
            Log.w(LOG_TAG, "Out of memory converting page " + index, e);
            failed = true;
        } catch (RuntimeException e) {
            Log.w(LOG_TAG, "Failed to convert page " + index, e);
            failed = true;
        } finally {
            image.release();
        }

        final boolean isFailure = failed;
        final String error;
        if (isFailure) {
            error = getString(R.string.page_curl_unknown_error);
            if (bitmap == null) {
                bitmap = createMessagePlaceholderBitmap(index, buildErrorText(error));
            }
        } else {
            error = null;
        }
        final Bitmap result = bitmap;
        mHandler.post(new Runnable() {
            @Override
            public void run() {
                onImageConverted(index, entry, token, result, isFailure, error);
            }
        });
    }

    private Bitmap convertImage(ImageWrapper image) {
        int srcW = image.getWidth();
        int srcH = image.getHeight();
        if (srcW <= 0 || srcH <= 0) {
            return null;
        }
        int maxDim = Math.max(srcW, srcH);
        float scale = maxDim > TARGET_MAX_SIZE
                ? TARGET_MAX_SIZE / (float) maxDim : 1.0f;
        int dstW = Math.max(1, Math.round(srcW * scale));
        int dstH = Math.max(1, Math.round(srcH * scale));
        Bitmap dst = Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888);
        try {
            dst.eraseColor(Color.BLACK);
            if (maxDim <= TARGET_MAX_SIZE) {
                image.render(0, 0, dst, 0, 0, srcW, srcH, true, Color.BLACK);
            } else if (maxDim <= 2048) {
                Bitmap full = Bitmap.createBitmap(srcW, srcH,
                        Bitmap.Config.ARGB_8888);
                try {
                    full.eraseColor(Color.BLACK);
                    image.render(0, 0, full, 0, 0, srcW, srcH, true, Color.BLACK);
                    Canvas canvas = new Canvas(dst);
                    Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
                    canvas.drawBitmap(full, null, new Rect(0, 0, dstW, dstH), paint);
                } finally {
                    full.recycle();
                }
            } else {
                Canvas canvas = new Canvas(dst);
                Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
                Rect srcRect = new Rect();
                RectF dstRect = new RectF();
                for (int sy = 0; sy < srcH; sy += TILE_SIZE) {
                    int tileH = Math.min(TILE_SIZE + 1, srcH - sy);
                    for (int sx = 0; sx < srcW; sx += TILE_SIZE) {
                        int tileW = Math.min(TILE_SIZE + 1, srcW - sx);
                        Bitmap tile = Bitmap.createBitmap(tileW, tileH,
                                Bitmap.Config.ARGB_8888);
                        try {
                            tile.eraseColor(Color.BLACK);
                            image.render(sx, sy, tile, 0, 0, tileW, tileH,
                                    true, Color.BLACK);
                            srcRect.set(0, 0, tileW, tileH);
                            dstRect.set(
                                    sx * (float) dstW / srcW,
                                    sy * (float) dstH / srcH,
                                    (sx + tileW) * (float) dstW / srcW,
                                    (sy + tileH) * (float) dstH / srcH);
                            canvas.drawBitmap(tile, srcRect, dstRect, paint);
                        } finally {
                            tile.recycle();
                        }
                    }
                }
            }
            return dst;
        } catch (RuntimeException | OutOfMemoryError e) {
            dst.recycle();
            throw e;
        }
    }

    private void onImageConverted(int index, PageEntry entry, int token,
                                  Bitmap bitmap, boolean failure, String error) {
        if (mDestroyed) {
            recycleBitmap(bitmap);
            return;
        }
        PageEntry current = mPages.get(index);
        if (current != entry || current.token != token
                || current.state != PAGE_REQUESTED) {
            recycleBitmap(bitmap);
            return;
        }
        if (failure) {
            current.state = PAGE_ERROR;
            current.error = error;
            current.placeholderPercent = -1.0f;
            if (bitmap != null) {
                current.placeholderShown = true;
                queueTexture(index, bitmap);
            } else {
                uploadErrorPlaceholder(index, current);
            }
        } else if (bitmap == null) {
            current.state = PAGE_ERROR;
            current.error = error != null ? error
                    : getString(R.string.page_curl_unknown_error);
            uploadErrorPlaceholder(index, current);
        } else {
            current.state = PAGE_READY;
            current.error = null;
            current.placeholderShown = false;
            queueTexture(index, bitmap);
        }
        updateLoadingAnimation();
    }

    private static void recycleBitmap(Bitmap bitmap) {
        if (bitmap != null && !bitmap.isRecycled()) {
            bitmap.recycle();
        }
    }

    /**
     * Converts screen pixel sizes to placeholder bitmap pixels so that the
     * rendered placeholder matches the original gallery page at the current
     * display size.
     */
    private float getPlaceholderScale() {
        int width = getWidth();
        int height = getHeight();
        if (width <= 0 || height <= 0) {
            return 1.0f;
        }
        float pageAspect = PLACEHOLDER_WIDTH / (float) PLACEHOLDER_HEIGHT;
        float viewAspect = width / (float) height;
        float displayWidth = pageAspect <= viewAspect
                ? height * pageAspect : width;
        if (displayWidth <= 0.0f) {
            return 1.0f;
        }
        return clamp(PLACEHOLDER_WIDTH / displayWidth, 0.25f, 2.0f);
    }

    /**
     * Loading page in the same style as the original gallery page: centred
     * page number above the circular progress ring. When {@code percent} is
     * negative the ring is the indeterminate spinner.
     */
    private Bitmap createLoadingPlaceholderBitmap(int pageIndex, float percent,
                                                  long timeMillis) {
        Bitmap bitmap = null;
        try {
            bitmap = Bitmap.createBitmap(PLACEHOLDER_WIDTH, PLACEHOLDER_HEIGHT,
                    Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bitmap);
            canvas.drawColor(mBackgroundColor);

            float scale = getPlaceholderScale();
            float progressSize = mProgressSize * scale;
            float interval = mInfoInterval * scale;
            Paint pagePaint = null;
            float pageHeight = 0.0f;
            if (pageIndex >= 0) {
                pagePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
                pagePaint.setColor(mPageTextColor);
                pagePaint.setTextSize(mPageTextSize * scale);
                pagePaint.setTextAlign(Paint.Align.CENTER);
                pagePaint.setTypeface(Typeface.DEFAULT);
                Paint.FontMetricsInt fmi = pagePaint.getFontMetricsInt();
                pageHeight = fmi.bottom - fmi.top;
            }

            float blockHeight = progressSize
                    + (pageIndex >= 0 ? pageHeight + interval : 0.0f);
            float top = (PLACEHOLDER_HEIGHT - blockHeight) * 0.5f;
            if (pageIndex >= 0) {
                float baseline = top - pagePaint.getFontMetricsInt().top;
                canvas.drawText(String.valueOf(pageIndex + 1),
                        PLACEHOLDER_WIDTH * 0.5f, baseline, pagePaint);
                top += pageHeight + interval;
            }

            float cx = PLACEHOLDER_WIDTH * 0.5f;
            float cy = top + progressSize * 0.5f;
            float radius = progressSize * 19.0f / 48.0f;
            float stroke = progressSize / 12.0f;
            float startAngle;
            float sweepAngle;
            if (percent < 0.0f) {
                float arcT = (timeMillis % SPINNER_ARC_DURATION)
                        / (float) SPINNER_ARC_DURATION;
                float rotT = (timeMillis % SPINNER_ROTATION_DURATION)
                        / (float) SPINNER_ROTATION_DURATION;
                float trimStart = SPINNER_TRIM_START.getInterpolation(arcT) * 0.75f;
                float trimEnd = SPINNER_TRIM_END.getInterpolation(arcT) * 0.75f;
                float trimOffset = arcT * 0.25f;
                float rotation = rotT * 720.0f;
                startAngle = (trimStart + trimOffset) * 360.0f - 90.0f + rotation;
                sweepAngle = Math.max(12.0f, (trimEnd - trimStart) * 360.0f);
            } else {
                startAngle = -90.0f;
                sweepAngle = Math.max(12.0f, clamp(percent, 0.0f, 1.0f) * 360.0f);
            }

            Paint arcPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            arcPaint.setStyle(Paint.Style.STROKE);
            arcPaint.setStrokeWidth(stroke);
            arcPaint.setStrokeCap(Paint.Cap.BUTT);
            arcPaint.setColor(mProgressColor);
            RectF oval = new RectF(cx - radius, cy - radius, cx + radius, cy + radius);
            canvas.drawArc(oval, startAngle, sweepAngle, false, arcPaint);
            return bitmap;
        } catch (OutOfMemoryError | RuntimeException e) {
            Log.w(LOG_TAG, "Failed to create loading placeholder", e);
            recycleBitmap(bitmap);
            return null;
        }
    }

    private Bitmap createMessagePlaceholderBitmap(int pageIndex, String message) {
        Bitmap bitmap = null;
        try {
            bitmap = Bitmap.createBitmap(PLACEHOLDER_WIDTH, PLACEHOLDER_HEIGHT,
                    Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bitmap);
            canvas.drawColor(mBackgroundColor);

            float scale = getPlaceholderScale();
            if (pageIndex >= 0) {
                Paint pagePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
                pagePaint.setColor(mPageTextColor);
                pagePaint.setTextSize(26.0f * scale);
                pagePaint.setTextAlign(Paint.Align.CENTER);
                canvas.drawText(String.valueOf(pageIndex + 1),
                        PLACEHOLDER_WIDTH * 0.5f, 64.0f * scale, pagePaint);
            }

            TextPaint textPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
            textPaint.setColor(mPageTextColor);
            textPaint.setTextSize(26.0f * scale);
            textPaint.setTextAlign(Paint.Align.CENTER);
            float margin = 40.0f * scale;
            StaticLayout layout = new StaticLayout(
                    message != null ? message : "", textPaint,
                    (int) Math.max(1.0f, PLACEHOLDER_WIDTH - margin * 2.0f),
                    Layout.Alignment.ALIGN_CENTER, 1.15f, 0.0f, true);
            float top = (PLACEHOLDER_HEIGHT - layout.getHeight()) * 0.5f;
            if (top < 110.0f * scale) {
                top = 110.0f * scale;
            }
            canvas.save();
            canvas.translate(margin, top);
            layout.draw(canvas);
            canvas.restore();
            return bitmap;
        } catch (OutOfMemoryError | RuntimeException e) {
            Log.w(LOG_TAG, "Failed to create placeholder", e);
            recycleBitmap(bitmap);
            return null;
        }
    }

    private String buildErrorText(String error) {
        String message = TextUtils.isEmpty(error)
                ? getString(R.string.page_curl_load_failed) : error;
        return message + "\n" + getString(R.string.page_curl_tap_to_retry);
    }

    // ---------------------------------------------------------------------
    // Touch handling
    // ---------------------------------------------------------------------

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (mDestroyed) {
            return false;
        }
        int action = event.getActionMasked();
        switch (action) {
            case MotionEvent.ACTION_DOWN:
                return handleTouchDown(event);
            case MotionEvent.ACTION_POINTER_DOWN:
                removeLongPressCallback();
                if (mTouchState == TOUCH_DRAG) {
                    mTouchState = TOUCH_IGNORE;
                    bounceTurnBack();
                } else if (mTouchState == TOUCH_TAP) {
                    mTouchState = TOUCH_IGNORE;
                }
                return true;
            case MotionEvent.ACTION_MOVE:
                handleTouchMove(event);
                return true;
            case MotionEvent.ACTION_UP:
                handleTouchUp(event);
                return true;
            case MotionEvent.ACTION_CANCEL:
                removeLongPressCallback();
                if (mTouchState == TOUCH_DRAG) {
                    mTouchState = TOUCH_NONE;
                    bounceTurnBack();
                } else {
                    mTouchState = TOUCH_NONE;
                }
                recycleVelocityTracker();
                mActivePointerId = -1;
                return true;
            case MotionEvent.ACTION_POINTER_UP:
                return true;
            default:
                return true;
        }
    }

    private boolean handleTouchDown(MotionEvent event) {
        removeLongPressCallback();
        recycleVelocityTracker();
        mVelocityTracker = VelocityTracker.obtain();
        mVelocityTracker.addMovement(event);
        mDownX = event.getX();
        mDownY = event.getY();
        mActivePointerId = event.getPointerId(0);
        mLongPressTriggered = false;
        mDragDirectionSign = 0;
        if (mAnimator != null || mTurn != TURN_NONE || mSize <= 0) {
            mTouchState = TOUCH_IGNORE;
            return true;
        }
        mTouchState = TOUCH_TAP;
        mHandler.postDelayed(mLongPressRunnable, mLongPressTimeout);
        return true;
    }

    private void handleTouchMove(MotionEvent event) {
        if (mVelocityTracker != null) {
            mVelocityTracker.addMovement(event);
        }
        if (mTouchState == TOUCH_NONE || mTouchState == TOUCH_IGNORE) {
            return;
        }
        if (mTouchState == TOUCH_TAP) {
            float dx = event.getX() - mDownX;
            float dy = event.getY() - mDownY;
            if (Math.abs(dx) <= mTouchSlop && Math.abs(dy) <= mTouchSlop) {
                return;
            }
            removeLongPressCallback();
            if (Math.abs(dx) <= Math.abs(dy)) {
                mTouchState = TOUCH_IGNORE;
                return;
            }
            int sign = dx > 0 ? 1 : -1;
            boolean next = sign == nextSign();
            int target = next ? mCurrentPage + 1 : mCurrentPage - 1;
            if (target < 0 || target >= mSize) {
                mTouchState = TOUCH_IGNORE;
                return;
            }
            mDragDirectionSign = sign;
            mTurn = next ? TURN_NEXT : TURN_PREV;
            mTurnProgress = 0.0f;
            mTouchState = TOUCH_DRAG;
            publishState();
        }
        if (mTouchState == TOUCH_DRAG) {
            int width = getWidth();
            if (width <= 0) {
                return;
            }
            float dx = event.getX() - mDownX;
            mTurnProgress = clamp(Math.abs(dx) / width, 0.0f, 1.0f);
            publishState();
        }
    }

    private void handleTouchUp(MotionEvent event) {
        if (mVelocityTracker != null) {
            mVelocityTracker.addMovement(event);
        }
        removeLongPressCallback();
        if (mTouchState == TOUCH_DRAG) {
            float progress = mTurnProgress;
            float vx = 0.0f;
            if (mVelocityTracker != null) {
                mVelocityTracker.computeCurrentVelocity(1000);
                vx = mVelocityTracker.getXVelocity(mActivePointerId);
            }
            boolean finish = progress >= SWIPE_COMPLETE_FRACTION
                    || vx * mDragDirectionSign > FLING_VELOCITY_THRESHOLD;
            mTouchState = TOUCH_NONE;
            animateTurnTo(finish ? 1.0f : 0.0f);
        } else if (mTouchState == TOUCH_TAP) {
            mTouchState = TOUCH_NONE;
            if (!mLongPressTriggered) {
                handleTap(event.getX(), event.getY());
            }
        } else {
            mTouchState = TOUCH_NONE;
        }
        recycleVelocityTracker();
        mActivePointerId = -1;
    }

    private void handleTap(float x, float y) {
        if (mSize <= 0) {
            return;
        }
        if (isTapOnCurrentErrorText(x, y)) {
            refreshPage(mCurrentPage);
            return;
        }
        int width = getWidth();
        int height = getHeight();
        if (width <= 0 || height <= 0) {
            return;
        }
        float third = width / 3.0f;
        float twoThirds = width * 2.0f / 3.0f;
        if (x >= third && x <= twoThirds) {
            if (mListener != null) {
                if (y >= height * 0.5f) {
                    mListener.onTapSliderArea();
                } else {
                    mListener.onTapMenuArea();
                }
            }
        } else if (x < third) {
            pageLeft();
        } else {
            pageRight();
        }
    }

    private boolean isTapOnCurrentErrorText(float x, float y) {
        if (mSize <= 0) {
            return false;
        }
        PageEntry entry = mPages.get(mCurrentPage);
        if (entry == null || entry.state != PAGE_ERROR) {
            return false;
        }
        int width = getWidth();
        int height = getHeight();
        if (width <= 0 || height <= 0) {
            return false;
        }
        float pageAspect = PLACEHOLDER_WIDTH / (float) PLACEHOLDER_HEIGHT;
        float viewAspect = width / (float) height;
        float displayWidth;
        float displayHeight;
        if (pageAspect <= viewAspect) {
            displayHeight = height;
            displayWidth = height * pageAspect;
        } else {
            displayWidth = width;
            displayHeight = width / pageAspect;
        }
        float left = (width - displayWidth) * 0.5f;
        float top = (height - displayHeight) * 0.5f;
        float textLeft = left + displayWidth * (40.0f / PLACEHOLDER_WIDTH);
        float textRight = left + displayWidth
                * (1.0f - 40.0f / PLACEHOLDER_WIDTH);
        float textTop = top + displayHeight * 0.25f;
        float textBottom = top + displayHeight * 0.80f;
        return x >= textLeft && x <= textRight
                && y >= textTop && y <= textBottom;
    }

    private void removeLongPressCallback() {
        mHandler.removeCallbacks(mLongPressRunnable);
    }

    private void recycleVelocityTracker() {
        if (mVelocityTracker != null) {
            mVelocityTracker.recycle();
            mVelocityTracker = null;
        }
    }
}
