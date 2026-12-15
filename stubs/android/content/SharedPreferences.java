package android.content;
public interface SharedPreferences {
    interface Editor {
        Editor putBoolean(String key, boolean value);
        Editor putFloat(String key, float value);
        Editor putInt(String key, int value);
        Editor putString(String key, String value);
        Editor clear();
        void apply();
        boolean commit();
    }
    boolean getBoolean(String key, boolean defValue);
    float getFloat(String key, float defValue);
    int getInt(String key, int defValue);
    String getString(String key, String defValue);
    Editor edit();
}
