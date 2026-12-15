package android.animation;
public class ValueAnimator extends Animator {
    public interface AnimatorUpdateListener {
        void onAnimationUpdate(ValueAnimator animation);
    }
    public static ValueAnimator ofFloat(float... values) { return new ValueAnimator(); }
    public Object getAnimatedValue() { return null; }
    public float getAnimatedFraction() { return 0f; }
    public ValueAnimator setDuration(long duration) { return this; }
    public long getDuration() { return 0L; }
    public void addUpdateListener(AnimatorUpdateListener listener) {}
}
