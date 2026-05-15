package com.rinha.fraud.domain.search;

import com.rinha.fraud.infra.dataset.VectorQuantizer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

public class IvfIndexTest {

    private static final int N      = 1000;
    private static final int K      = 8;
    private static final int NPROBE = 4;
    private static final int DIMS   = QuantizedDataset.DIMS;

    private static QuantizedDataset dataset;
    private static IvfIndex         index;

    @BeforeAll
    static void buildIndex() {
        dataset = syntheticDataset(N);
        index   = new IvfIndex(K, NPROBE, N, 10);   // small sample/iter for speed
        index.build(dataset);
    }

    // -----------------------------------------------------------------------
    // Readiness
    // -----------------------------------------------------------------------

    @Test
    void isReadyAfterBuild() {
        assertTrue(index.isReady());
    }

    // -----------------------------------------------------------------------
    // Query correctness
    // -----------------------------------------------------------------------

    @Test
    void zeroVecQueryReturns5DistinctValidIndices() {
        byte[] zeroVec = new byte[DIMS];
        int[] result = index.query(zeroVec, 5);

        assertEquals(5, result.length, "Must return exactly 5 neighbours");

        // All indices must be valid
        for (int idx : result) {
            assertTrue(idx >= 0 && idx < N,
                "Index %d out of range [0, %d)".formatted(idx, N));
        }

        // All indices must be distinct
        Set<Integer> unique = new HashSet<>();
        for (int idx : result) unique.add(idx);
        assertEquals(5, unique.size(), "Neighbours must be distinct");
    }

    @Test
    void knownNearestNeighbourAppearsInResult() {
        // Entry 0 in our dataset is the all-zeros vector (legit).
        // Query with a zero vector — entry 0 should be among the 5 nearest.
        byte[] zeroVec = new byte[DIMS];
        int[] result = index.query(zeroVec, 5);

        boolean found = false;
        for (int idx : result) if (idx == 0) { found = true; break; }
        assertTrue(found, "Entry 0 (all-zeros) must appear in results for zero query");
    }

    @Test
    void allOnesVecQueryReturnsValidIndices() {
        byte[] onesVec = new byte[DIMS];
        Arrays.fill(onesVec, (byte) 127);
        int[] result = index.query(onesVec, 5);

        assertEquals(5, result.length);
        for (int idx : result) {
            assertTrue(idx >= 0 && idx < N);
        }
    }

    // -----------------------------------------------------------------------
    // Thread safety — SPEC-04 Section 9
    // -----------------------------------------------------------------------

    @Test
    void concurrentQueriesProduceNoExceptions() throws InterruptedException {
        int              threads  = 10;
        int              queries  = 50;
        CountDownLatch   start    = new CountDownLatch(1);
        CountDownLatch   done     = new CountDownLatch(threads);
        AtomicInteger    errors   = new AtomicInteger(0);
        ExecutorService  pool     = Executors.newFixedThreadPool(threads);

        byte[] q = new byte[DIMS];

        for (int t = 0; t < threads; t++) {
            pool.submit(() -> {
                try {
                    start.await();
                    for (int i = 0; i < queries; i++) {
                        int[] result = index.query(q, 5);
                        if (result.length == 0) errors.incrementAndGet();
                    }
                } catch (Exception e) {
                    errors.incrementAndGet();
                } finally {
                    done.countDown();
                }
            });
        }

        start.countDown();
        done.await();
        pool.shutdown();

        assertEquals(0, errors.get(), "Concurrent queries must not throw or return empty");
    }

    // -----------------------------------------------------------------------
    // Dataset factory
    // -----------------------------------------------------------------------

    /**
     * Builds a synthetic {@link QuantizedDataset} of {@code n} vectors.
     * <ul>
     *   <li>Entry 0: all-zeros vector, label LEGIT</li>
     *   <li>Entry 1: all-127 vector, label FRAUD</li>
     *   <li>Remaining: pseudo-random [0,127] values, alternating labels</li>
     * </ul>
     */
    public static QuantizedDataset syntheticDataset(int n) {
        byte[] vectors = new byte[n * DIMS];
        byte[] labels  = new byte[n];
        Random rng     = new Random(7L);

        // Entry 0: all zeros
        labels[0] = QuantizedDataset.LEGIT;

        // Entry 1: all 127
        for (int d = 0; d < DIMS; d++) vectors[DIMS + d] = 127;
        labels[1] = QuantizedDataset.FRAUD;

        // Remaining: random
        for (int i = 2; i < n; i++) {
            int base = i * DIMS;
            for (int d = 0; d < DIMS; d++) {
                vectors[base + d] = (byte) rng.nextInt(128);   // [0, 127]
            }
            labels[i] = (i % 2 == 0) ? QuantizedDataset.LEGIT : QuantizedDataset.FRAUD;
        }

        return new QuantizedDataset(vectors, labels, n);
    }
}
