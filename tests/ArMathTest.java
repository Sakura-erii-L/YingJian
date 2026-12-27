package com.yingjian.ar;

/** Standalone tests. Compile together with ArMath.java and run with assertions enabled. */
public final class ArMathTest {
    private static void near(float got, float expected) {
        if (Math.abs(got-expected) > 0.0001f || !Float.isFinite(got))
            throw new AssertionError("Expected " + expected + ", got " + got);
    }
    private static void pair(float[] got, float x, float y) {
        near(got[0], x); near(got[1], y);
    }
    private static void checkQuad(float[] q) {
        float[] h=ArMath.homography(q);
        if (h == null) throw new AssertionError("Valid quad rejected");
        float[] u={0,1,1,0}, v={0,0,1,1};
        for (int i=0;i<4;i++) pair(ArMath.project(h,u[i],v[i]), q[2*i],q[2*i+1]);
        // Check that a triangle's perspective-correct interpolation recovers the
        // same projective location as the homography.
        float[] a=ArMath.project(h,0,0), b=ArMath.project(h,1,0);
        float[] c=ArMath.project(h,0,1);
        float lu=.2f, lv=.3f, la=1-lu-lv;
        float den=la/a[2]+lu/b[2]+lv/c[2];
        float recoveredU=(lu/b[2])/den, recoveredV=(lv/c[2])/den;
        float sx=la*a[0]+lu*b[0]+lv*c[0], sy=la*a[1]+lu*b[1]+lv*c[1];
        pair(ArMath.project(h,recoveredU,recoveredV),sx,sy);
    }
    public static void main(String[] args) {
        pair(ArMath.toSensor(.2f,.3f,0), .2f,.3f);
        pair(ArMath.toSensor(.2f,.3f,90), .3f,.8f);
        pair(ArMath.toSensor(.2f,.3f,180), .8f,.7f);
        pair(ArMath.toSensor(.2f,.3f,270), .7f,.2f);
        pair(ArMath.centerCrop(1f,.5f), 2f,1f);
        pair(ArMath.centerCrop(.5f,1f), 1f,2f);
        pair(ArMath.centerFit(1f,.5f), 1f,.5f);
        pair(ArMath.centerFit(.5f,1f), .5f,1f);
        pair(ArMath.videoScale(1f,2f,true), .5f,1f);
        pair(ArMath.videoScale(1f,2f,false), 1f,2f);
        pair(ArMath.videoScale(2f,1f,true), 1f,.5f);
        pair(ArMath.videoScale(2f,1f,false), 2f,1f);
        checkQuad(new float[] {0,0, 1,0, 1,1, 0,1});
        checkQuad(new float[] {.1f,.15f, .9f,.23f, .75f,.92f, .24f,.8f});
        checkQuad(new float[] {.1f,.1f, .8f,.2f, .9f,.9f, .2f,.8f});
        if (ArMath.homography(null) != null ||
                ArMath.homography(new float[] {0,0,1,1,1,0,0,1}) != null ||
                ArMath.homography(new float[] {0,0,1,0,1,0,0,1}) != null ||
                ArMath.homography(new float[] {0,0,1,0,Float.NaN,1,0,1}) != null)
            throw new AssertionError("Invalid quad accepted");
        System.out.println("ArMathTest passed");
    }
}
