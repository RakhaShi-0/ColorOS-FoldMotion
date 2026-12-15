package me.rk.foldmotion;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.view.MotionEvent;
import android.view.View;

import java.util.Locale;

/**
 * Interactive real-time wireframe visualizer executing the exact Rust Bezier + 3D perspective math.
 */
public class MotionPreviewView extends View {
    private final Paint mBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mFramePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mIconAnchorPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mCardFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mCardStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mGridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path mPath = new Path();

    private final float[] mOut26 = new float[26];
    private final float[] mPtsX = new float[12];
    private final float[] mPtsY = new float[12];

    private boolean mDark = false;
    private float mDensity = 3f;

    // Live parameters
    private boolean mEnabled = true;
    private float mTiltScale = 1.0f;
    private float mWarpScale = 1.0f;
    private float mOpenEndP = 0.94f;
    private float mAnimRate = 1.0f;
    private boolean mCleanFunnel = true;

    // Anchor quadrant index: 0=BL, 1=BR, 2=TL, 3=TR
    private int mQuadrant = 1;
    private boolean mManualScrub = false;
    private boolean mIsOpen = true;
    private float mProgress = 0.36f;
    private long mLastTickMs = 0L;
    private float mDownX = 0f;
    private boolean mDragged = false;

    public MotionPreviewView(Context ctx, boolean dark, float density) {
        super(ctx);
        mDark = dark;
        mDensity = density;
        initPaints();
    }

    private float dp(float v) {
        return v * mDensity;
    }

    private void initPaints() {
        mBgPaint.setStyle(Paint.Style.FILL);
        mFramePaint.setStyle(Paint.Style.STROKE);
        mFramePaint.setStrokeWidth(dp(1.2f));
        mIconAnchorPaint.setStyle(Paint.Style.STROKE);
        mIconAnchorPaint.setStrokeWidth(dp(1.2f));
        mCardFillPaint.setStyle(Paint.Style.FILL);
        mCardStrokePaint.setStyle(Paint.Style.STROKE);
        mCardStrokePaint.setStrokeWidth(dp(1.75f));
        mCardStrokePaint.setStrokeCap(Paint.Cap.ROUND);
        mGridPaint.setStyle(Paint.Style.STROKE);
        mGridPaint.setStrokeWidth(dp(0.9f));
        mTextPaint.setTypeface(Typeface.MONOSPACE);
        mTextPaint.setTextSize(dp(10.5f));
        updateColors();
    }

    private void updateColors() {
        if (mDark) {
            mBgPaint.setColor(0xFF101013);
            mFramePaint.setColor(0xFF2E2E35);
            mIconAnchorPaint.setColor(0xFF52525B);
            mCardFillPaint.setColor(0x283B82F6);
            mCardStrokePaint.setColor(0xFFF5F5F7);
            mGridPaint.setColor(0x40A1A1AA);
            mTextPaint.setColor(0xFFA1A1AA);
        } else {
            mBgPaint.setColor(0xFFF9F9FB);
            mFramePaint.setColor(0xFFD1D1D6);
            mIconAnchorPaint.setColor(0xFFAEAEB2);
            mCardFillPaint.setColor(0x1E0066CC);
            mCardStrokePaint.setColor(0xFF111113);
            mGridPaint.setColor(0x386E6E73);
            mTextPaint.setColor(0xFF6E6E73);
        }
    }

    public void setParams(boolean enabled, float tiltScale, float warpScale,
            float openEndP, float animRate, boolean cleanFunnel) {
        mEnabled = enabled;
        mTiltScale = tiltScale;
        mWarpScale = warpScale;
        mOpenEndP = openEndP;
        mAnimRate = animRate;
        mCleanFunnel = cleanFunnel;
        invalidate();
    }

    public void togglePlayDirection() {
        mManualScrub = false;
        mIsOpen = !mIsOpen;
        mProgress = mIsOpen ? 0.02f : 0.98f;
        mLastTickMs = android.os.SystemClock.uptimeMillis();
        invalidate();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int w = View.MeasureSpec.getSize(widthMeasureSpec);
        int h = (int) dp(232f);
        setMeasuredDimension(w, h);
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        int action = ev.getActionMasked();
        float x = ev.getX();
        float y = ev.getY();
        if (action == MotionEvent.ACTION_DOWN) {
            if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
            mDownX = x;
            mDragged = false;
            return true;
        } else if (action == MotionEvent.ACTION_MOVE) {
            if (Math.abs(x - mDownX) > dp(6f)) {
                mDragged = true;
                mManualScrub = true;
                float pad = dp(24f);
                float usable = Math.max(1f, getWidth() - pad * 2f);
                mProgress = Math.max(0.01f, Math.min(0.99f, (x - pad) / usable));
                invalidate();
            }
            return true;
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            if (!mDragged) {
                if (mManualScrub) {
                    mManualScrub = false;
                    mLastTickMs = android.os.SystemClock.uptimeMillis();
                } else {
                    int col = (x < getWidth() * 0.5f) ? 0 : 1;
                    int row = (y < getHeight() * 0.5f) ? 1 : 0;
                    mQuadrant = row * 2 + col;
                }
            }
            invalidate();
            return true;
        }
        return super.onTouchEvent(ev);
    }

    private void stepAnimation() {
        if (mManualScrub) return;
        long now = android.os.SystemClock.uptimeMillis();
        if (mLastTickMs == 0L) {
            mLastTickMs = now;
            return;
        }
        float dt = Math.min(0.05f, Math.max(0f, (now - mLastTickMs) / 1000f));
        mLastTickMs = now;
        float speed = 0.72f * mAnimRate;
        if (mIsOpen) {
            mProgress += dt * speed;
            if (mProgress >= 1.18f) {
                mIsOpen = false;
                mProgress = 1.0f;
            }
        } else {
            mProgress -= dt * speed;
            if (mProgress <= -0.18f) {
                mIsOpen = true;
                mProgress = 0.0f;
            }
        }
    }

    private void projectControlPoint(
            float ndcX, float ndcY, float cardW, float cardH,
            float cardCx, float cardCy, float rotXDeg, float rotYDeg, float invD,
            int outIdx) {
        float lx = ndcX * cardW * 0.5f;
        float ly = -ndcY * cardH * 0.5f;
        double rx = Math.toRadians(rotXDeg);
        double ry = Math.toRadians(rotYDeg);
        float cosX = (float) Math.cos(rx);
        float sinX = (float) Math.sin(rx);
        float cosY = (float) Math.cos(ry);
        float sinY = (float) Math.sin(ry);

        float r00 = cosY;
        float r10 = sinX * sinY;
        float r11 = cosX;
        float r20 = -cosX * sinY;
        float r21 = sinX;

        float w = 1.0f + invD * (r20 * lx + r21 * ly);
        if (w < 0.25f) w = 0.25f;
        mPtsX[outIdx] = cardCx + (r00 * lx) / w;
        mPtsY[outIdx] = cardCy + (r10 * lx + r11 * ly) / w;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        stepAnimation();

        float w = getWidth();
        float h = getHeight();
        if (w <= 0f || h <= 0f) return;

        float rCard = dp(12f);
        canvas.drawRoundRect(0f, 0f, w, h, rCard, rCard, mBgPaint);

        float phoneH = h - dp(44f);
        float phoneW = phoneH * 0.46f;
        float pLeft = (w - phoneW) * 0.5f;
        float pTop = dp(14f);
        float pRight = pLeft + phoneW;
        float pBottom = pTop + phoneH;
        canvas.drawRoundRect(pLeft, pTop, pRight, pBottom, dp(10f), dp(10f), mFramePaint);

        float iconSize = phoneW * 0.16f;
        float marginX = phoneW * 0.17f;
        float marginY = phoneH * 0.13f;
        float ax = ((mQuadrant & 1) == 0) ? (pLeft + marginX) : (pRight - marginX);
        float ay = ((mQuadrant & 2) == 0) ? (pBottom - marginY) : (pTop + marginY);
        canvas.drawRoundRect(
                ax - iconSize * 0.5f, ay - iconSize * 0.5f,
                ax + iconSize * 0.5f, ay + iconSize * 0.5f,
                dp(3.5f), dp(3.5f), mIconAnchorPaint);

        float p = Math.max(0f, Math.min(1f, mProgress));
        float sx = 0.14f + 0.852f * p;
        float cardW = phoneW * sx;
        float cardH = phoneH * sx;
        float phoneCx = pLeft + phoneW * 0.5f;
        float phoneCy = pTop + phoneH * 0.5f;
        float cardCx = ax + (phoneCx - ax) * p;
        float cardCy = ay + (phoneCy - ay) * p;

        FoldMath.ensureLoadedFromPath(null);
        float effTilt = mEnabled ? mTiltScale : 0f;
        float effWarp = mEnabled ? mWarpScale : 0f;
        int active = 0;
        if (FoldMath.isLoaded()) {
            active = FoldMath.nativeComputeWarpAndTilt(
                    p, cardCx - pLeft, cardCy - pTop, phoneW, phoneH,
                    mIsOpen ? 1 : 0, 1.0f, effTilt, effWarp, mOpenEndP,
                    FoldConfig.sUncurlSpeed, mCleanFunnel ? 1 : 0, mOut26);
        }

        float rotX = (active != 0 && mEnabled) ? mOut26[0] : 0f;
        float rotY = (active != 0 && mEnabled) ? mOut26[1] : 0f;
        float invD = (-1.0f / (phoneH * 0.54f)) * sx;

        for (int i = 0; i < 12; i++) {
            float nx = (active != 0 && mEnabled) ? mOut26[2 + i * 2] : getIdentityNdcX(i);
            float ny = (active != 0 && mEnabled) ? mOut26[2 + i * 2 + 1] : getIdentityNdcY(i);
            projectControlPoint(nx, ny, cardW, cardH, cardCx, cardCy, rotX, rotY, invD, i);
        }

        mPath.reset();
        mPath.moveTo(mPtsX[0], mPtsY[0]);
        mPath.cubicTo(mPtsX[4], mPtsY[4], mPtsX[5], mPtsY[5], mPtsX[1], mPtsY[1]);
        mPath.cubicTo(mPtsX[6], mPtsY[6], mPtsX[7], mPtsY[7], mPtsX[2], mPtsY[2]);
        mPath.cubicTo(mPtsX[8], mPtsY[8], mPtsX[9], mPtsY[9], mPtsX[3], mPtsY[3]);
        mPath.cubicTo(mPtsX[10], mPtsY[10], mPtsX[11], mPtsY[11], mPtsX[0], mPtsY[0]);
        mPath.close();

        canvas.drawPath(mPath, mCardFillPaint);
        canvas.drawPath(mPath, mCardStrokePaint);

        canvas.drawLine(
                (mPtsX[4] + mPtsX[5]) * 0.5f, (mPtsY[4] + mPtsY[5]) * 0.5f,
                (mPtsX[8] + mPtsX[9]) * 0.5f, (mPtsY[8] + mPtsY[9]) * 0.5f, mGridPaint);
        canvas.drawLine(
                (mPtsX[10] + mPtsX[11]) * 0.5f, (mPtsY[10] + mPtsY[11]) * 0.5f,
                (mPtsX[6] + mPtsX[7]) * 0.5f, (mPtsY[6] + mPtsY[7]) * 0.5f, mGridPaint);

        String dirStr = mIsOpen ? "OPEN " : "CLOSE";
        String modeStr = mManualScrub ? "SCRUB" : String.format(Locale.US, "%.2fx", mAnimRate);
        String tel = String.format(Locale.US, "%s  %s  p=%.2f  rx=%+.1f\u00B0  ry=%+.1f\u00B0",
                dirStr, modeStr, p, rotX, rotY);
        canvas.drawText(tel, dp(14f), h - dp(10f), mTextPaint);

        if (!mManualScrub) {
            postInvalidateOnAnimation();
        }
    }

    private static float getIdentityNdcX(int i) {
        switch (i) {
            case 0: return -1f;
            case 1: return 1f;
            case 2: return 1f;
            case 3: return -1f;
            case 4: return -1f / 3f;
            case 5: return 1f / 3f;
            case 6: return 1f;
            case 7: return 1f;
            case 8: return 1f / 3f;
            case 9: return -1f / 3f;
            default: return -1f;
        }
    }

    private static float getIdentityNdcY(int i) {
        switch (i) {
            case 0: return 1f;
            case 1: return 1f;
            case 2: return -1f;
            case 3: return -1f;
            case 4: return 1f;
            case 5: return 1f;
            case 6: return 1f / 3f;
            case 7: return -1f / 3f;
            case 8: return -1f;
            case 9: return -1f;
            case 10: return -1f / 3f;
            default: return 1f / 3f;
        }
    }
}
