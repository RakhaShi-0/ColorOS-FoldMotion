package android.graphics;
public class Matrix {
    public Matrix() {}
    public Matrix(Matrix src) {}
    public void getValues(float[] values) {}
    public void setValues(float[] values) {}
    public boolean postSkew(float kx, float ky, float px, float py) { return true; }
    public boolean postRotate(float degrees, float px, float py) { return true; }
    public boolean postScale(float sx, float sy, float px, float py) { return true; }
    public boolean postTranslate(float dx, float dy) { return true; }
    public boolean setPolyToPoly(float[] src, int srcIndex, float[] dst, int dstIndex, int pointCount) { return true; }
}
