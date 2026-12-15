package android.content.pm;
import android.content.ComponentName;
import android.graphics.drawable.Drawable;
public abstract class PackageManager {
    public abstract Drawable getActivityIcon(ComponentName activityName) throws Exception;
    public abstract Drawable getApplicationIcon(String packageName) throws Exception;
}
