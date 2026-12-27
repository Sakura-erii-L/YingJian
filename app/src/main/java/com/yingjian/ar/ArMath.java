package com.yingjian.ar;

/** Coordinate conversions in normalized, top-left-origin image space. */
final class ArMath {
    private ArMath() {}

    // Scale from upright image coordinates to center-cropped viewport coordinates.
    static float[] centerCrop(float imageAspect, float viewAspect) {
        return new float[] { Math.max(1f, imageAspect / viewAspect),
                Math.max(1f, viewAspect / imageAspect) };
    }

    static float[] centerFit(float imageAspect, float viewAspect) {
        return new float[] { Math.min(1f, imageAspect / viewAspect),
                Math.min(1f, viewAspect / imageAspect) };
    }

    // Inverse of a clockwise rotation, from upright to original sensor coordinates.
    static float[] toSensor(float x, float y, int degrees) {
        switch (degrees) {
            case 90: return new float[] { y, 1f - x };
            case 180: return new float[] { 1f - x, 1f - y };
            case 270: return new float[] { 1f - y, x };
            default: return new float[] { x, y };
        }
    }

    // Unit square to TL, TR, BR, BL. Returns null for a degenerate or nonconvex quad.
    static float[] homography(float[] p) {
        if (p == null || p.length != 8) return null;
        for (float v : p) if (!Float.isFinite(v)) return null;
        float sign = 0;
        for (int i = 0; i < 4; i++) {
            int a = 2*i, b = 2*((i+1)%4), c = 2*((i+2)%4);
            float cross = (p[b]-p[a])*(p[c+1]-p[b+1])
                    - (p[b+1]-p[a+1])*(p[c]-p[b]);
            if (Math.abs(cross) < 1e-7f) return null;
            if (i == 0) sign = cross;
            else if (sign * cross < 0) return null;
        }
        float x0=p[0], y0=p[1], x1=p[2], y1=p[3];
        float x2=p[4], y2=p[5], x3=p[6], y3=p[7];
        float dx1=x1-x2, dx2=x3-x2, dx3=x0-x1+x2-x3;
        float dy1=y1-y2, dy2=y3-y2, dy3=y0-y1+y2-y3;
        float det=dx1*dy2-dx2*dy1, g=0, h=0;
        if (Math.abs(dx3)+Math.abs(dy3)>1e-7f) {
            if (Math.abs(det)<1e-8f) return null;
            g=(dx3*dy2-dx2*dy3)/det;
            h=(dx1*dy3-dx3*dy1)/det;
        }
        if (1+g <= 1e-6f || 1+h <= 1e-6f || 1+g+h <= 1e-6f) return null;
        return new float[] { x1-x0+g*x1, x3-x0+h*x3, x0,
                y1-y0+g*y1, y3-y0+h*y3, y0, g, h, 1 };
    }

    // Map a point on the unit square through a homography.
    static float[] project(float[] h, float u, float v) {
        float w=h[6]*u+h[7]*v+h[8];
        return new float[] { (h[0]*u+h[1]*v+h[2])/w,
                (h[3]*u+h[4]*v+h[5])/w, w };
    }

    // Scale around the texture center to crop or letterbox a video in a target.
    static float[] videoScale(float targetAspect, float videoAspect, boolean cover) {
        float ratio = targetAspect / videoAspect;
        if (cover) return new float[] { Math.min(1f, ratio), Math.min(1f, 1f/ratio) };
        return new float[] { Math.max(1f, ratio), Math.max(1f, 1f/ratio) };
    }
}
