package com.rinha.fraud.infra.config;

import com.rinha.fraud.domain.search.IvfIndex;
import com.rinha.fraud.domain.search.QuantizedDataset;
import com.rinha.fraud.domain.search.VectorIndex;
import com.rinha.fraud.domain.vectorization.MccRiskTable;
import com.rinha.fraud.domain.vectorization.NormalizationConfig;
import com.rinha.fraud.infra.dataset.DatasetLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Spring bean wiring for the startup pipeline (SPEC-05 Section 6 / SPEC-06 Section 3).
 *
 * Initialization order enforced by Spring's dependency resolution:
 *   1. normalizationConfig  ← instant, synchronous
 *   2. mccRiskTable         ← instant, synchronous
 *   3. quantizedDataset     ← ~25 s (blocks until load completes)
 *   4. ivfIndex             ← ~50 s (blocks until build completes)
 *
 * HTTP server starts only after all beans are initialized → /ready returns 200 immediately.
 *
 * proxyBeanMethods=false: no inter-bean @Bean method calls exist here, so CGLIB proxy
 * is unnecessary. Required for GraalVM Native Image (CGLIB runtime enhancement unsupported).
 */
@Configuration(proxyBeanMethods = false)
public class AppConfig {

    private static final Logger log = LoggerFactory.getLogger(AppConfig.class);

    @Bean
    public NormalizationConfig normalizationConfig() {
        return NormalizationConfig.fromClasspath("normalization.json");
    }

    @Bean
    public MccRiskTable mccRiskTable() {
        return MccRiskTable.fromClasspath("mcc_risk.json");
    }

    @Bean
    @ConditionalOnMissingBean
    public QuantizedDataset quantizedDataset(DatasetLoader loader) {
        log.info("[STARTUP] Loading reference dataset...");
        long t0 = System.currentTimeMillis();
        QuantizedDataset ds = loader.load("references.json.gz");
        log.info("[STARTUP] Dataset loaded: {} vectors in {}ms",
            ds.size(), System.currentTimeMillis() - t0);
        return ds;
    }

    @Bean
    @ConditionalOnMissingBean
    public VectorIndex ivfIndex(QuantizedDataset dataset) {
        log.info("[STARTUP] Building IVF index...");
        long t0 = System.currentTimeMillis();
        IvfIndex index = new IvfIndex();
        index.build(dataset);
        log.info("[STARTUP] IVF index ready in {}ms", System.currentTimeMillis() - t0);
        return index;
    }
}
