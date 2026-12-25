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

    private static final String VERSION_NAME = "1.0.4";
    private static final String REPO_API =
            "https://api.github.com/repos/RakhaShi-0/ColorOS-FoldMotion/releases/latest";
    private static final String REPO_RELEASES =
            "https://github.com/RakhaShi-0/ColorOS-FoldMotion/releases/latest";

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
    private boolean mInstantLaunch;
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
    private CleanToggle mToggleInstantLaunch;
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
        ver.setText("v" + VERSION_NAME);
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
                mHotParallelFix, true, new ToggleListener() {
                    @Override public void onChanged(boolean checked) {
                        mHotParallelFix = checked;
                        persistAndUpdate();
                    }
                });

        mToggleInstantLaunch = addToggleRow(engineCard, "Instant Cold Launch",
                "HyperOS-style zero-delay launch animation before app loads",
                mInstantLaunch, false, new ToggleListener() {
                    @Override public void onChanged(boolean checked) {
                        mInstantLaunch = checked;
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

        LinearLayout actions2 = new LinearLayout(this);
        actions2.setOrientation(LinearLayout.HORIZONTAL);

        TextView btnRestart = makeFlatButton("Restart Launcher", false);
        btnRestart.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                restartLauncher();
            }
        });
        LinearLayout.LayoutParams b3 = new LinearLayout.LayoutParams(0, dp(42), 1f);
        b3.setMargins(0, 0, dp(8), 0);
        actions2.addView(btnRestart, b3);

        final TextView btnUpdate = makeFlatButton("Check updates", false);
        btnUpdate.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                checkForUpdates(btnUpdate);
            }
        });
        LinearLayout.LayoutParams b4 = new LinearLayout.LayoutParams(0, dp(42), 1f);
        b4.setMargins(dp(8), 0, 0, 0);
        actions2.addView(btnUpdate, b4);

        root.addView(actions2);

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
        mInstantLaunch = sp.getBoolean(FoldConfig.KEY_INSTANT_LAUNCH, FoldConfig.DEF_INSTANT_LAUNCH);
        mWarpPct = FoldConfig.clamp(sp.getInt(FoldConfig.KEY_SUCTION_WARP, FoldConfig.DEF_SUCTION_WARP), 0, 350);
        mTiltPct = FoldConfig.clamp(sp.getInt(FoldConfig.KEY_TILT_STRENGTH, FoldConfig.DEF_TILT_STRENGTH), 0, 200);
        mUncurlPct = FoldConfig.clamp(sp.getInt(FoldConfig.KEY_UNCURL_END, FoldConfig.DEF_UNCURL_END), 80, 98);
        mUncurlSpeedPct = FoldConfig.clamp(sp.getInt(FoldConfig.KEY_UNCURL_SPEED, FoldConfig.DEF_UNCURL_SPEED), 15, 250);
        mAnimRatePct = FoldConfig.clamp(sp.getInt(FoldConfig.KEY_ANIM_RATE, FoldConfig.DEF_ANIM_RATE), 25, 250);
    }

    private void persistAndUpdate() {
        FoldConfig.saveToPrefs(this, mEnabled, mTiltPct, mWarpPct, mUncurlPct,
                mUncurlSpeedPct, mAnimRatePct, mCleanFunnel, mHotParallelFix, mIconSync, mInstantLaunch);
        mPreview.setParams(mEnabled, mTiltPct / 100f, mWarpPct / 100f,
                mUncurlPct / 100f, mAnimRatePct / 100f, mCleanFunnel);
    }

    private void resetDefaults() {
        mEnabled = FoldConfig.DEF_ENABLED;
        mCleanFunnel = FoldConfig.DEF_CLEAN_FUNNEL;
        mIconSync = FoldConfig.DEF_ICON_SYNC;
        mHotParallelFix = FoldConfig.DEF_HOT_PARALLEL_FIX;
        mInstantLaunch = FoldConfig.DEF_INSTANT_LAUNCH;
        mWarpPct = FoldConfig.DEF_SUCTION_WARP;
        mTiltPct = FoldConfig.DEF_TILT_STRENGTH;
        mUncurlPct = FoldConfig.DEF_UNCURL_END;
        mUncurlSpeedPct = FoldConfig.DEF_UNCURL_SPEED;
        mAnimRatePct = FoldConfig.DEF_ANIM_RATE;

        mToggleEnabled.setChecked(mEnabled);
        mToggleCleanFunnel.setChecked(mCleanFunnel);
        mToggleIconSync.setChecked(mIconSync);
        mToggleHotCorner.setChecked(mHotParallelFix);
        mToggleInstantLaunch.setChecked(mInstantLaunch);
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

    private void checkForUpdates(final TextView updateBtn) {
        updateBtn.setText("Checking...");
        new Thread(new Runnable() {
            @Override public void run() {
                String latestTag = null;
                String releaseBody = "";
                String releaseUrl = REPO_RELEASES;
                String apkUrl = null;
                try {
                    java.net.HttpURLConnection conn = (java.net.HttpURLConnection)
                            new java.net.URL(REPO_API).openConnection();
                    conn.setConnectTimeout(6000);
                    conn.setReadTimeout(6000);
                    conn.setRequestProperty("Accept", "application/vnd.github+json");
                    conn.setRequestProperty("User-Agent", "FoldMotion/" + VERSION_NAME);
                    if (conn.getResponseCode() == 200) {
                        java.io.BufferedReader br = new java.io.BufferedReader(
                                new java.io.InputStreamReader(conn.getInputStream()));
                        StringBuilder sb = new StringBuilder();
                        String line;
                        while ((line = br.readLine()) != null) sb.append(line);
                        br.close();
                        String json = sb.toString();
                        latestTag = extractJsonString(json, "tag_name");
                        String body = extractJsonString(json, "body");
                        if (body != null) releaseBody = body.replace("\\r\\n", "\n").replace("\\n", "\n");
                        String htmlUrl = extractJsonString(json, "html_url");
                        if (htmlUrl != null && !htmlUrl.isEmpty()) releaseUrl = htmlUrl;
                        String dl = extractJsonString(json, "browser_download_url");
                        if (dl != null && dl.endsWith(".apk")) apkUrl = dl;
                    }
                    conn.disconnect();
                } catch (Throwable ignored) {}
                final String fTag = latestTag;
                final String fNotes = releaseBody;
                final String fUrl = (apkUrl != null) ? apkUrl : releaseUrl;
                Runnable uiTask = new Runnable() {
                    @Override public void run() {
                        updateBtn.setText("Check updates");
                        if (fTag == null || fTag.isEmpty()) {
                            Toast.makeText(SettingsActivity.this, "Unable to reach GitHub", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        String clean = fTag.startsWith("v") ? fTag.substring(1) : fTag;
                        boolean newer = isNewerVersion(clean, VERSION_NAME);
                        showChangelogDialog(
                                fTag,
                                newer,
                                fNotes.isEmpty() ? "No release notes provided" : fNotes,
                                newer ? fUrl : null
                        );
                    }
                };
                try {
                    View.class.getMethod("post", Runnable.class).invoke(updateBtn, uiTask);
                } catch (Throwable ignored) {}
            }
        }).start();
    }

    private void showChangelogDialog(String remoteTag, boolean newer, String message, final String downloadUrl) {
        try {
            Class<?> dlgCls = Class.forName("android.app.Dialog");
            final Object dlg = dlgCls.getConstructor(Class.forName("android.content.Context")).newInstance(this);
            dlgCls.getMethod("requestWindowFeature", int.class).invoke(dlg, 1);

            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            GradientDrawable cardBg = new GradientDrawable();
            cardBg.setColor(mBgSurface);
            cardBg.setCornerRadius(dp(18));
            cardBg.setStroke(Math.max(1, Math.round(mDensity)), mBorder);
            card.setBackground(cardBg);
            card.setPadding(dp(20), dp(20), dp(20), dp(20));

            LinearLayout hdr = new LinearLayout(this);
            hdr.setOrientation(LinearLayout.HORIZONTAL);
            hdr.setGravity(Gravity.CENTER_VERTICAL);

            TextView titleTv = new TextView(this);
            titleTv.setText(newer ? "Update available" : "Up to date");
            titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f);
            titleTv.setTypeface(Typeface.DEFAULT_BOLD);
            titleTv.setTextColor(mTextPrimary);
            hdr.addView(titleTv, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

            TextView tagTv = new TextView(this);
            tagTv.setText(newer ? ("v" + VERSION_NAME + " \u2192 " + remoteTag) : remoteTag);
            tagTv.setTypeface(Typeface.MONOSPACE);
            tagTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            tagTv.setTextColor(newer ? (mDark ? 0xFF60A5FA : 0xFF2563EB) : mTextSecondary);
            hdr.addView(tagTv);
            card.addView(hdr);

            View div = new View(this);
            div.setBackground(solidRect(mBorder, 0f));
            LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, Math.round(mDensity)));
            divLp.setMargins(0, dp(12), 0, dp(12));
            card.addView(div, divLp);

            ScrollView sv = new ScrollView(this);
            LinearLayout notesCol = new LinearLayout(this);
            notesCol.setOrientation(LinearLayout.VERTICAL);
            String[] lines = message.split("\n");
            boolean firstLine = true;
            for (String raw : lines) {
                String line = raw.trim().replace("**", "").replace("`", "");
                if (line.isEmpty()) continue;
                if (line.startsWith("#")) {
                    while (line.startsWith("#")) line = line.substring(1).trim();
                    TextView hTv = new TextView(this);
                    hTv.setText(line);
                    hTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
                    hTv.setTypeface(Typeface.DEFAULT_BOLD);
                    hTv.setTextColor(mTextPrimary);
                    hTv.setPadding(0, firstLine ? 0 : dp(10), 0, dp(4));
                    notesCol.addView(hTv);
                } else if (line.startsWith("- ") || line.startsWith("* ")) {
                    LinearLayout bRow = new LinearLayout(this);
                    bRow.setOrientation(LinearLayout.HORIZONTAL);
                    bRow.setPadding(0, dp(2), 0, dp(2));
                    TextView bul = new TextView(this);
                    bul.setText("\u2022");
                    bul.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
                    bul.setTextColor(mTextSecondary);
                    bul.setPadding(0, 0, dp(8), 0);
                    TextView item = new TextView(this);
                    item.setText(line.substring(2).trim());
                    item.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
                    item.setTextColor(mTextSecondary);
                    bRow.addView(bul);
                    bRow.addView(item, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
                    notesCol.addView(bRow);
                } else {
                    TextView pTv = new TextView(this);
                    pTv.setText(line);
                    pTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
                    pTv.setTextColor(mTextSecondary);
                    pTv.setPadding(0, dp(2), 0, dp(2));
                    notesCol.addView(pTv);
                }
                firstLine = false;
            }
            sv.addView(notesCol);
            int screenH = getResources().getDisplayMetrics().heightPixels;
            int screenW = getResources().getDisplayMetrics().widthPixels;
            int maxNotesH = Math.min(dp(260), Math.max(dp(120), screenH / 3));
            card.addView(sv, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, maxNotesH));

            LinearLayout btnRow = new LinearLayout(this);
            btnRow.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams brLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            brLp.topMargin = dp(16);

            final java.lang.reflect.Method dismissM = dlgCls.getMethod("dismiss");
            if (downloadUrl != null) {
                TextView closeBtn = makeFlatButton("Close", false);
                closeBtn.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        try { dismissM.invoke(dlg); } catch (Throwable ignored) {}
                    }
                });
                LinearLayout.LayoutParams cbLp = new LinearLayout.LayoutParams(0, dp(42), 1f);
                cbLp.rightMargin = dp(6);
                btnRow.addView(closeBtn, cbLp);

                TextView dlBtn = makeFlatButton("Download APK", true);
                dlBtn.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        try { dismissM.invoke(dlg); } catch (Throwable ignored) {}
                        openUrl(downloadUrl);
                    }
                });
                LinearLayout.LayoutParams dbLp = new LinearLayout.LayoutParams(0, dp(42), 1f);
                dbLp.leftMargin = dp(6);
                btnRow.addView(dlBtn, dbLp);
            } else {
                TextView okBtn = makeFlatButton("Close", false);
                okBtn.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        try { dismissM.invoke(dlg); } catch (Throwable ignored) {}
                    }
                });
                btnRow.addView(okBtn, new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, dp(42)));
            }
            card.addView(btnRow, brLp);

            dlgCls.getMethod("setContentView", View.class).invoke(dlg, card);
            Object win = dlgCls.getMethod("getWindow").invoke(dlg);
            if (win != null) {
                Class<?> cdCls = Class.forName("android.graphics.drawable.ColorDrawable");
                Object trans = cdCls.getConstructor(int.class).newInstance(0);
                win.getClass().getMethod("setBackgroundDrawable", Class.forName("android.graphics.drawable.Drawable"))
                        .invoke(win, trans);
                int w = Math.round(screenW * 0.90f);
                win.getClass().getMethod("setLayout", int.class, int.class)
                        .invoke(win, w, LinearLayout.LayoutParams.WRAP_CONTENT);
            }
            dlgCls.getMethod("show").invoke(dlg);
        } catch (Throwable t) {
            if (downloadUrl != null) openUrl(downloadUrl);
            else Toast.makeText(this, "Latest: " + remoteTag, Toast.LENGTH_SHORT).show();
        }
    }

    private void openUrl(String url) {
        try {
            Class<?> uriCls = Class.forName("android.net.Uri");
            Object uri = uriCls.getMethod("parse", String.class).invoke(null, url);
            Class<?> intentCls = Class.forName("android.content.Intent");
            Object intent = intentCls.getConstructor(String.class, uriCls)
                    .newInstance("android.intent.action.VIEW", uri);
            Activity.class.getMethod("startActivity", intentCls).invoke(this, intent);
        } catch (Throwable t) {
            Toast.makeText(this, url, Toast.LENGTH_SHORT).show();
        }
    }

    private static String extractJsonString(String json, String key) {
        String needle = "\"" + key + "\"";
        int idx = json.indexOf(needle);
        if (idx < 0) return null;
        int colon = json.indexOf(':', idx + needle.length());
        if (colon < 0) return null;
        int q1 = json.indexOf('"', colon + 1);
        if (q1 < 0) return null;
        int i = q1 + 1;
        while (i < json.length()) {
            char c = json.charAt(i);
            if (c == '\\') { i += 2; continue; }
            if (c == '"') return json.substring(q1 + 1, i);
            i++;
        }
        return null;
    }

    private static boolean isNewerVersion(String remote, String local) {
        try {
            String[] r = remote.split("\\.");
            String[] l = local.split("\\.");
            int n = Math.max(r.length, l.length);
            for (int i = 0; i < n; i++) {
                int rv = (i < r.length) ? Integer.parseInt(r[i].replaceAll("[^0-9]", "")) : 0;
                int lv = (i < l.length) ? Integer.parseInt(l[i].replaceAll("[^0-9]", "")) : 0;
                if (rv != lv) return rv > lv;
            }
        } catch (Throwable ignored) {}
        return false;
    }
}
