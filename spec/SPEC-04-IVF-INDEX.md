# SPEC-04 — IVF Index: Build, Query & Panama Vector API

## 1. Purpose

Define the Inverted File (IVF) index structure for approximate k-nearest neighbor (ANN) search over the 3M quantized reference vectors. This is the performance-critical component: query latency must consistently achieve p99 < 50 ms to score well on `score_p99`.

---

## 2. Algorithm Overview: IVF

```
BUILD PHASE (once at startup):
  1. Run k-means on a sample of the dataset → K centroids (float32)
  2. Assign each of the 3M vectors to its nearest centroid
  3. For each centroid, store the ordered list of assigned vector indices → inverted lists

QUERY PHASE (per request):
  1. Compute distance from query to all K centroids
  2. Select top nprobe nearest centroids
  3. Within those nprobe clusters, compute exact distance to each member vector
  4. Maintain a min-heap of size k=5 to track best candidates
  5. Return indices of the k=5 nearest vectors
```

### Parameter Selection

| Parameter | Value | Rationale |
|---|---|---|
| K (num clusters) | 1024 | √3M ≈ 1732; use 1024 for cache efficiency |
| nprobe (clusters searched) | 32 | 3.1% of clusters; ~95% recall at 14 dims |
| k (nearest neighbors) | 5 | Fixed by competition rules |
| k-means sample | 500,000 | Sufficient for convergence; faster than full 3M |
| k-means iterations | 20 | Sufficient for good centroids |

### Expected Query Time

```
Centroid scan: 1024 centroids × 14 ops ≈ 14,336 float ops  → ~2 µs with SIMD
Within clusters: 1024/1024 × 32 × avg_cluster_size × 14 ops
  avg_cluster_size = 3M / 1024 ≈ 2929 vectors per cluster
  32 clusters × 2929 vectors × 14 ops = 1,312,832 ops → ~1-2 ms
  
Estimated p99: 3-8 ms at 0.45 CPU/instance
```

---

## 3. Class: `VectorIndex` (Interface)

### Location
`com.rinha.fraud.domain.search.VectorIndex`

```java
public interface VectorIndex {

    /**
     * Build the index from the provided dataset.
     * Blocking; called once at startup.
     *
     * @param dataset the fully loaded quantized dataset
     */
    void build(QuantizedDataset dataset);

    /**
     * Find the k nearest neighbors of the query vector.
     *
     * @param query byte[14] quantized query vector
     * @param k     number of neighbors (always 5 in production)
     * @return int[] of dataset indices, length == k, ordered nearest-first
     */
    int[] query(byte[] query, int k);

    /** True after build() completes successfully. */
    boolean isReady();
}
```

---

## 4. Class: `IvfIndex`

### Location
`com.rinha.fraud.domain.search.IvfIndex`

### Internal State

```java
@Component
public class IvfIndex implements VectorIndex {

    // Centroids: K × DIMS float32 values, flat layout
    // centroids[i * DIMS + d] = dimension d of centroid i
    private float[] centroids;             // [K * DIMS]

    // Inverted lists: for each centroid, the sorted array of vector indices
    // listOffsets[i] = start position in flatLists for centroid i
    // listSizes[i]   = number of vectors in centroid i's cluster
    private int[] listOffsets;             // [K]
    private int[] listSizes;               // [K]
    private int[] flatLists;               // [N] — all vector indices packed

    private QuantizedDataset dataset;
    private volatile boolean ready = false;

    static final int K    = 1024;
    static final int DIMS = 14;
}
```

### Memory Layout

```
centroids:    K × DIMS × 4 bytes = 1024 × 14 × 4 =  57,344 bytes
listOffsets:  K × 4 bytes        = 1024 × 4      =   4,096 bytes
listSizes:    K × 4 bytes        = 1024 × 4      =   4,096 bytes
flatLists:    N × 4 bytes        = 3M  × 4       = 12,000,000 bytes

Total: ~11.5 MB  (fits within budget from SPEC-01)
```

---

## 5. Build Phase

### 5.1 k-means Clustering

```java
private float[] runKMeans(QuantizedDataset dataset, int K, int maxIter, int sampleSize) {
    // Step 1: Sample sampleSize vectors from dataset for initialization
    float[] centroids = initKMeansPlusPlus(dataset, K, sampleSize);

    // Step 2: Iterate
    for (int iter = 0; iter < maxIter; iter++) {
        // Assignment: for each sampled vector, find nearest centroid
        int[] assignments = assignCentroids(dataset, centroids, sampleSize);

        // Update: recompute centroid as mean of assigned vectors
        float[] newCentroids = computeMeans(dataset, assignments, K);

        // Convergence check: if centroid shift < epsilon, stop early
        if (centroidShift(centroids, newCentroids) < 1e-4f) break;
        centroids = newCentroids;
    }
    return centroids;   // [K * DIMS]
}
```

**k-means++ initialization:** Select first centroid randomly from sample. Each subsequent centroid is chosen with probability proportional to D²(x) where D(x) is the distance to the nearest already-chosen centroid. This avoids bad random initializations.

### 5.2 Full Dataset Assignment

After k-means converges on the sample, assign **all 3M vectors** to the nearest centroid:

```java
private void assignAllVectors(QuantizedDataset dataset) {
    int[] assignments = new int[dataset.size()];

    // Count cluster sizes first
    int[] sizes = new int[K];
    for (int i = 0; i < dataset.size(); i++) {
        int c = nearestCentroid(dataset, i);
        assignments[i] = c;
        sizes[c]++;
    }

    // Compute offsets (prefix sum)
    listSizes   = sizes;
    listOffsets = new int[K];
    int offset  = 0;
    for (int c = 0; c < K; c++) {
        listOffsets[c] = offset;
        offset        += sizes[c];
    }

    // Fill flatLists
    flatLists   = new int[dataset.size()];
    int[] pos   = Arrays.copyOf(listOffsets, K);   // insertion pointer per cluster
    for (int i = 0; i < dataset.size(); i++) {
        int c = assignments[i];
        flatLists[pos[c]++] = i;
    }
}
```

### 5.3 Distance for Centroid Assignment (float domain)

During k-means, operate in **float32** (dequantize the vector for centroid distance):

```java
private float centroidDist(float[] centroid, QuantizedDataset ds, int vectorIdx) {
    int base = vectorIdx * DIMS;
    float sum = 0.0f;
    for (int d = 0; d < DIMS; d++) {
        float v = VectorQuantizer.dequantize(ds.rawVectors()[base + d]);
        float diff = centroid[d] - v;
        sum += diff * diff;
    }
    return sum;   // squared Euclidean, no sqrt needed for comparison
}
```

---

## 6. Query Phase

### 6.1 Step 1: Find Nearest Centroids (SIMD-accelerated)

```java
private int[] nearestCentroids(byte[] query, int nprobe) {
    float[] qFloat = dequantizeQuery(query);   // float[14] scratch

    // Compute distance to each centroid using Panama Vector API
    float[] centroidDists = new float[K];
    for (int c = 0; c < K; c++) {
        centroidDists[c] = simdCentroidDist(qFloat, c);
    }

    // Partial sort: find nprobe smallest (use simple selection, not full sort)
    return partialArgSort(centroidDists, nprobe);
}
```

### 6.2 Panama Vector API: Centroid Distance

```java
// VectorSpecies for float operations
private static final VectorSpecies<Float> FSPECIES = FloatVector.SPECIES_256;
// 8 floats per SIMD register (AVX2); 14 dims = 8 + 6

private float simdCentroidDist(float[] query, int centroidIdx) {
    int base = centroidIdx * DIMS;

    // First 8 dimensions (one full SIMD lane)
    var vq0 = FloatVector.fromArray(FSPECIES, query,     0);
    var vc0 = FloatVector.fromArray(FSPECIES, centroids, base);
    var d0  = vq0.sub(vc0);
    float sum = d0.mul(d0).reduceLanes(VectorOperators.ADD);

    // Remaining 6 dimensions (scalar fallback for partial lane)
    for (int d = 8; d < DIMS; d++) {
        float diff = query[d] - centroids[base + d];
        sum += diff * diff;
    }
    return sum;
}
```

**Note on SPECIES_256 availability:** FloatVector.SPECIES_256 maps to 256-bit AVX2 registers (8 floats). The GraalVM Native Image on the competition host (linux/amd64) supports AVX2 as it is a standard x86-64 extension since 2013. At runtime, if AVX2 is unavailable, the JVM falls back to a smaller SPECIES automatically — the code is correct either way.

**Why not SPECIES_PREFERRED?** `SPECIES_256` is explicit and predictable. `SPECIES_PREFERRED` might return 512-bit on AVX-512 hosts; we prefer 256-bit for compatibility with the test environment's Mac Mini 2014, which does not support AVX-512.

### 6.3 Step 2: Search Candidate Clusters (int8 distance)

```java
private int[] query(byte[] queryVec, int k) {
    int nprobe = 32;
    int[] nearestCs = nearestCentroids(queryVec, nprobe);

    // Min-heap of (distance, vectorIndex) with capacity k
    // Using a simple array-based max-heap of size k
    int[]   heapIdx  = new int[k];
    int[]   heapDist = new int[k];
    int     heapSize = 0;

    for (int ci : nearestCs) {
        int start = listOffsets[ci];
        int end   = start + listSizes[ci];

        for (int pos = start; pos < end; pos++) {
            int vecIdx = flatLists[pos];
            int dist   = int8SquaredDist(queryVec, vecIdx);

            if (heapSize < k) {
                heapPush(heapIdx, heapDist, heapSize++, vecIdx, dist);
            } else if (dist < heapDist[0]) {   // heapDist[0] is max (max-heap)
                heapReplaceTop(heapIdx, heapDist, k, vecIdx, dist);
            }
        }
    }

    // Extract indices (order does not matter for fraud scoring)
    return Arrays.copyOf(heapIdx, heapSize);
}
```

### 6.4 int8 Squared Distance

```java
private int int8SquaredDist(byte[] query, int refIdx) {
    byte[] vecs = dataset.rawVectors();
    int    base = refIdx * DIMS;
    int    sum  = 0;

    for (int d = 0; d < DIMS; d++) {
        byte qa = query[d];
        byte qb = vecs[base + d];

        if (qa == SENTINEL_BYTE && qb == SENTINEL_BYTE) {
            // both unknown: distance = 0
        } else if (qa == SENTINEL_BYTE || qb == SENTINEL_BYTE) {
            sum += 16129;   // 127² = max distance
        } else {
            int diff = (qa & 0xFF) - (qb & 0xFF);
            sum += diff * diff;
        }
    }
    return sum;
}
```

**Why not SIMD here?** The inner loop over 14 bytes is too short for SIMD to amortize setup overhead. A tight scalar loop over 14 bytes completes in ~10-15 ns, which is already within the cycle budget. SIMD shines for the centroid search (1024 × 14 float ops) and may be applied to batch multiple vector distances if the cluster size justifies it.

### 6.5 Max-Heap Primitives (inline, no Collections)

Use a simple array-based binary heap. The heap maintains the **k largest** distances seen so far, so we can efficiently check if a new candidate is better than the worst current candidate:

```java
// Max-heap invariant: heapDist[0] is always the maximum
private void heapPush(int[] idx, int[] dist, int size, int newIdx, int newDist) {
    idx[size]  = newIdx;
    dist[size] = newDist;
    siftUp(idx, dist, size);
}

private void heapReplaceTop(int[] idx, int[] dist, int k, int newIdx, int newDist) {
    idx[0]  = newIdx;
    dist[0] = newDist;
    siftDown(idx, dist, k);
}
```

The heap has max 5 elements (k=5). All operations are O(log 5) = trivial.

---

## 7. Fraud Score Computation

```java
public FraudResponse score(int[] neighborIndices, QuantizedDataset dataset) {
    int fraudCount = 0;
    for (int idx : neighborIndices) {
        if (dataset.isFraud(idx)) fraudCount++;
    }
    float fraudScore = fraudCount / 5.0f;
    boolean approved = fraudScore < 0.6f;
    return new FraudResponse(approved, fraudScore);
}
```

**Valid fraud score values:** 0.0, 0.2, 0.4, 0.6, 0.8, 1.0 (multiples of 0.2).
**Approval threshold:** `< 0.6` means scores 0.0, 0.2, 0.4 → approved; 0.6, 0.8, 1.0 → denied.

---

## 8. Class: `DistanceCalculator`

### Location
`com.rinha.fraud.domain.search.DistanceCalculator`

Extracts all distance routines into a stateless utility, enabling independent testing:

```java
public final class DistanceCalculator {

    private static final VectorSpecies<Float> FSPECIES = FloatVector.SPECIES_256;
    static final byte SENTINEL_BYTE = VectorQuantizer.SENTINEL_BYTE;

    /** Squared Euclidean distance between float query and float centroid (14 dims). */
    public static float floatDistSq(float[] query, float[] centroids, int centroidBase);

    /** Squared Euclidean distance between int8 query and int8 reference (14 dims). */
    public static int int8DistSq(byte[] query, byte[] refs, int refBase);

    /** Partial argsort: returns indices of the nprobe smallest values in arr[]. */
    public static int[] partialArgSort(float[] arr, int nprobe);
}
```

---

## 9. Thread Safety

`IvfIndex.query()` is called concurrently from Netty event-loop threads.

- `centroids`, `listOffsets`, `listSizes`, `flatLists`, `dataset` are **written once** during `build()` and **read-only** during `query()`
- No `synchronized` needed in the query path
- `ready` flag is `volatile` to ensure visibility across threads
- `build()` sets `ready = true` as the **final** action; the readiness gate in `ReadyController` checks `isReady()` before returning 200

---

## 10. Build Performance

```
k-means on 500K sample, K=1024, 20 iterations:
  Each iteration: 500K × 1024 comparisons × 14 ops → 7.2B float ops
  ~10-15 seconds on 0.45 CPU/instance

Full assignment (3M vectors):
  3M × 1024 centroid distances × 14 ops → 43B float ops
  ~45-60 seconds on 0.45 CPU/instance
  (use SIMD for this too — see Section 11)

Total startup time estimate: 60-90 seconds
```

This is acceptable because:
1. The competition starts sending requests only after `/ready` returns 200
2. Both instances build independently in parallel
3. 90s startup on a Mac Mini Late 2014 (2.6 GHz) is within expected bounds

---

## 11. SIMD for Full Assignment

During the full 3M assignment, use `simdCentroidDist` (Section 6.2) to find the nearest centroid for each vector. This reduces assignment time by ~4-6× versus scalar:

```java
private int nearestCentroid(float[] queryFloat) {
    int    best     = 0;
    float  bestDist = Float.MAX_VALUE;
    for (int c = 0; c < K; c++) {
        float d = simdCentroidDist(queryFloat, c);
        if (d < bestDist) { bestDist = d; best = c; }
    }
    return best;
}
```

The query vector is dequantized once to float[14] before this call.

---

## 12. Testing Specification

### Unit: `DistanceCalculatorTest`

- `floatDistSq([0,0,...], [0,0,...]) == 0.0f`
- `floatDistSq([1,0,...], [0,0,...]) == 1.0f`
- `int8DistSq` with both sentinels at dim 5,6 → contribution = 0
- `int8DistSq` with one sentinel at dim 5 → contribution = 16129
- Verify SIMD path matches scalar path for 100 random vector pairs (tolerance 1e-5)

### Unit: `IvfIndexTest`

- Build on 1000-vector synthetic dataset with K=8, nprobe=4
- Verify `isReady() == true` after `build()`
- `query(zeroVec, 5)` returns 5 distinct valid indices
- If dataset has known nearest neighbor at index 0, verify it appears in result
- Thread safety: 10 threads querying concurrently → no exceptions

### Integration: `FraudPipelineTest`

- Load test fixture of 100 vectors, build IVF with K=10, nprobe=5
- Vectorize the canonical test cases from SPEC-03
- Quantize and query
- Verify `approved` and `fraud_score` match expected values
