package android.content;

import android.content.pm.PackageManager;
import android.content.res.Resources;

public abstract class Context {
    public static final int MODE_PRIVATE = 0;
    public abstract PackageManager getPackageManager();
    public Resources getResources() { return null; }
    public ContentResolver getContentResolver() { return null; }
    public SharedPreferences getSharedPreferences(String name, int mode) { return null; }
    public Context getApplicationContext() { return this; }
    public String getPackageName() { return null; }
}
