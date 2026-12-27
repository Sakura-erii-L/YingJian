package com.yingjian.ar;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import org.opencv.calib3d.Calib3d;
import org.opencv.core.Core;
import org.opencv.core.CvType;
import org.opencv.core.DMatch;
import org.opencv.core.KeyPoint;
import org.opencv.core.Mat;
import org.opencv.core.MatOfByte;
import org.opencv.core.MatOfDMatch;
import org.opencv.core.MatOfFloat;
import org.opencv.core.MatOfKeyPoint;
import org.opencv.core.MatOfPoint2f;
import org.opencv.core.Point;
import org.opencv.core.Size;
import org.opencv.features2d.BFMatcher;
import org.opencv.features2d.ORB;
import org.opencv.video.Video;

/**
 * Single-threaded planar image recognizer. Load OpenCV before construction.
 * Input images must be upright CV_8UC1. The caller owns input Mats.
 * A Result's corners are normalized to the entire input frame, clockwise from top left
 * in reference-image coordinates. An unconfirmed result must not start playback.
 */
public final class Vision implements AutoCloseable {
    public static final class Result {
        public final String id;
        public final float[] quad;
        public final boolean confirmed;
        public final int inliers;
        private Result(String id, float[] quad, boolean confirmed, int inliers) {
            this.id = id;
            this.quad = quad;
            this.confirmed = confirmed;
            this.inliers = inliers;
        }
    }

    private static final int REF_SIDE = 1024, FRAME_SIDE = 960;
    private static final int REF_FEATURES = 800, FRAME_FEATURES = 1400;
    private static final int MIN_INLIERS = 18, CANDIDATES = 8;
    private static final long RELOCALIZE_MS = 500;
    private final ORB orb;
    private final BFMatcher matcher;
    private final LinkedHashMap<String, Ref> refs = new LinkedHashMap<String, Ref>();
    private static final int WORD_COUNT = 12 * 65536;
    // Dense bitsets avoid one Java object per word. Allocate only for larger albums.
    private int[] postings = new int[0];
    private int postingGroups;
    private final ArrayList<Ref> numbered = new ArrayList<Ref>();
    private Mat previous;
    private Point[] trackSource, trackFrame;
    private Ref tracked;
    private float[] lastQuad;
    private String pendingId;
    private long lastRecognition, lastTime;
    private int frameWidth, frameHeight;
    private boolean closed;

    private static final class Features implements AutoCloseable {
        final Mat desc;
        final Point[] points;
        Features(Mat desc, Point[] points) { this.desc = desc; this.points = points; }
        public void close() { desc.release(); }
    }
    private static final class Ref {
        String id;
        int width, height;
        Mat desc;
        Point[] points;
    }
    private static final class Match {
        Ref ref;
        Point[] source, frame;
        float[] quad;
        int count;
    }

    public Vision() {
        orb = ORB.create(1800, 1.2f, 8, 19, 0, 2, ORB.HARRIS_SCORE, 31, 12);
        matcher = BFMatcher.create(Core.NORM_HAMMING, false);
    }

    private static void requireGray(Mat gray) {
        if (gray == null || gray.empty() || gray.type() != CvType.CV_8UC1 ||
                gray.cols() < 32 || gray.rows() < 32)
            throw new IllegalArgumentException("Expected a nonempty CV_8UC1 image at least 32 pixels per side");
    }
    private void requireOpen() {
        if (closed) throw new IllegalStateException("Vision is closed");
    }
    private static Mat scaled(Mat input, int side) {
        int longest = Math.max(input.cols(), input.rows());
        if (longest <= side) return input.clone();
        double scale = (double) side / longest;
        Mat result = new Mat();
        org.opencv.imgproc.Imgproc.resize(input, result,
            new Size(Math.max(1, Math.round(input.cols() * scale)),
                     Math.max(1, Math.round(input.rows() * scale))), 0, 0,
            org.opencv.imgproc.Imgproc.INTER_AREA);
        return result;
    }

    // Small camera frames are upsampled to keep the ORB scale range comparable
    // to reference images. Coordinates remain relative to the resized frame.
    private static Mat cameraImage(Mat input) {
        int longest = Math.max(input.cols(), input.rows());
        if (longest >= 640) return scaled(input, FRAME_SIDE);
        double scale = 640.0 / longest;
        Mat result = new Mat();
        org.opencv.imgproc.Imgproc.resize(input, result,
            new Size(Math.max(1, Math.round(input.cols() * scale)),
                     Math.max(1, Math.round(input.rows() * scale))), 0, 0,
            org.opencv.imgproc.Imgproc.INTER_LINEAR);
        return result;
    }

    /** Number of spatially distributed features retained for a reference. */
    public static int quality(Mat gray) {
        requireGray(gray);
        ORB detector = ORB.create(1800, 1.2f, 8, 19, 0, 2, ORB.HARRIS_SCORE, 31, 12);
        Mat image = scaled(gray, REF_SIDE);
        try (Features f = extract(detector, image, true)) {
            return coverage(f.points,image.cols(),image.rows()) < 4 ? 0 : f.points.length;
        } finally {
            image.release();
            detector.clear();
        }
    }

    private static Features extract(ORB detector, Mat image, boolean reference) {
        MatOfKeyPoint keys = new MatOfKeyPoint();
        Mat descriptors = new Mat();
        Mat mask = new Mat();
        try {
            detector.detectAndCompute(image, mask, keys, descriptors);
            KeyPoint[] kp = keys.toArray();
            ArrayList<Integer> selected = new ArrayList<Integer>();
            if (reference) {
                @SuppressWarnings("unchecked")
                ArrayList<Integer>[] tiles = new ArrayList[16];
                for (int i = 0; i < 16; i++) tiles[i] = new ArrayList<Integer>();
                for (int i = 0; i < kp.length; i++) {
                    int x = Math.min(3, Math.max(0, (int)(kp[i].pt.x * 4 / image.cols())));
                    int y = Math.min(3, Math.max(0, (int)(kp[i].pt.y * 4 / image.rows())));
                    tiles[y * 4 + x].add(i);
                }
                for (ArrayList<Integer> tile : tiles) {
                    Collections.sort(tile, new Comparator<Integer>() {
                        public int compare(Integer a, Integer b) {
                            int c = Float.compare(kp[b].response, kp[a].response);
                            return c != 0 ? c : Integer.compare(a, b);
                        }
                    });
                    selected.addAll(tile.subList(0, Math.min(50, tile.size())));
                }
            } else {
                for (int i = 0; i < Math.min(FRAME_FEATURES, kp.length); i++) selected.add(i);
            }
            Mat out = new Mat(selected.size(), descriptors.empty() ? 32 : descriptors.cols(), CvType.CV_8UC1);
            Point[] points = new Point[selected.size()];
            if (!selected.isEmpty()) {
                int stride = descriptors.cols();
                byte[] all = new byte[descriptors.rows() * stride];
                byte[] retained = new byte[selected.size() * stride];
                descriptors.get(0, 0, all);
                for (int j = 0; j < selected.size(); j++) {
                    int i = selected.get(j);
                    points[j] = new Point(kp[i].pt.x, kp[i].pt.y);
                    System.arraycopy(all, i * stride, retained, j * stride, stride);
                }
                out.put(0, 0, retained);
            }
            return new Features(out, points);
        } finally {
            keys.release();
            descriptors.release();
            mask.release();
        }
    }

    /** Add or replace an ID. Low-texture references are rejected. */
    public void add(String id, Mat gray) {
        requireOpen();
        requireGray(gray);
        if (id == null || id.length() == 0) throw new IllegalArgumentException("Empty ID");
        Mat image = scaled(gray, REF_SIDE);
        try (Features f = extract(orb, image, true)) {
            if (f.points.length < 50 || coverage(f.points, image.cols(), image.rows()) < 4)
                throw new IllegalArgumentException("Reference has too few distributed features");
            Ref ref = new Ref();
            ref.id = id;
            ref.width = image.cols();
            ref.height = image.rows();
            ref.desc = f.desc.clone();
            ref.points = f.points;
            Ref old = refs.put(id, ref);
            if (old != null) {
                old.desc.release();
                rebuildIndex();
            } else {
                int index = numbered.size();
                numbered.add(ref);
                if (numbered.size() > CANDIDATES &&
                    (numbered.size() == CANDIDATES + 1 || (numbered.size() + 31) / 32 > postingGroups)) rebuildIndex();
                else if (postingGroups > 0) indexRef(ref, index);
            }
            reset();
        } finally {
            image.release();
        }
    }

    // Twelve disjoint 16-bit subwords from each ORB descriptor form a bounded
    // binary vocabulary. A photo votes at most once for each subword.
    private static int[] words(Mat desc) {
        if (desc.empty()) return new int[0];
        byte[] data = new byte[(int)(desc.total() * desc.channels())];
        desc.get(0, 0, data);
        HashSet<Integer> unique = new HashSet<Integer>();
        int stride = desc.cols();
        for (int row = 0; row < desc.rows(); row++) {
            int offset = row * stride;
            for (int part = 0; part < 12; part++) {
                int i = offset + part * 2;
                int word = ((data[i] & 255) << 8) | (data[i + 1] & 255);
                unique.add((part << 16) | word);
            }
        }
        int[] result = new int[unique.size()];
        int n = 0;
        for (Integer word : unique) result[n++] = word;
        Arrays.sort(result);
        return result;
    }
    private void rebuildIndex() {
        numbered.clear();
        numbered.addAll(refs.values());
        postingGroups = numbered.size() <= CANDIDATES ? 0 : (numbered.size() + 31) / 32;
        postings = new int[WORD_COUNT * postingGroups];
        if (postingGroups > 0)
            for (int i = 0; i < numbered.size(); i++) indexRef(numbered.get(i), i);
    }
    private void indexRef(Ref ref, int index) {
        for (int word : words(ref.desc))
            postings[word * postingGroups + index / 32] |= 1 << (index % 32);
    }
    private List<Ref> candidates(Mat desc) {
        if (numbered.size() <= CANDIDATES) return new ArrayList<Ref>(numbered);
        double[] scores = new double[numbered.size()];
        for (int word : words(desc)) {
            int offset = word * postingGroups, count = 0;
            for (int g = 0; g < postingGroups; g++) count += Integer.bitCount(postings[offset + g]);
            if (count == 0) continue;
            double weight = 1.0 + Math.log((numbered.size() + 1.0) / (count + 1.0));
            for (int g = 0; g < postingGroups; g++) {
                int bits = postings[offset + g];
                while (bits != 0) {
                    int bit = Integer.numberOfTrailingZeros(bits);
                    scores[g * 32 + bit] += weight;
                    bits &= bits - 1;
                }
            }
        }
        ArrayList<Integer> order = new ArrayList<Integer>();
        for (int i = 0; i < scores.length; i++) order.add(i);
        Collections.sort(order, new Comparator<Integer>() {
            public int compare(Integer a, Integer b) {
                int c = Double.compare(scores[b], scores[a]);
                return c != 0 ? c : Integer.compare(a, b);
            }
        });
        ArrayList<Ref> out = new ArrayList<Ref>();
        for (int i = 0; i < CANDIDATES; i++) out.add(numbered.get(order.get(i)));
        if (tracked != null && !out.contains(tracked)) out.add(tracked);
        return out;
    }

    private static int coverage(Point[] pts, int w, int h) {
        int bits = 0;
        for (Point p : pts) {
            int x = Math.max(0, Math.min(2, (int)(3 * p.x / w)));
            int y = Math.max(0, Math.min(2, (int)(3 * p.y / h)));
            bits |= 1 << (y * 3 + x);
        }
        return Integer.bitCount(bits);
    }
    private static int[] ratioMatches(List<MatOfDMatch> rows, int count) {
        int[] result = new int[count];
        Arrays.fill(result, -1);
        for (MatOfDMatch row : rows) {
            DMatch[] m = row.toArray();
            if (m.length >= 2 && m[0].distance < .75f * m[1].distance)
                result[m[0].queryIdx] = m[0].trainIdx;
        }
        return result;
    }
    private static void releaseMatches(List<MatOfDMatch> matches) {
        for (MatOfDMatch m : matches) m.release();
    }

    private Match match(Ref ref, Features frame, int width, int height) {
        if (frame.points.length < 2) return null;
        List<MatOfDMatch> forward = new ArrayList<MatOfDMatch>();
        List<MatOfDMatch> reverse = new ArrayList<MatOfDMatch>();
        try {
            matcher.knnMatch(ref.desc, frame.desc, forward, 2);
            int[] f = ratioMatches(forward, ref.points.length);
            int n = 0;
            for (int v : f) if (v >= 0) n++;
            if (n < MIN_INLIERS) return null;
            matcher.knnMatch(frame.desc, ref.desc, reverse, 2);
            int[] r = ratioMatches(reverse, frame.points.length);
            ArrayList<Point> source = new ArrayList<Point>(), target = new ArrayList<Point>();
            for (int i = 0; i < f.length; i++) {
                int j = f[i];
                if (j >= 0 && j < r.length && r[j] == i) {
                    source.add(ref.points[i]); target.add(frame.points[j]);
                }
            }
            return geometry(ref, source.toArray(new Point[0]), target.toArray(new Point[0]),
                width, height, MIN_INLIERS, .45);
        } finally {
            releaseMatches(forward);
            releaseMatches(reverse);
        }
    }

    private static double signedArea(float[] q) {
        double area = 0;
        for (int i = 0; i < 4; i++) {
            int j = (i + 1) % 4;
            area += q[2*i] * q[2*j+1] - q[2*j] * q[2*i+1];
        }
        return area * .5;
    }
    private static boolean validQuad(float[] q) {
        for (float v : q) if (Float.isNaN(v) || Float.isInfinite(v) || v < -.22f || v > 1.22f) return false;
        double area = signedArea(q);
        if (area < .025 || area > 1.45) return false;
        for (int i = 0; i < 4; i++) {
            int j = (i+1)%4, k = (i+2)%4;
            double cross = (q[2*j]-q[2*i])*(q[2*k+1]-q[2*j+1])
                         - (q[2*j+1]-q[2*i+1])*(q[2*k]-q[2*j]);
            if (cross < .004) return false;
        }
        return true;
    }
    private static Match geometry(Ref ref, Point[] source, Point[] target,
            int width, int height, int minCount, double minRatio) {
        if (source.length < minCount || source.length != target.length) return null;
        MatOfPoint2f src = new MatOfPoint2f(source), dst = new MatOfPoint2f(target);
        Mat mask = new Mat(), h = new Mat();
        try {
            Mat found = Calib3d.findHomography(src, dst, Calib3d.RANSAC, 3.0, mask, 2000, .995);
            h.release();
            h = found;
            if (h.empty() || h.rows() != 3 || mask.empty()) return null;
            byte[] flags = new byte[(int)mask.total()];
            mask.get(0, 0, flags);
            ArrayList<Point> goodS = new ArrayList<Point>(), goodT = new ArrayList<Point>();
            for (int i = 0; i < flags.length && i < source.length; i++) {
                if (flags[i] != 0) { goodS.add(source[i]); goodT.add(target[i]); }
            }
            if (goodS.size() < minCount || goodS.size() < minRatio * source.length ||
                coverage(goodS.toArray(new Point[0]), ref.width, ref.height) < 4) return null;
            double[] m = new double[9];
            h.get(0, 0, m);
            double[] corners = {0, 0, ref.width-1, 0, ref.width-1, ref.height-1, 0, ref.height-1};
            float[] quad = new float[8];
            for (int i = 0; i < 4; i++) {
                double x = corners[2*i], y = corners[2*i+1];
                double z = m[6]*x + m[7]*y + m[8];
                if (Math.abs(z) < 1e-8) return null;
                quad[2*i] = (float)((m[0]*x + m[1]*y + m[2]) / z / width);
                quad[2*i+1] = (float)((m[3]*x + m[4]*y + m[5]) / z / height);
            }
            if (!validQuad(quad)) return null;
            Match result = new Match();
            result.ref = ref; result.quad = quad; result.count = goodS.size();
            result.source = goodS.toArray(new Point[0]);
            result.frame = goodT.toArray(new Point[0]);
            return result;
        } finally {
            src.release(); dst.release(); mask.release(); h.release();
        }
    }

    private Match track(Mat image) {
        if (previous == null || tracked == null || trackFrame == null || trackFrame.length < 14) return null;
        MatOfPoint2f start = new MatOfPoint2f(trackFrame);
        MatOfPoint2f end = new MatOfPoint2f(), back = new MatOfPoint2f();
        MatOfByte ok = new MatOfByte(), backOk = new MatOfByte();
        MatOfFloat err = new MatOfFloat(), backErr = new MatOfFloat();
        try {
            Video.calcOpticalFlowPyrLK(previous, image, start, end, ok, err);
            if (end.empty()) return null;
            Video.calcOpticalFlowPyrLK(image, previous, end, back, backOk, backErr);
            Point[] next = end.toArray(), returned = back.toArray();
            byte[] status = ok.toArray(), reverse = backOk.toArray();
            float[] errors = err.toArray();
            ArrayList<Point> s = new ArrayList<Point>(), t = new ArrayList<Point>();
            for (int i = 0; i < trackFrame.length && i < next.length && i < returned.length; i++) {
                if (status[i] == 0 || reverse[i] == 0 || errors[i] > 25) continue;
                Point p = next[i], b = returned[i], a = trackFrame[i];
                if (p.x < 1 || p.y < 1 || p.x >= image.cols()-1 || p.y >= image.rows()-1 ||
                    Math.hypot(b.x-a.x, b.y-a.y) > 1.5) continue;
                s.add(trackSource[i]); t.add(p);
            }
            if (s.size() < Math.max(14, (int)Math.ceil(trackFrame.length * .55))) return null;
            Match m = geometry(tracked, s.toArray(new Point[0]), t.toArray(new Point[0]),
                image.cols(), image.rows(), 14, .65);
            if (m == null) return null;
            double jump = 0;
            for (int i = 0; i < 4; i++)
                jump = Math.max(jump, Math.hypot(m.quad[2*i]-lastQuad[2*i], m.quad[2*i+1]-lastQuad[2*i+1]));
            if (jump > .25) return null;
            return m;
        } finally {
            start.release(); end.release(); back.release(); ok.release(); backOk.release();
            err.release(); backErr.release();
        }
    }

    private Match recognize(Mat image) {
        if (numbered.isEmpty()) return null;
        try (Features frame = extract(orb, image, false)) {
            if (frame.points.length < MIN_INLIERS) return null;
            Match best = null, second = null;
            for (Ref ref : candidates(frame.desc)) {
                Match m = match(ref, frame, image.cols(), image.rows());
                if (m == null) continue;
                if (best == null || m.count > best.count) { second = best; best = m; }
                else if (second == null || m.count > second.count) second = m;
            }
            // A near tie can be two copies or two visually similar photos.
            if (best != null && second != null && best.count < 1.3 * second.count) return null;
            return best;
        }
    }

    private void install(Match m, Mat image) {
        if (previous != null) previous.release();
        previous = image.clone();
        tracked = m.ref; trackSource = m.source; trackFrame = m.frame; lastQuad = m.quad.clone();
    }
    private void clearTrack() {
        if (previous != null) { previous.release(); previous = null; }
        tracked = null; trackSource = null; trackFrame = null; lastQuad = null;
    }

    /**
     * Process the newest upright camera frame on the same thread as add/reset.
     * elapsedRealtimeMs must be monotonic. A null result means no reliable target.
     */
    public Result process(Mat uprightGray, long elapsedRealtimeMs) {
        requireOpen();
        requireGray(uprightGray);
        if (previous != null && (elapsedRealtimeMs < lastTime ||
            elapsedRealtimeMs - lastTime > 350 ||
            uprightGray.cols() != frameWidth || uprightGray.rows() != frameHeight)) reset();
        frameWidth = uprightGray.cols(); frameHeight = uprightGray.rows();
        Mat image = cameraImage(uprightGray);
        try {
            boolean relocalize = tracked == null || elapsedRealtimeMs - lastRecognition >= RELOCALIZE_MS;
            Match m = relocalize ? null : track(image);
            boolean confirmed = false;
            if (m != null) {
                confirmed = true;
            } else {
                m = recognize(image);
                lastRecognition = elapsedRealtimeMs;
                if (m != null) confirmed = m.ref.id.equals(pendingId);
            }
            lastTime = elapsedRealtimeMs;
            if (m == null) {
                clearTrack();
                pendingId = null;
                return null;
            }
            pendingId = m.ref.id;
            install(m, image);
            return new Result(m.ref.id, m.quad.clone(), confirmed, m.count);
        } finally {
            image.release();
        }
    }

    /** Clear temporal state while retaining the reference index. */
    public void reset() {
        requireOpen();
        clearTrack();
        pendingId = null; lastRecognition = 0; lastTime = 0;
        frameWidth = 0; frameHeight = 0;
    }

    @Override public void close() {
        if (closed) return;
        clearTrack();
        for (Ref r : refs.values()) r.desc.release();
        refs.clear(); numbered.clear(); postings = new int[0]; postingGroups = 0;
        matcher.clear(); orb.clear();
        closed = true;
    }
}
