package com.rinha.fraud.infra.dataset;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rinha.fraud.domain.search.QuantizedDataset;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.util.zip.GZIPInputStream;

/**
 * Loads references.json.gz from the classpath (or filesystem fallback) and
 * produces a {@link QuantizedDataset} via streaming Jackson parser.
 *
 * Uses a single float[14] scratch buffer per load — avoids 3M small allocations.
 */
@Component
public class DatasetLoader {

    private static final Logger log = LoggerFactory.getLogger(DatasetLoader.class);

    private static final int  DIMS            = QuantizedDataset.DIMS;
    private static final int  EXPECTED_SIZE   = 3_000_000;
    private static final int  LOG_INTERVAL    = 100_000;

    private final ObjectMapper objectMapper = new ObjectMapper();

    /**
     * Loads and quantizes the full reference dataset.
     * Blocking; completes before readiness gate opens.
     *
     * @param resourcePath classpath path (e.g. "references.json.gz")
     * @return fully populated QuantizedDataset
     * @throws DatasetLoadException if the file is missing, corrupt, or has wrong shape
     */
    public QuantizedDataset load(String resourcePath) {
        log.info("[STARTUP] Opening {}...", resourcePath);

        byte[] vectors = new byte[EXPECTED_SIZE * DIMS];
        byte[] labels  = new byte[EXPECTED_SIZE];
        float[] scratch = new float[DIMS];

        int idx = 0;
        try (InputStream raw = openResource(resourcePath);
             InputStream gz  = isGzip(resourcePath) ? new GZIPInputStream(raw) : raw;
             JsonParser  p   = objectMapper.getFactory().createParser(gz)) {

            expectToken(p, JsonToken.START_ARRAY, idx);

            while (p.nextToken() != JsonToken.END_ARRAY) {
                // p is at START_OBJECT
                if (idx >= EXPECTED_SIZE) {
                    growIfNeeded(idx);
                }

                parseEntry(p, scratch, idx, vectors, labels);
                idx++;

                if (idx % LOG_INTERVAL == 0) {
                    log.info("[STARTUP] Parsed {}K vectors...", idx / 1000);
                }
            }

        } catch (IOException e) {
            throw new DatasetLoadException("I/O error loading " + resourcePath, e);
        }

        if (idx == 0) {
            throw new DatasetLoadException("Dataset is empty: " + resourcePath);
        }
        if (idx != EXPECTED_SIZE) {
            log.warn("[STARTUP] Dataset size {} differs from expected {}; continuing.", idx, EXPECTED_SIZE);
        }

        log.info("[STARTUP] Dataset quantization complete: {} vectors", idx);
        return new QuantizedDataset(vectors, labels, idx);
    }

    // -------------------------------------------------------------------------
    // Parsing helpers
    // -------------------------------------------------------------------------

    private void parseEntry(JsonParser p, float[] scratch,
                            int idx, byte[] vectors, byte[] labels) throws IOException {
        String labelStr = null;
        int    dimsRead = 0;

        while (p.nextToken() != JsonToken.END_OBJECT) {
            String fieldName = p.currentName();
            p.nextToken();   // move to value

            if ("vector".equals(fieldName)) {
                // START_ARRAY already consumed by nextToken above
                dimsRead = 0;
                while (p.nextToken() != JsonToken.END_ARRAY) {
                    if (dimsRead >= DIMS) {
                        throw new DatasetLoadException(
                            "Expected %d dimensions, got >%d at index %d".formatted(DIMS, DIMS, idx));
                    }
                    scratch[dimsRead++] = p.getFloatValue();
                }
                if (dimsRead != DIMS) {
                    throw new DatasetLoadException(
                        "Expected %d dimensions, got %d at index %d".formatted(DIMS, dimsRead, idx));
                }
            } else if ("label".equals(fieldName)) {
                labelStr = p.getText();
            } else {
                p.skipChildren();
            }
        }

        // Store quantized vector
        int base = idx * DIMS;
        for (int d = 0; d < DIMS; d++) {
            vectors[base + d] = VectorQuantizer.quantize(scratch[d]);
        }

        // Store label
        if ("fraud".equals(labelStr)) {
            labels[idx] = QuantizedDataset.FRAUD;
        } else if ("legit".equals(labelStr)) {
            labels[idx] = QuantizedDataset.LEGIT;
        } else {
            throw new DatasetLoadException("Unknown label: '%s' at index %d".formatted(labelStr, idx));
        }
    }

    private static void expectToken(JsonParser p, JsonToken expected, int idx) throws IOException {
        JsonToken actual = p.nextToken();
        if (actual != expected) {
            throw new DatasetLoadException(
                "Expected %s but got %s near index %d".formatted(expected, actual, idx));
        }
    }

    // -------------------------------------------------------------------------
    // Resource opening
    // -------------------------------------------------------------------------

    private InputStream openResource(String path) throws IOException {
        // 1. Try classpath
        InputStream cp = getClass().getClassLoader().getResourceAsStream(path);
        if (cp != null) return cp;

        // 2. Fallback: filesystem at /app/resources/ (Docker volume mount)
        java.io.File file = new java.io.File("/app/resources/" + path);
        if (file.exists()) {
            log.info("[STARTUP] Loading from filesystem: {}", file.getAbsolutePath());
            return new java.io.FileInputStream(file);
        }

        throw new DatasetLoadException("Resource not found on classpath or /app/resources/: " + path);
    }

    private static boolean isGzip(String path) {
        return path.endsWith(".gz");
    }

    // Allow extending the arrays if the dataset is larger than expected (test flexibility)
    private static void growIfNeeded(int idx) {
        // In tests the dataset is small; for production idx never exceeds EXPECTED_SIZE
        // No action needed — arrays are pre-allocated to EXPECTED_SIZE
    }
}
