package com.rinha.fraud.domain.search;

import com.rinha.fraud.infra.dataset.VectorQuantizer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.Random;

/**
 * Inverted File (IVF) index for approximate k-nearest-neighbor search
 * over the 3M quantized reference vectors (SPEC-04).
 *
 * <p>Build strategy:
 * <ol>
 *   <li>k-means++ on a sample of {@value #SAMPLE_SIZE} vectors → K centroids</li>
 *   <li>Assign all N vectors to nearest centroid (SIMD-accelerated)</li>
 *   <li>Build inverted lists (flat packed int[])</li>
 * </ol>
 *
 * <p>Query strategy:
 * <ol>
 *   <li>SIMD distance to all K centroids → pick nprobe nearest</li>
 *   <li>Scalar int8 distance within each selected cluster</li>
 *   <li>Max-heap of size k tracks the k best candidates</li>
 * </ol>
 */
@Component
public class IvfIndex implements VectorIndex {

    private static final Logger log = LoggerFactory.getLogger(IvfIndex.class);

    // Production defaults (overridable via package-private constructor for tests)
    static final int DEFAULT_K       = 1024;
    static final int DEFAULT_NPROBE  = 32;
    static final int DEFAULT_SAMPLE  = 500_000;
    static final int DEFAULT_MAXITER = 20;
    private static final int DIMS    = QuantizedDataset.DIMS;

    private final int k;
    private final int nprobe;
    private final int sampleSize;
    private final int maxIter;

    // Built state (written once in build(), read-only afterwards)
    private float[]   centroids;    // [k * DIMS]
    private int[]     listOffsets;  // [k]
    private int[]     listSizes;    // [k]
    private int[]     flatLists;    // [N]
    private QuantizedDataset dataset;
    private volatile boolean ready = false;

    /** Production constructor (used by Spring). */
    public IvfIndex() {
        this(DEFAULT_K, DEFAULT_NPROBE, DEFAULT_SAMPLE, DEFAULT_MAXITER);
    }

    /** Test constructor — allows small K/nprobe/sample. */
    public IvfIndex(int k, int nprobe, int sampleSize, int maxIter) {
        this.k          = k;
        this.nprobe     = nprobe;
        this.sampleSize = sampleSize;
        this.maxIter    = maxIter;
    }

    // =========================================================================
    // Build
    // =========================================================================

    @Override
    public void build(QuantizedDataset dataset) {
        this.dataset = dataset;
        int n = dataset.size();

        log.info("[STARTUP] Starting k-means sampling ({} vectors, K={})...",
            Math.min(sampleSize, n), k);

        centroids = runKMeans(dataset, Math.min(sampleSize, n));

        log.info("[STARTUP] Assigning all {} vectors to clusters...", n);
        assignAllVectors(dataset);

        // Sanity check
        byte[] testQuery = new byte[DIMS];
        int[]  testResult = executeQuery(testQuery, 5);
        assert testResult.length > 0 : "Sanity query returned no results";

        ready = true;
        log.info("[STARTUP] IVF index ready: {} clusters, avg size {}",
            k, n / k);
    }

    @Override
    public boolean isReady() { return ready; }

    // =========================================================================
    // Query
    // =========================================================================

    @Override
    public int[] query(byte[] queryVec, int neighbors) {
        return executeQuery(queryVec, neighbors);
    }

    private int[] executeQuery(byte[] queryVec, int neighbors) {
        // Dequantize query to float[14] for centroid scan
        float[] qFloat = new float[DIMS];
        for (int d = 0; d < DIMS; d++) {
            qFloat[d] = VectorQuantizer.dequantize(queryVec[d]);
        }

        // 1. SIMD distance to all K centroids
        float[] centDists = new float[k];
        for (int c = 0; c < k; c++) {
            centDists[c] = DistanceCalculator.floatDistSq(qFloat, centroids, c * DIMS);
        }

        // 2. Select nprobe nearest centroids
        int[] nearest = DistanceCalculator.partialArgSort(centDists, nprobe);

        // 3. Max-heap of size neighbors (tracks nearest candidates)
        int[] heapIdx  = new int[neighbors];
        int[] heapDist = new int[neighbors];
        int   heapSize = 0;

        byte[] rawVecs = dataset.rawVectors();

        for (int ci : nearest) {
            int start = listOffsets[ci];
            int end   = start + listSizes[ci];

            for (int pos = start; pos < end; pos++) {
                int vecIdx = flatLists[pos];
                int dist   = DistanceCalculator.int8DistSq(queryVec, rawVecs, vecIdx * DIMS);

                if (heapSize < neighbors) {
                    heapPush(heapIdx, heapDist, heapSize++, vecIdx, dist);
                } else if (dist < heapDist[0]) {
                    heapReplaceTop(heapIdx, heapDist, heapSize, vecIdx, dist);
                }
            }
        }

        return Arrays.copyOf(heapIdx, heapSize);
    }

    // =========================================================================
    // k-means++
    // =========================================================================

    private float[] runKMeans(QuantizedDataset ds, int sample) {
        Random rng = new Random(42L);
        float[] cents = initKMeansPlusPlus(ds, sample, rng);

        for (int iter = 0; iter < maxIter; iter++) {
            int[]   assignments = assignSample(ds, cents, sample);
            float[] newCents    = computeMeans(ds, assignments, sample, cents);
            float   shift       = centroidShift(cents, newCents);
            cents = newCents;
            log.info("[STARTUP] k-means iteration {}/{}, shift={}", iter + 1, maxIter, shift);
            if (shift < 1e-4f) {
                log.info("[STARTUP] k-means converged early at iteration {}", iter + 1);
                break;
            }
        }
        return cents;
    }

    /** k-means++ initialization — D² weighted sampling. */
    private float[] initKMeansPlusPlus(QuantizedDataset ds, int sample, Random rng) {
        float[] cents = new float[k * DIMS];
        byte[]  raw   = ds.rawVectors();
        int     n     = ds.size();

        // First centroid: random from sample
        int first = rng.nextInt(Math.min(sample, n));
        dequantizeInto(raw, first, cents, 0);

        float[] minDist = new float[Math.min(sample, n)];
        Arrays.fill(minDist, Float.MAX_VALUE);

        for (int ci = 1; ci < k; ci++) {
            // Update minimum distances to chosen centroids
            float totalD2 = 0f;
            for (int i = 0; i < Math.min(sample, n); i++) {
                float[] tmp = new float[DIMS];
                dequantizeInto(raw, i, tmp, 0);
                float d = DistanceCalculator.floatDistSq(tmp, cents, (ci - 1) * DIMS);
                if (d < minDist[i]) minDist[i] = d;
                totalD2 += minDist[i];
            }
            // Choose next centroid proportional to D²
            float r      = rng.nextFloat() * totalD2;
            float cumSum = 0f;
            int   chosen = 0;
            for (int i = 0; i < Math.min(sample, n); i++) {
                cumSum += minDist[i];
                if (cumSum >= r) { chosen = i; break; }
            }
            dequantizeInto(raw, chosen, cents, ci * DIMS);
        }
        return cents;
    }

    /** Assign each of the first {@code sample} dataset vectors to nearest centroid. */
    private int[] assignSample(QuantizedDataset ds, float[] cents, int sample) {
        int   n   = Math.min(sample, ds.size());
        int[] asg = new int[n];
        byte[] raw = ds.rawVectors();

        float[] tmp = new float[DIMS];
        for (int i = 0; i < n; i++) {
            dequantizeInto(raw, i, tmp, 0);
            asg[i] = nearestCentroid(tmp, cents);
        }
        return asg;
    }

    /** Recompute centroids as means of their assigned vectors. */
    private float[] computeMeans(QuantizedDataset ds, int[] assignments, int sample, float[] oldCents) {
        float[] sums   = new float[k * DIMS];
        int[]   counts = new int[k];
        byte[]  raw    = ds.rawVectors();
        int     n      = Math.min(sample, ds.size());

        for (int i = 0; i < n; i++) {
            int   c    = assignments[i];
            int   base = i * DIMS;
            int   cBase = c * DIMS;
            counts[c]++;
            for (int d = 0; d < DIMS; d++) {
                sums[cBase + d] += VectorQuantizer.dequantize(raw[base + d]);
            }
        }

        float[] newCents = new float[k * DIMS];
        for (int c = 0; c < k; c++) {
            if (counts[c] == 0) {
                // Empty cluster: keep old centroid to avoid NaN
                System.arraycopy(oldCents, c * DIMS, newCents, c * DIMS, DIMS);
            } else {
                float inv = 1.0f / counts[c];
                for (int d = 0; d < DIMS; d++) {
                    newCents[c * DIMS + d] = sums[c * DIMS + d] * inv;
                }
            }
        }
        return newCents;
    }

    /** Maximum per-dimension centroid movement between iterations. */
    private float centroidShift(float[] a, float[] b) {
        float maxShift = 0f;
        for (int i = 0; i < a.length; i++) {
            float diff = Math.abs(a[i] - b[i]);
            if (diff > maxShift) maxShift = diff;
        }
        return maxShift;
    }

    // =========================================================================
    // Full dataset assignment → inverted lists
    // =========================================================================

    private void assignAllVectors(QuantizedDataset ds) {
        int    n   = ds.size();
        int[]  asg = new int[n];
        int[]  sizes = new int[k];
        byte[] raw = ds.rawVectors();

        float[] tmp = new float[DIMS];
        for (int i = 0; i < n; i++) {
            dequantizeInto(raw, i, tmp, 0);
            int c = nearestCentroid(tmp, centroids);
            asg[i] = c;
            sizes[c]++;
        }

        // Prefix-sum offsets
        listSizes   = sizes;
        listOffsets = new int[k];
        int off = 0;
        for (int c = 0; c < k; c++) {
            listOffsets[c] = off;
            off           += sizes[c];
        }

        // Fill flatLists
        flatLists  = new int[n];
        int[] pos  = Arrays.copyOf(listOffsets, k);
        for (int i = 0; i < n; i++) {
            int c = asg[i];
            flatLists[pos[c]++] = i;
        }
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private int nearestCentroid(float[] vec, float[] cents) {
        int   best = 0;
        float bestD = Float.MAX_VALUE;
        for (int c = 0; c < k; c++) {
            float d = DistanceCalculator.floatDistSq(vec, cents, c * DIMS);
            if (d < bestD) { bestD = d; best = c; }
        }
        return best;
    }

    /** Dequantize vector {@code idx} from raw bytes into {@code dst[dstBase..]}. */
    private static void dequantizeInto(byte[] raw, int idx, float[] dst, int dstBase) {
        int base = idx * DIMS;
        for (int d = 0; d < DIMS; d++) {
            dst[dstBase + d] = VectorQuantizer.dequantize(raw[base + d]);
        }
    }

    // =========================================================================
    // Max-heap primitives (k ≤ 5, so O(log 5) is trivial)
    // =========================================================================

    private static void heapPush(int[] idx, int[] dist, int size, int newIdx, int newDist) {
        idx[size]  = newIdx;
        dist[size] = newDist;
        siftUp(idx, dist, size);
    }

    private static void heapReplaceTop(int[] idx, int[] dist, int size, int newIdx, int newDist) {
        idx[0]  = newIdx;
        dist[0] = newDist;
        siftDown(idx, dist, size);
    }

    /** Sift element at {@code i} upward to restore max-heap. */
    private static void siftUp(int[] idx, int[] dist, int i) {
        while (i > 0) {
            int parent = (i - 1) >> 1;
            if (dist[parent] < dist[i]) {
                swap(idx, dist, parent, i);
                i = parent;
            } else break;
        }
    }

    /** Sift element at 0 downward to restore max-heap. */
    private static void siftDown(int[] idx, int[] dist, int size) {
        int i = 0;
        while (true) {
            int l = (i << 1) + 1;
            int r = l + 1;
            int largest = i;
            if (l < size && dist[l] > dist[largest]) largest = l;
            if (r < size && dist[r] > dist[largest]) largest = r;
            if (largest == i) break;
            swap(idx, dist, i, largest);
            i = largest;
        }
    }

    private static void swap(int[] idx, int[] dist, int a, int b) {
        int ti = idx[a];  idx[a]  = idx[b];  idx[b]  = ti;
        int td = dist[a]; dist[a] = dist[b]; dist[b] = td;
    }
}
