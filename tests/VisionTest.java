package com.yingjian.ar;
import java.util.Random;
import nu.pattern.OpenCV;
import org.opencv.core.Core;
import org.opencv.core.CvType;
import org.opencv.core.Mat;
import org.opencv.core.MatOfPoint2f;
import org.opencv.core.Point;
import org.opencv.core.Scalar;
import org.opencv.core.Size;
import org.opencv.imgproc.Imgproc;

/** Desktop smoke/integration test. Run with assertions enabled and OpenPnP OpenCV on classpath. */
public final class VisionTest {
    private static final int W = 960, H = 720;
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
    private static Mat picture(int seed) {
        Random r = new Random(seed);
        Mat image = new Mat(480, 680, CvType.CV_8UC1, new Scalar(125));
        for (int i = 0; i < 350; i++) {
            int x = 8 + r.nextInt(664), y = 8 + r.nextInt(464);
            int shade = 20 + r.nextInt(218), radius = 2 + r.nextInt(18);
            Scalar color = new Scalar(shade);
            if (i % 3 == 0) {
                Imgproc.line(image, new Point(x,y), new Point(Math.min(677,x+radius*2),
                    Math.min(477,y+radius)), color, 1 + r.nextInt(3), Imgproc.LINE_AA);
            } else if (i % 3 == 1) {
                Imgproc.circle(image, new Point(x,y), radius, color, r.nextBoolean() ? -1 : 2, Imgproc.LINE_AA);
            } else {
                Imgproc.rectangle(image, new Point(x,y), new Point(Math.min(677,x+radius),
                    Math.min(477,y+radius)), color, 2, Imgproc.LINE_AA);
            }
        }
        for (int row = 0; row < 4; row++)
            Imgproc.putText(image, "P" + seed + "-" + r.nextInt(9000), new Point(30,70+row*110),
                Imgproc.FONT_HERSHEY_SIMPLEX, .8, new Scalar(235), 2, Imgproc.LINE_AA, false);
        return image;
    }
    private static Mat scene(Mat photo, Point[] corners) {
        MatOfPoint2f src = new MatOfPoint2f(new Point(0,0), new Point(photo.cols()-1,0),
            new Point(photo.cols()-1,photo.rows()-1), new Point(0,photo.rows()-1));
        MatOfPoint2f dst = new MatOfPoint2f(corners);
        Mat transform = Imgproc.getPerspectiveTransform(src, dst);
        Mat warp = new Mat(), maskWarp = new Mat(), mask = new Mat(photo.rows(), photo.cols(), CvType.CV_8UC1, new Scalar(255));
        Mat result = new Mat(H, W, CvType.CV_8UC1, new Scalar(95));
        try {
            Imgproc.warpPerspective(photo, warp, transform, new Size(W,H));
            Imgproc.warpPerspective(mask, maskWarp, transform, new Size(W,H), Imgproc.INTER_NEAREST);
            warp.copyTo(result, maskWarp);
            return result;
        } finally {
            src.release(); dst.release(); transform.release(); warp.release(); maskWarp.release(); mask.release();
        }
    }
    private static Point[] corners(double dx, double dy) {
        return new Point[] {new Point(160+dx,115+dy), new Point(785+dx,146+dy),
            new Point(749+dx,585+dy), new Point(186+dx,556+dy)};
    }
    private static void checkQuad(Vision.Result result, Point[] expected, double tolerance) {
        double worst = 0;
        for (int i = 0; i < 4; i++) {
            double d = Math.hypot(result.quad[2*i]*W-expected[i].x, result.quad[2*i+1]*H-expected[i].y);
            worst = Math.max(worst, d);
        }
        check(worst < tolerance, "Corner error " + worst + " pixels");
    }
    public static void main(String[] args) {
        OpenCV.loadLocally();
        Core.setNumThreads(1);
        Core.setRNGSeed(3845);
        Mat reference = picture(42);
        Mat blank = new Mat(480,680,CvType.CV_8UC1,new Scalar(128));
        long started = System.nanoTime();
        try (Vision v = new Vision()) {
            check(Vision.quality(reference) >= 100, "Textured image must have features");
            check(Vision.quality(blank) == 0, "Blank image must have no features");
            try {
                v.add("blank", blank);
                throw new AssertionError("Blank reference accepted");
            } catch (IllegalArgumentException expected) { }
            v.add("target", reference);
            for (int i = 0; i < 49; i++) {
                Mat p = picture(100+i);
                try { v.add("distractor-" + i, p); } finally { p.release(); }
            }
            Point[] c0 = corners(0,0);
            Mat f0 = scene(reference, c0);
            try {
                Vision.Result first = v.process(f0, 1000);
                check(first != null && first.id.equals("target"), "First recognition failed");
                check(!first.confirmed, "First observation must be provisional");
                checkQuad(first, c0, 10);
            } finally { f0.release(); }
            Point[] c1 = corners(8,5);
            Mat f1 = scene(reference, c1);
            try {
                Vision.Result tracked = v.process(f1, 1033);
                check(tracked != null && tracked.id.equals("target") && tracked.confirmed, "Tracking failed");
                checkQuad(tracked, c1, 12);
            } finally { f1.release(); }
            Mat intermediate = scene(reference, corners(12,8));
            try {
                Vision.Result tracked = v.process(intermediate, 1280);
                check(tracked != null && tracked.confirmed, "Intermediate tracking failed");
            } finally { intermediate.release(); }
            Point[] c2 = corners(16,10);
            Mat f2 = scene(reference, c2);
            try {
                Vision.Result relocated = v.process(f2, 1550);
                check(relocated != null && relocated.id.equals("target") && relocated.confirmed, "Relocalization failed");
                checkQuad(relocated, c2, 10);
            } finally { f2.release(); }
            Mat emptyFrame = new Mat(H,W,CvType.CV_8UC1,new Scalar(95));
            try {
                check(v.process(emptyFrame, 1583) == null, "Target loss should clear tracking");
                check(v.process(emptyFrame, 1616) == null, "Blank frame should stay unrecognized");
            } finally { emptyFrame.release(); }
            Mat unrelated = picture(9999);
            Mat unknown = scene(unrelated, c0);
            try { check(v.process(unknown, 1650) == null, "Unrelated photo falsely recognized"); }
            finally { unknown.release(); unrelated.release(); }
            Mat reacquire = scene(reference, c0);
            try {
                Vision.Result again = v.process(reacquire, 1700);
                check(again != null && again.id.equals("target") && !again.confirmed, "Reacquisition must be provisional");
                v.reset();
                Vision.Result afterReset = v.process(reacquire, 1733);
                check(afterReset != null && !afterReset.confirmed, "Reset must clear confirmation");
            } finally { reacquire.release(); }
            // Query several other positions in the retrieval index with rotated views.
            Point[] rotated = {new Point(710,75), new Point(710,645),
                new Point(300,645), new Point(300,75)};
            for (int i : new int[]{0, 7, 19, 34, 48}) {
                Mat p = picture(100+i);
                Mat f = scene(p, rotated);
                try {
                    Imgproc.GaussianBlur(f, f, new Size(3,3), .6);
                    v.reset();
                    Vision.Result found = v.process(f, 2000 + i);
                    check(found != null && found.id.equals("distractor-" + i),
                        "Rotated retrieval failed for " + i);
                    checkQuad(found, rotated, 14);
                } finally { p.release(); f.release(); }
            }
            // Same image under two IDs is ambiguous and must never auto-select.
            v.add("duplicate", reference);
            Mat ambiguous = scene(reference, c0);
            try { check(v.process(ambiguous, 1800) == null, "Duplicate IDs must be rejected"); }
            finally { ambiguous.release(); }
        } finally {
            reference.release(); blank.release();
        }
        System.out.printf("VisionTest passed: 50-reference index, perspective, tracking, relocalization, loss, negatives, duplicates (%.2fs)%n",
            (System.nanoTime()-started)/1e9);
    }
}
