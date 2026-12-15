package me.rk.foldmotion;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.Locale;

/**
 * Unslopped Settings UI for FoldMotion.
 * Minimal neutral surfaces, crisp hairline dividers, tabular monospace readouts, and live IPC sync.
 */
public class SettingsActivity extends Activity {

    private boolean mDark;
    private float mDensity;

    private int mBgCanvas;
    private int mBgSurface;
    private int mBorder;
    private int mTextPrimary;
    private int mTextSecondary;
    private int mAccent;

    // State
    private boolean mEnabled;
    private boolean mCleanFunnel;
    private boolean mIconSync;
    private boolean mHotParallelFix;
    private int mWarpPct;
    private int mTiltPct;
    private int mUncurlPct;
    private int mUncurlSpeedPct;
    private int mAnimRatePct;

    // Live UI refs
    private MotionPreviewView mPreview;
    private CleanToggle mToggleEnabled;
    private CleanToggle mToggleCleanFunnel;
    private CleanToggle mToggleIconSync;
    private CleanToggle mToggleHotCorner;
    private SliderRow mRowWarp;
    private SliderRow mRowTilt;
    private SliderRow mRowUncurl;
    private SliderRow mRowUncurlSpeed;
    private SliderRow mRowRate;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);

        int nightFlags = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        mDark = (nightFlags == Configuration.UI_MODE_NIGHT_YES);
        mDensity = getResources().getDisplayMetrics().density;

        initPalette();
        loadState();
        FoldMath.ensureLoadedFromPath(null);

        Window win = getWindow();
        if (win != null) {
            win.setStatusBarColor(mBgCanvas);
            win.setNavigationBarColor(mBgCanvas);
            win.setDecorFitsSystemWindows(false);
        }

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setBackground(solidRect(mBgCanvas, 0f));

        final int minTopInset = dp(42);

        final LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), minTopInset + dp(16), dp(20), dp(48));

        scroll.setClipToPadding(false);
        scroll.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override
            public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                int top = Math.max(minTopInset,
                        insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout()).top);
                int bot = insets.getInsets(WindowInsets.Type.systemBars()).bottom;
                root.setPadding(dp(20), top + dp(16), dp(20), Math.max(dp(28), bot + dp(24)));
                return insets;
            }
        });

        // Header
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(this);
        title.setText("FoldMotion");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(mTextPrimary);
        title.setLetterSpacing(-0.02f);
        header.addView(title, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView ver = new TextView(this);
        ver.setText("v1.0.0");
        ver.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        ver.setTypeface(Typeface.MONOSPACE);
        ver.setTextColor(mTextSecondary);
        header.addView(ver);

        root.addView(header);

        TextView subtitle = new TextView(this);
        subtitle.setText("Suction trapezoid & curve physics \u00B7 com.android.launcher");
        subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        subtitle.setTextColor(mTextSecondary);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.setMargins(0, dp(3), 0, dp(16));
        root.addView(subtitle, subLp);

        // Live Wireframe Preview
        LinearLayout previewCard = makeGroupCard();
        mPreview = new MotionPreviewView(this, mDark, mDensity);
        mPreview.setParams(mEnabled, mTiltPct / 100f, mWarpPct / 100f,
                mUncurlPct / 100f, mAnimRatePct / 100f, mCleanFunnel);
        previewCard.addView(mPreview, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(previewCard);

        TextView previewHint = new TextView(this);
        previewHint.setText("Tap screen quadrant to move icon anchor \u00B7 drag horizontally to scrub");
        previewHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        previewHint.setTextColor(mTextSecondary);
        LinearLayout.LayoutParams hintLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hintLp.setMargins(dp(4), dp(7), dp(4), dp(18));
        root.addView(previewHint, hintLp);

        // Section: ENGINE
        root.addView(makeSectionLabel("ENGINE"));
        LinearLayout engineCard = makeGroupCard();

        mToggleEnabled = addToggleRow(engineCard, "Enable FoldMotion",
                "Apply suction trapezoid and paper fold across transitions",
                mEnabled, true, new ToggleListener() {
                    @Override public void onChanged(boolean checked) {
                        mEnabled = checked;
                        persistAndUpdate();
                    }
                });

        mToggleCleanFunnel = addToggleRow(engineCard, "Clean Suction Funnel",
                "Tuck lower corners inward so edges flow smoothly without outward spikes",
                mCleanFunnel, true, new ToggleListener() {
                    @Override public void onChanged(boolean checked) {
                        mCleanFunnel = checked;
                        persistAndUpdate();
                    }
                });

        mToggleIconSync = addToggleRow(engineCard, "Sync Icon Layer",
                "Morph ClipIconView & IconLayerUpdater into matching funnel shape",
                mIconSync, true, new ToggleListener() {
                    @Override public void onChanged(boolean checked) {
                        mIconSync = checked;
                        persistAndUpdate();
                    }
                });

        mToggleHotCorner = addToggleRow(engineCard, "Hot Parallel Corner Clamp",
                "Prevent lingering rounded corners on fullscreen landing",
                mHotParallelFix, false, new ToggleListener() {
                    @Override public void onChanged(boolean checked) {
                        mHotParallelFix = checked;
                        persistAndUpdate();
                    }
                });

        root.addView(engineCard);
        addSpace(root, dp(18));

        // Section: CURVE & TIMING
        root.addView(makeSectionLabel("CURVE & TIMING"));
        LinearLayout curveCard = makeGroupCard();

        mRowWarp = addSliderRow(curveCard, "Suction Warp",
                "Bezier funnel taper & inward suction intensity",
                0, 350, 1, mWarpPct, new ValueFormatter() {
                    @Override public String format(int v) { return v + "%"; }
                }, true, new SliderListener() {
                    @Override public void onChanged(int val) {
                        mWarpPct = val;
                        persistAndUpdate();
                    }
                });

        mRowTilt = addSliderRow(curveCard, "Perspective Tilt",
                "3D rotX / rotY depth toward icon origin",
                0, 200, 1, mTiltPct, new ValueFormatter() {
                    @Override public String format(int v) { return v + "%"; }
                }, true, new SliderListener() {
                    @Override public void onChanged(int val) {
                        mTiltPct = val;
                        persistAndUpdate();
                    }
                });

        mRowUncurl = addSliderRow(curveCard, "Uncurl Completion",
                "Progress threshold where open finishes straightening flat",
                80, 98, 1, mUncurlPct, new ValueFormatter() {
                    @Override public String format(int v) { return v + "%"; }
                }, true, new SliderListener() {
                    @Override public void onChanged(int val) {
                        mUncurlPct = val;
                        persistAndUpdate();
                    }
                });

        mRowUncurlSpeed = addSliderRow(curveCard, "Uncurl Speed",
                "How fast morphing straightens back to flat (higher = snappier)",
                15, 250, 5, mUncurlSpeedPct, new ValueFormatter() {
                    @Override public String format(int v) {
                        return String.format(Locale.US, "%.2fx", v / 100f);
                    }
                }, true, new SliderListener() {
                    @Override public void onChanged(int val) {
                        mUncurlSpeedPct = val;
                        persistAndUpdate();
                    }
                });

        mRowRate = addSliderRow(curveCard, "Animation Rate",
                "Launcher open & close playback speed (lower = slower, higher = faster)",
                25, 250, 5, mAnimRatePct, new ValueFormatter() {
                    @Override public String format(int v) {
                        return String.format(Locale.US, "%.2fx", v / 100f);
                    }
                }, false, new SliderListener() {
                    @Override public void onChanged(int val) {
                        mAnimRatePct = val;
                        persistAndUpdate();
                    }
                });

        root.addView(curveCard);
        addSpace(root, dp(18));

        // Footer actions
        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);

        TextView btnFlip = makeFlatButton("Play Open / Close", false);
        btnFlip.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                mPreview.togglePlayDirection();
            }
        });
        LinearLayout.LayoutParams b1 = new LinearLayout.LayoutParams(0, dp(42), 1f);
        b1.setMargins(0, 0, dp(8), 0);
        actions.addView(btnFlip, b1);

        TextView btnReset = makeFlatButton("Reset Defaults", true);
        btnReset.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                resetDefaults();
            }
        });
        LinearLayout.LayoutParams b2 = new LinearLayout.LayoutParams(0, dp(42), 1f);
        b2.setMargins(dp(8), 0, 0, 0);
        actions.addView(btnReset, b2);

        root.addView(actions);
        addSpace(root, dp(10));

        TextView btnRestart = makeFlatButton("Restart Launcher", false);
        btnRestart.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                restartLauncher();
            }
        });
        root.addView(btnRestart, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(42)));

        TextView syncNote = new TextView(this);
        syncNote.setText("Live IPC sync active. Ensure FoldMotion is enabled in LSPosed with scope System Launcher.");
        syncNote.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        syncNote.setTextColor(mTextSecondary);
        syncNote.setLineSpacing(dp(2f), 1f);
        LinearLayout.LayoutParams noteLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        noteLp.setMargins(dp(4), dp(14), dp(4), 0);
        root.addView(syncNote, noteLp);

        scroll.addView(root, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(scroll);
    }

    private void initPalette() {
        if (mDark) {
            mBgCanvas = 0xFF0B0B0D;
            mBgSurface = 0xFF151518;
            mBorder = 0xFF26262B;
            mTextPrimary = 0xFFF5F5F7;
            mTextSecondary = 0xFF8E8E93;
            mAccent = 0xFFF5F5F7;
        } else {
            mBgCanvas = 0xFFF4F4F6;
            mBgSurface = 0xFFFFFFFF;
            mBorder = 0xFFE2E2E7;
            mTextPrimary = 0xFF111113;
            mTextSecondary = 0xFF6E6E73;
            mAccent = 0xFF111113;
        }
    }

    private void loadState() {
        SharedPreferences sp = FoldConfig.getPrefs(this);
        mEnabled = sp.getBoolean(FoldConfig.KEY_ENABLED, FoldConfig.DEF_ENABLED);
        mCleanFunnel = sp.getBoolean(FoldConfig.KEY_CLEAN_FUNNEL, FoldConfig.DEF_CLEAN_FUNNEL);
        mIconSync = sp.getBoolean(FoldConfig.KEY_ICON_SYNC, FoldConfig.DEF_ICON_SYNC);
        mHotParallelFix = sp.getBoolean(FoldConfig.KEY_HOT_PARALLEL_FIX, FoldConfig.DEF_HOT_PARALLEL_FIX);
        mWarpPct = FoldConfig.clamp(sp.getInt(FoldConfig.KEY_SUCTION_WARP, FoldConfig.DEF_SUCTION_WARP), 0, 350);
        mTiltPct = FoldConfig.clamp(sp.getInt(FoldConfig.KEY_TILT_STRENGTH, FoldConfig.DEF_TILT_STRENGTH), 0, 200);
        mUncurlPct = FoldConfig.clamp(sp.getInt(FoldConfig.KEY_UNCURL_END, FoldConfig.DEF_UNCURL_END), 80, 98);
        mUncurlSpeedPct = FoldConfig.clamp(sp.getInt(FoldConfig.KEY_UNCURL_SPEED, FoldConfig.DEF_UNCURL_SPEED), 15, 250);
        mAnimRatePct = FoldConfig.clamp(sp.getInt(FoldConfig.KEY_ANIM_RATE, FoldConfig.DEF_ANIM_RATE), 25, 250);
    }

    private void persistAndUpdate() {
        FoldConfig.saveToPrefs(this, mEnabled, mTiltPct, mWarpPct, mUncurlPct,
                mUncurlSpeedPct, mAnimRatePct, mCleanFunnel, mHotParallelFix, mIconSync);
        mPreview.setParams(mEnabled, mTiltPct / 100f, mWarpPct / 100f,
                mUncurlPct / 100f, mAnimRatePct / 100f, mCleanFunnel);
    }

    private void resetDefaults() {
        mEnabled = FoldConfig.DEF_ENABLED;
        mCleanFunnel = FoldConfig.DEF_CLEAN_FUNNEL;
        mIconSync = FoldConfig.DEF_ICON_SYNC;
        mHotParallelFix = FoldConfig.DEF_HOT_PARALLEL_FIX;
        mWarpPct = FoldConfig.DEF_SUCTION_WARP;
        mTiltPct = FoldConfig.DEF_TILT_STRENGTH;
        mUncurlPct = FoldConfig.DEF_UNCURL_END;
        mUncurlSpeedPct = FoldConfig.DEF_UNCURL_SPEED;
        mAnimRatePct = FoldConfig.DEF_ANIM_RATE;

        mToggleEnabled.setChecked(mEnabled);
        mToggleCleanFunnel.setChecked(mCleanFunnel);
        mToggleIconSync.setChecked(mIconSync);
        mToggleHotCorner.setChecked(mHotParallelFix);
        mRowWarp.setValue(mWarpPct);
        mRowTilt.setValue(mTiltPct);
        mRowUncurl.setValue(mUncurlPct);
        mRowUncurlSpeed.setValue(mUncurlSpeedPct);
        mRowRate.setValue(mAnimRatePct);
        persistAndUpdate();
        Toast.makeText(this, "Restored defaults", Toast.LENGTH_SHORT).show();
    }

    private void restartLauncher() {
        new Thread(new Runnable() {
            @Override public void run() {
                boolean ok = false;
                try {
                    Process p = Runtime.getRuntime().exec(
                            new String[]{"su", "-c", "killall com.android.launcher"});
                    ok = (p.waitFor() == 0);
                } catch (Throwable ignored) {}
                final boolean success = ok;
                if (mPreview != null) {
                    mPreview.post(new Runnable() {
                        @Override public void run() {
                            Toast.makeText(SettingsActivity.this,
                                    success ? "Launcher restarted" : "Root access required to restart launcher",
                                    Toast.LENGTH_SHORT).show();
                        }
                    });
                }
            }
        }).start();
    }

    private int dp(float v) {
        return Math.round(v * mDensity);
    }

    private GradientDrawable solidRect(int fill, float radiusPx) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(fill);
        if (radiusPx > 0f) gd.setCornerRadius(radiusPx);
        return gd;
    }

    private LinearLayout makeGroupCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(mBgSurface);
        bg.setCornerRadius(dp(12));
        bg.setStroke(Math.max(1, dp(1)), mBorder);
        card.setBackground(bg);
        return card;
    }

    private TextView makeSectionLabel(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setLetterSpacing(0.08f);
        tv.setTextColor(mTextSecondary);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(4), 0, dp(4), dp(8));
        tv.setLayoutParams(lp);
        return tv;
    }

    private View makeDivider() {
        View d = new View(this);
        d.setBackground(solidRect(mBorder, 0f));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(0.75f)));
        lp.setMargins(dp(16), 0, dp(16), 0);
        d.setLayoutParams(lp);
        return d;
    }

    private void addSpace(LinearLayout parent, int heightPx) {
        View s = new View(this);
        parent.addView(s, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, heightPx));
    }

    private TextView makeFlatButton(String label, boolean outlined) {
        TextView btn = new TextView(this);
        btn.setText(label);
        btn.setGravity(Gravity.CENTER);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        btn.setClickable(true);
        btn.setFocusable(true);

        GradientDrawable gd = new GradientDrawable();
        gd.setCornerRadius(dp(10));
        if (outlined) {
            gd.setColor(mBgSurface);
            gd.setStroke(Math.max(1, dp(1)), mBorder);
            btn.setTextColor(mTextPrimary);
        } else {
            gd.setColor(mAccent);
            btn.setTextColor(mDark ? 0xFF0B0B0D : 0xFFFFFFFF);
        }
        btn.setBackground(gd);
        return btn;
    }

    private interface ToggleListener {
        void onChanged(boolean checked);
    }

    private interface SliderListener {
        void onChanged(int value);
    }

    private interface ValueFormatter {
        String format(int value);
    }

    private CleanToggle addToggleRow(
            LinearLayout parent, String title, String desc, boolean init,
            boolean dividerBelow, final ToggleListener listener) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(16), dp(13), dp(16), dp(13));
        row.setClickable(true);

        LinearLayout textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);

        TextView tvTitle = new TextView(this);
        tvTitle.setText(title);
        tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        tvTitle.setTypeface(Typeface.DEFAULT_BOLD);
        tvTitle.setTextColor(mTextPrimary);
        textCol.addView(tvTitle);

        TextView tvDesc = new TextView(this);
        tvDesc.setText(desc);
        tvDesc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        tvDesc.setTextColor(mTextSecondary);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dlp.setMargins(0, dp(2), 0, 0);
        textCol.addView(tvDesc, dlp);

        LinearLayout.LayoutParams colLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        colLp.setMargins(0, 0, dp(12), 0);
        row.addView(textCol, colLp);

        final CleanToggle toggle = new CleanToggle(this, init, mDark, mDensity);
        row.addView(toggle);

        row.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                toggle.toggle();
                listener.onChanged(toggle.isChecked());
            }
        });

        parent.addView(row);
        if (dividerBelow) parent.addView(makeDivider());
        return toggle;
    }

    private SliderRow addSliderRow(
            LinearLayout parent, String title, String desc,
            int min, int max, int step, int init, final ValueFormatter fmt,
            boolean dividerBelow, final SliderListener listener) {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding(dp(16), dp(13), dp(16), dp(12));

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        TextView tvTitle = new TextView(this);
        tvTitle.setText(title);
        tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        tvTitle.setTypeface(Typeface.DEFAULT_BOLD);
        tvTitle.setTextColor(mTextPrimary);
        top.addView(tvTitle, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final TextView tvVal = new TextView(this);
        tvVal.setText(fmt.format(init));
        tvVal.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        tvVal.setTypeface(Typeface.MONOSPACE);
        tvVal.setTextColor(mTextPrimary);
        top.addView(tvVal);

        wrap.addView(top);

        TextView tvDesc = new TextView(this);
        tvDesc.setText(desc);
        tvDesc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        tvDesc.setTextColor(mTextSecondary);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dlp.setMargins(0, dp(2), 0, dp(6));
        wrap.addView(tvDesc, dlp);

        final CleanSlider slider = new CleanSlider(this, min, max, step, init, mDark, mDensity,
                new SliderListener() {
                    @Override public void onChanged(int value) {
                        tvVal.setText(fmt.format(value));
                        listener.onChanged(value);
                    }
                });
        wrap.addView(slider, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        parent.addView(wrap);
        if (dividerBelow) parent.addView(makeDivider());
        return new SliderRow(slider, tvVal, fmt);
    }

    private static final class SliderRow {
        final CleanSlider slider;
        final TextView label;
        final ValueFormatter formatter;
        SliderRow(CleanSlider s, TextView l, ValueFormatter f) {
            slider = s;
            label = l;
            formatter = f;
        }
        void setValue(int v) {
            slider.setValue(v);
            label.setText(formatter.format(v));
        }
    }

    private static final class CleanToggle extends View {
        private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final boolean mDark;
        private final float mDensity;
        private boolean mChecked;

        CleanToggle(Context ctx, boolean init, boolean dark, float density) {
            super(ctx);
            mChecked = init;
            mDark = dark;
            mDensity = density;
        }

        boolean isChecked() { return mChecked; }

        void setChecked(boolean checked) {
            mChecked = checked;
            invalidate();
        }

        void toggle() {
            mChecked = !mChecked;
            invalidate();
        }

        @Override
        protected void onMeasure(int wSpec, int hSpec) {
            setMeasuredDimension(Math.round(44f * mDensity), Math.round(26f * mDensity));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            float r = h * 0.5f;
            int trackColor = mChecked
                    ? (mDark ? 0xFFF5F5F7 : 0xFF111113)
                    : (mDark ? 0xFF323238 : 0xFFD1D1D6);
            mPaint.setColor(trackColor);
            canvas.drawRoundRect(0f, 0f, w, h, r, r, mPaint);

            float thumbR = (h - 6f * mDensity) * 0.5f;
            float cx = mChecked ? (w - r) : r;
            mPaint.setColor(mChecked ? (mDark ? 0xFF0B0B0D : 0xFFFFFFFF) : 0xFFFFFFFF);
            canvas.drawCircle(cx, r, thumbR, mPaint);
        }
    }

    private static final class CleanSlider extends View {
        private final Paint mTrackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mThumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int mMin;
        private final int mMax;
        private final int mStep;
        private final float mDensity;
        private final SliderListener mListener;
        private int mValue;

        CleanSlider(Context ctx, int min, int max, int step, int init, boolean dark, float density,
                SliderListener listener) {
            super(ctx);
            mMin = min;
            mMax = max;
            mStep = Math.max(1, step);
            mValue = init;
            mDensity = density;
            mListener = listener;

            mTrackPaint.setColor(dark ? 0xFF323238 : 0xFFDCDCE2);
            mTrackPaint.setStrokeCap(Paint.Cap.ROUND);
            mTrackPaint.setStrokeWidth(2.5f * density);

            mFillPaint.setColor(dark ? 0xFFF5F5F7 : 0xFF111113);
            mFillPaint.setStrokeCap(Paint.Cap.ROUND);
            mFillPaint.setStrokeWidth(2.5f * density);

            mThumbPaint.setColor(dark ? 0xFFF5F5F7 : 0xFF111113);
        }

        void setValue(int v) {
            mValue = Math.max(mMin, Math.min(mMax, v));
            invalidate();
        }

        @Override
        protected void onMeasure(int wSpec, int hSpec) {
            int w = View.MeasureSpec.getSize(wSpec);
            setMeasuredDimension(w, Math.round(28f * mDensity));
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            int action = ev.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                updateFromX(ev.getX());
                return true;
            } else if (action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_UP) {
                updateFromX(ev.getX());
                return true;
            }
            return super.onTouchEvent(ev);
        }

        private void updateFromX(float x) {
            float pad = 8f * mDensity;
            float span = Math.max(1f, getWidth() - pad * 2f);
            float t = Math.max(0f, Math.min(1f, (x - pad) / span));
            int raw = mMin + Math.round(t * (mMax - mMin));
            int stepped = mMin + Math.round((float) (raw - mMin) / mStep) * mStep;
            int next = Math.max(mMin, Math.min(mMax, stepped));
            if (next != mValue) {
                mValue = next;
                invalidate();
                if (mListener != null) mListener.onChanged(mValue);
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float cy = getHeight() * 0.5f;
            float pad = 8f * mDensity;
            float span = Math.max(1f, w - pad * 2f);
            float t = (float) (mValue - mMin) / Math.max(1, mMax - mMin);
            float thumbX = pad + span * t;

            canvas.drawLine(pad, cy, w - pad, cy, mTrackPaint);
            canvas.drawLine(pad, cy, thumbX, cy, mFillPaint);
            canvas.drawCircle(thumbX, cy, 6.5f * mDensity, mThumbPaint);
        }
    }
}
