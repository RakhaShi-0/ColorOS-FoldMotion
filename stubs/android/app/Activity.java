package android.app;

import android.content.Context;
import android.os.Bundle;
import android.view.View;
import android.view.Window;

public class Activity extends Context {
    @Override
    public android.content.pm.PackageManager getPackageManager() { return null; }
    protected void onCreate(Bundle savedInstanceState) {}
    public void setContentView(View view) {}
    public Window getWindow() { return null; }
    public boolean requestWindowFeature(int featureId) { return false; }
}
