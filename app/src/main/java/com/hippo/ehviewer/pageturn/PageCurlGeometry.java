/*
 * Clean-room implementation of a 3D page curl mesh.
 *
 * The cross section of the turning sheet is described by a family of 11
 * profiles. Each profile is a chain of three cubic Bezier segments stored as
 * integer control points (scaled by 0.001). The profiles are resampled at a
 * constant chord step starting at the hinge (sample 0) and ending at the free
 * edge (sample 100), so every profile is represented by the same number of
 * points. During an animation the two profiles surrounding the current
 * progress are blended linearly.
 */

package com.hippo.ehviewer.pageturn;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

public final class PageCurlGeometry {

    public static final int SAMPLE_COUNT = 101;
    public static final int VERTEX_COUNT = SAMPLE_COUNT * 2;
    public static final int FLOATS_PER_VERTEX = 8; // position(3) + normal(3) + uv(2)
    public static final int STRIDE_BYTES = FLOATS_PER_VERTEX * 4;

    private static final int CURVE_COUNT = 11;
    private static final int SEGMENT_COUNT = 3;
    private static final int ARC_SUBDIVISIONS = 50;
    private static final float ARC_STEP = 0.01f;

    // Raw control points, x/y pairs, three cubic Bezier segments per profile.
    private static final int[][] CURVE_POINTS = {
            {1000, 0, 856, 0, 825, 0, 798, 0, 798, 0, 740, 0, 642, 0, 598, 0, 598, 0, 553, 0, 33, 0, 0, 0},
            {800, 0, 528, 0, 350, 116, 201, 113, 201, 113, 167, 112, 134, 105, 102, 88, 102, 88, 67, 71, 33, 42, 0, 0},
            {600, 71, 399, 125, 230, 290, 103, 290, 103, 290, 25, 290, -30, 242, -33, 152, -33, 152, -35, 110, -24, 59, 0, 0},
            {400, 167, 220, 281, 124, 322, -6, 322, -6, 322, -97, 322, -150, 283, -150, 189, -150, 189, -147, 127, -106, 61, 0, 0},
            {200, 301, 134, 336, -28, 382, -105, 382, -105, 382, -214, 382, -266, 318, -266, 221, -266, 221, -266, 118, -171, 0, 0, 0},
            {0, 387, -41, 406, -100, 421, -160, 421, -160, 421, -244, 421, -354, 398, -354, 255, -354, 255, -354, 161, -281, 0, 0, 0},
            {-200, 444, -281, 444, -347, 432, -392, 403, -392, 403, -434, 376, -457, 333, -457, 269, -457, 269, -457, 164, -328, 0, 0, 0},
            {-400, 414, -448, 407, -485, 393, -512, 373, -512, 373, -547, 346, -565, 308, -565, 263, -565, 263, -565, 161, -426, 0, 0, 0},
            {-600, 373, -628, 362, -646, 348, -661, 330, -661, 330, -678, 310, -688, 283, -688, 246, -688, 246, -688, 149, -537, 0, 0, 0},
            {-800, 304, -797, 288, -795, 272, -792, 257, -792, 257, -789, 239, -784, 223, -778, 207, -778, 207, -724, 69, -546, 0, 0, 0},
            {-1000, 0, -856, 0, -825, 0, -798, 0, -798, 0, -740, 0, -642, 0, -598, 0, -598, 0, -553, 0, -33, 0, 0, 0},
    };

    // Resampled profile points: [curve][sample * 2 + (0 = x, 1 = y)].
    private static final float[][] SAMPLES = new float[CURVE_COUNT][SAMPLE_COUNT * 2];

    static {
        initSamples();
    }

    private final FloatBuffer mBuffer = ByteBuffer
            .allocateDirect(VERTEX_COUNT * STRIDE_BYTES)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer();
    private final float[] mProfileX = new float[SAMPLE_COUNT];
    private final float[] mProfileY = new float[SAMPLE_COUNT];

    private float mProgress;
    private boolean mHingeRight;
    private float mFreeEdgeX;

    public PageCurlGeometry() {
        update(0.0f, false);
    }

    public FloatBuffer getBuffer() {
        mBuffer.position(0);
        return mBuffer;
    }

    public float getFreeEdgeX() {
        return mFreeEdgeX;
    }

    public void update(float progress, boolean hingeRight) {
        progress = clamp(progress, 0.0f, 1.0f);
        mProgress = progress;
        mHingeRight = hingeRight;

        float scaled = progress * 10.0f;
        int iMin = (int) scaled;
        if (iMin < 0) {
            iMin = 0;
        } else if (iMin > 9) {
            iMin = 9;
        }
        float frac = clamp(scaled - iMin, 0.0f, 1.0f);
        float[] a = SAMPLES[iMin];
        float[] b = SAMPLES[iMin + 1];
        for (int k = 0; k < SAMPLE_COUNT; k++) {
            int o = k * 2;
            mProfileX[k] = a[o] + (b[o] - a[o]) * frac;
            mProfileY[k] = a[o + 1] + (b[o + 1] - a[o + 1]) * frac;
        }

        float hinge = hingeRight ? 1.0f : -1.0f;
        mBuffer.clear();
        for (int k = 0; k < SAMPLE_COUNT; k++) {
            float cx = mProfileX[k];
            float cy = mProfileY[k];

            float dx;
            float dy;
            if (k == 0) {
                dx = mProfileX[1] - mProfileX[0];
                dy = mProfileY[1] - mProfileY[0];
            } else if (k == SAMPLE_COUNT - 1) {
                dx = mProfileX[k] - mProfileX[k - 1];
                dy = mProfileY[k] - mProfileY[k - 1];
            } else {
                dx = (mProfileX[k + 1] - mProfileX[k - 1]) * 0.5f;
                dy = (mProfileY[k + 1] - mProfileY[k - 1]) * 0.5f;
            }
            // Sample 0 is the hinge and sample 100 is the free edge. With
            // the (sx, sy, sx) model scale this is the front-facing normal.
            float nx = hinge * dy;
            float nz = 2.0f * dx;
            float len = (float) Math.sqrt(nx * nx + nz * nz);
            if (len > 1.0e-6f) {
                nx /= len;
                nz /= len;
            } else {
                nx = 0.0f;
                nz = 1.0f;
            }

            float x = hinge * (1.0f - 2.0f * cx);
            float u = k / (float) (SAMPLE_COUNT - 1);
            float s = hingeRight ? 1.0f - u : u;

            // v = 0 is the bottom edge, v = 1 the top edge.
            mBuffer.put(x).put(-1.0f).put(cy)
                    .put(nx).put(0.0f).put(nz)
                    .put(s).put(1.0f);
            mBuffer.put(x).put(1.0f).put(cy)
                    .put(nx).put(0.0f).put(nz)
                    .put(s).put(0.0f);
        }
        mBuffer.position(0);
        mFreeEdgeX = hinge * (1.0f - 2.0f * mProfileX[SAMPLE_COUNT - 1]);
    }

    private static void initSamples() {
        for (int c = 0; c < CURVE_COUNT; c++) {
            float[][][] original = new float[SEGMENT_COUNT][4][2];
            int[] raw = CURVE_POINTS[c];
            for (int s = 0; s < SEGMENT_COUNT; s++) {
                for (int p = 0; p < 4; p++) {
                    int off = s * 8 + p * 2;
                    original[s][p][0] = raw[off] * 0.001f;
                    original[s][p][1] = raw[off + 1] * 0.001f;
                }
            }

            // The control points describe the profile from the free edge
            // (first point) to the hinge (last point). Sample it the other way
            // around so that sample 0 is always the hinge and sample 100 the
            // free edge; this also pins the hinge at the page's spine.
            float[][][] segs = new float[SEGMENT_COUNT][4][2];
            for (int s = 0; s < SEGMENT_COUNT; s++) {
                float[][] src = original[SEGMENT_COUNT - 1 - s];
                for (int p = 0; p < 4; p++) {
                    segs[s][p][0] = src[3 - p][0];
                    segs[s][p][1] = src[3 - p][1];
                }
            }

            float[] segLength = new float[SEGMENT_COUNT];
            for (int s = 0; s < SEGMENT_COUNT; s++) {
                float px = segs[s][0][0];
                float py = segs[s][0][1];
                float length = 0.0f;
                for (int j = 1; j <= ARC_SUBDIVISIONS; j++) {
                    float t = j / (float) ARC_SUBDIVISIONS;
                    float x = bezier(segs[s], 0, t);
                    float y = bezier(segs[s], 1, t);
                    float ddx = x - px;
                    float ddy = y - py;
                    length += (float) Math.sqrt(ddx * ddx + ddy * ddy);
                    px = x;
                    py = y;
                }
                segLength[s] = length;
            }

            float[] out = SAMPLES[c];
            float prevX = segs[0][0][0];
            float prevY = segs[0][0][1];
            out[0] = prevX;
            out[1] = prevY;

            int seg = 0;
            float prevT = 0.0f;
            float coveredArc = 0.0f;
            for (int i = 1; i < SAMPLE_COUNT; i++) {
                float target = ARC_STEP;
                if (seg < SEGMENT_COUNT - 1) {
                    float segEndArc = coveredArc + segLength[seg];
                    if (i * ARC_STEP > segEndArc) {
                        float overshoot = segEndArc - (i - 1) * ARC_STEP;
                        target = ARC_STEP - overshoot;
                        if (target < 0.0001f) {
                            target = 0.0001f;
                        }
                        coveredArc = segEndArc;
                        seg++;
                        prevT = 0.0f;
                        prevX = segs[seg][0][0];
                        prevY = segs[seg][0][1];
                    }
                }

                float t = solveT(segs[seg], prevX, prevY, prevT, target);
                float x = bezier(segs[seg], 0, t);
                float y = bezier(segs[seg], 1, t);
                prevT = t;
                prevX = x;
                prevY = y;
                out[i * 2] = x;
                out[i * 2 + 1] = y;
            }
        }
    }

    private static float solveT(float[][] seg, float fromX, float fromY,
                                float minT, float target) {
        if (target <= 0.0f) {
            return minT;
        }
        float lo = minT;
        float hi = minT + 0.05f;
        int guard = 0;
        while (chordDistance(seg, hi, fromX, fromY) < target && guard++ < 30) {
            hi = minT + (hi - minT) * 2.0f;
        }
        if (chordDistance(seg, hi, fromX, fromY) < target) {
            return hi;
        }
        for (int i = 0; i < 28; i++) {
            float mid = (lo + hi) * 0.5f;
            if (chordDistance(seg, mid, fromX, fromY) < target) {
                lo = mid;
            } else {
                hi = mid;
            }
        }
        return (lo + hi) * 0.5f;
    }

    private static float chordDistance(float[][] seg, float t, float fromX, float fromY) {
        float dx = bezier(seg, 0, t) - fromX;
        float dy = bezier(seg, 1, t) - fromY;
        return (float) Math.sqrt(dx * dx + dy * dy);
    }

    private static float bezier(float[][] seg, int axis, float t) {
        float u = 1.0f - t;
        float b0 = u * u * u;
        float b1 = 3.0f * t * u * u;
        float b2 = 3.0f * t * t * u;
        float b3 = t * t * t;
        return b0 * seg[0][axis] + b1 * seg[1][axis]
                + b2 * seg[2][axis] + b3 * seg[3][axis];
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
