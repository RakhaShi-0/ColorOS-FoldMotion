package android.content;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Bundle;
public abstract class ContentResolver {
    public Bundle call(Uri uri, String method, String arg, Bundle extras) { return null; }
    public final void registerContentObserver(Uri uri, boolean notifyForDescendants, ContentObserver observer) {}
    public void notifyChange(Uri uri, ContentObserver observer) {}
}
