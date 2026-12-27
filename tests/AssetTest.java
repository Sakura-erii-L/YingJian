package com.yingjian.ar;

import java.io.File;
import java.util.Arrays;
import nu.pattern.OpenCV;
import org.opencv.core.Core;
import org.opencv.core.Mat;
import org.opencv.core.Size;
import org.opencv.imgcodecs.Imgcodecs;
import org.opencv.imgproc.Imgproc;

/**
 * Offline integration test against the app's actual photographic fixtures.
 * Run with the OpenPnP OpenCV desktop jar and an optional assets directory argument.
 */
public final class AssetTest {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
    private static Vision.Result identify(Vision vision, Mat frame, String name) {
        vision.reset();
        long start = System.nanoTime();
        Vision.Result r = vision.process(frame, 1000);
        double initialMs = (System.nanoTime() - start) / 1e6;
        check(r != null && "lake".equals(r.id), name + " recognition failed");
        check(!r.confirmed && r.inliers >= 18, name + " invalid initial result");
        Vision.Result second = vision.process(frame, 1033);
        check(second != null && second.confirmed, name + " confirmation failed");
        System.out.printf("%s: %d inliers, %.1f ms initial, quad %s%n",
            name, r.inliers, initialMs, Arrays.toString(r.quad));
        return r;
    }
    private static void closeQuad(float[] a, float[] b, float tolerance, String name) {
        check(a.length == 8 && b.length == 8, name + " corner count");
        for (int i = 0; i < 8; i++)
            check(Math.abs(a[i] - b[i]) < tolerance, name + " corner " + i + " differs: " + a[i] + " vs " + b[i]);
    }
    public static void main(String[] args) {
        OpenCV.loadLocally();
        Core.setNumThreads(1);
        Core.setRNGSeed(3845);
        File assets = new File(args.length == 0 ? "YingJian/app/src/main/assets" : args[0]);
        Mat reference = Imgcodecs.imread(new File(assets, "lake.jpg").getPath(), Imgcodecs.IMREAD_GRAYSCALE);
        Mat scene = Imgcodecs.imread(new File(assets, "scene.jpg").getPath(), Imgcodecs.IMREAD_GRAYSCALE);
        Mat resized = new Mat(), rotated = new Mat();
        try (Vision vision = new Vision()) {
            check(!reference.empty() && !scene.empty(), "Missing lake.jpg or scene.jpg");
            int quality = Vision.quality(reference);
            check(quality >= 100, "Reference quality too low");
            System.out.println("Reference distributed features: " + quality);
            vision.add("lake", reference);
            Vision.Result original = identify(vision, scene, "Original");
            float[] expected = {.174f,.103f, .881f,.171f, .862f,.930f, .083f,.771f};
            closeQuad(original.quad, expected, .035f, "Original fixture");
            for (double scale : new double[]{.75, .50}) {
                Imgproc.resize(scene, resized, new Size(), scale, scale, Imgproc.INTER_AREA);
                Vision.Result scaled = identify(vision, resized, "Scale " + scale);
                closeQuad(scaled.quad, original.quad, .035f, "Scale " + scale);
            }
            Core.rotate(scene, rotated, Core.ROTATE_90_CLOCKWISE);
            Vision.Result clockwise = identify(vision, rotated, "90 degrees clockwise");
            float[] expectedRotated = new float[8];
            for (int i = 0; i < 4; i++) {
                expectedRotated[2*i] = 1 - original.quad[2*i+1];
                expectedRotated[2*i+1] = original.quad[2*i];
            }
            closeQuad(clockwise.quad, expectedRotated, .035f, "Clockwise rotation");
            Core.rotate(scene, rotated, Core.ROTATE_90_COUNTERCLOCKWISE);
            Vision.Result counter = identify(vision, rotated, "90 degrees counterclockwise");
            for (int i = 0; i < 4; i++) {
                expectedRotated[2*i] = original.quad[2*i+1];
                expectedRotated[2*i+1] = 1 - original.quad[2*i];
            }
            closeQuad(counter.quad, expectedRotated, .035f, "Counterclockwise rotation");
            System.out.println("AssetTest passed");
        } finally {
            reference.release(); scene.release(); resized.release(); rotated.release();
        }
    }
}
