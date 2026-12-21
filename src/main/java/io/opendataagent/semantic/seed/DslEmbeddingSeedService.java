package io.opendataagent.semantic.seed;

import io.opendataagent.config.EmbeddingClient;
import io.opendataagent.mapper.dsl.DslAttributeMapper;
import io.opendataagent.mapper.dsl.DslDimensionMapper;
import io.opendataagent.mapper.dsl.DslDimensionValueMapper;
import io.opendataagent.mapper.dsl.DslEntityMapper;
import io.opendataagent.mapper.dsl.DslFilterMapper;
import io.opendataagent.mapper.dsl.DslGoldenCaseMapper;
import io.opendataagent.mapper.dsl.DslMetricMapper;
import io.opendataagent.mapper.dsl.DslSynonymMapper;
import io.opendataagent.model.entity.dsl.DslAttribute;
import io.opendataagent.model.entity.dsl.DslDimension;
import io.opendataagent.model.entity.dsl.DslDimensionValue;
import io.opendataagent.model.entity.dsl.DslEntity;
import io.opendataagent.model.entity.dsl.DslFilter;
import io.opendataagent.model.entity.dsl.DslGoldenCase;
import io.opendataagent.model.entity.dsl.DslMetric;
import io.opendataagent.model.entity.dsl.DslSynonym;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Seeds missing pgvector embeddings for semantic metadata tables on startup and on demand.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DslEmbeddingSeedService {

    private static final List<String> EMBEDDED_TABLES = List.of(
            "dsl_entity",
            "dsl_attribute",
            "dsl_metric",
            "dsl_dimension",
            "dsl_dimension_value",
            "dsl_filter",
            "dsl_synonym",
            "dsl_golden_case"
    );

    private final EmbeddingClient embeddingClient;
    private final JdbcTemplate metaJdbcTemplate;
    private final DslEntityMapper dslEntityMapper;
    private final DslAttributeMapper dslAttributeMapper;
    private final DslMetricMapper dslMetricMapper;
    private final DslDimensionMapper dslDimensionMapper;
    private final DslDimensionValueMapper dslDimensionValueMapper;
    private final DslFilterMapper dslFilterMapper;
    private final DslSynonymMapper dslSynonymMapper;
    private final DslGoldenCaseMapper dslGoldenCaseMapper;

    private static final int BATCH_SIZE = 32;

    @Value("${embedding.seed-on-startup:true}")
    private boolean seedOnStartup = true;

    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        if (!seedOnStartup) {
            log.info("[EmbeddingSeed] seed-on-startup=false, skipped");
            return;
        }
        if (embeddingClient == null || embeddingClient.isDisabled()) {
            log.info("[EmbeddingSeed] Embedding disabled (zero-embedding lexical/RRF mode); skipping startup vector seed");
            return;
        }
        Thread.ofVirtual().name("dsl-embedding-seed").start(() -> {
            try {
                log.info("━━━ Async DSL Embedding seed started ━━━");
                reindex(false);
                log.info("━━━ Async DSL Embedding seed completed ━━━");
            } catch (Exception e) {
                log.warn("[EmbeddingSeed] Async startup vector seed aborted: {}", e.getMessage());
            }
        });
    }

    /**
     * Re-populate pgvector embeddings for DSL metadata tables.
     *
     * @param force if true, clears existing embeddings before recomputing
     * @return map of table name to number of newly seeded rows
     */
    public Map<String, Integer> reindex(boolean force) {
        if (embeddingClient == null || embeddingClient.isDisabled()) {
            log.info("[EmbeddingSeed] Embedding is disabled; reindex skipped");
            return Map.of();
        }
        embeddingClient.resetCircuit();
        if (force) {
            for (String table : EMBEDDED_TABLES) {
                try {
                    metaJdbcTemplate.update("UPDATE " + table + " SET embedding = NULL WHERE is_deleted = false");
                } catch (Exception e) {
                    log.warn("[EmbeddingSeed] Failed to clear embeddings for {}: {}", table, e.getMessage());
                }
            }
        }
        Map<String, Integer> counts = new LinkedHashMap<>();
        counts.put("dsl_entity", seedEntities());
        counts.put("dsl_attribute", seedAttributes());
        counts.put("dsl_metric", seedMetrics());
        counts.put("dsl_dimension", seedDimensions());
        counts.put("dsl_dimension_value", seedDimensionValues());
        counts.put("dsl_filter", seedNamedFilters());
        counts.put("dsl_synonym", seedSynonyms());
        counts.put("dsl_golden_case", seedGoldenCases());
        return counts;
    }

    private int seedEntities() {
        return seedTable(
                "dsl_entity",
                dslEntityMapper::selectWithNullEmbedding,
                row -> joinText(row.getEntityName(), row.getDescription()),
                DslEntity::getId,
                dslEntityMapper::updateEmbedding
        );
    }

    private int seedAttributes() {
        return seedTable(
                "dsl_attribute",
                dslAttributeMapper::selectWithNullEmbedding,
                row -> joinText(row.getAttributeName(), row.getDescription(), row.getEntityName()),
                DslAttribute::getId,
                dslAttributeMapper::updateEmbedding
        );
    }

    private int seedMetrics() {
        return seedTable(
                "dsl_metric",
                dslMetricMapper::selectWithNullEmbedding,
                row -> joinText(
                        row.getMetricName(),
                        row.getMetricCode(),
                        row.getDescription(),
                        row.getExpression()),
                DslMetric::getId,
                dslMetricMapper::updateEmbedding
        );
    }

    private int seedDimensions() {
        return seedTable(
                "dsl_dimension",
                dslDimensionMapper::selectWithNullEmbedding,
                row -> joinText(row.getDimensionName(), row.getDescription()),
                DslDimension::getId,
                dslDimensionMapper::updateEmbedding
        );
    }

    private int seedDimensionValues() {
        return seedTable(
                "dsl_dimension_value",
                dslDimensionValueMapper::selectWithNullEmbedding,
                row -> joinText(
                        row.getValueName(),
                        row.getDimensionName(),
                        row.getDescription()),
                DslDimensionValue::getId,
                dslDimensionValueMapper::updateEmbedding
        );
    }

    private int seedNamedFilters() {
        return seedTable(
                "dsl_filter",
                dslFilterMapper::selectWithNullEmbedding,
                row -> joinText(row.getFilterName(), row.getFilterCode(), row.getDescription()),
                DslFilter::getId,
                dslFilterMapper::updateEmbedding
        );
    }

    private int seedSynonyms() {
        return seedTable(
                "dsl_synonym",
                dslSynonymMapper::selectWithNullEmbedding,
                row -> joinText(
                        row.getSynonymText(),
                        row.getStandardName(),
                        row.getDescription()),
                DslSynonym::getId,
                dslSynonymMapper::updateEmbedding
        );
    }

    private int seedGoldenCases() {
        return seedTable(
                "dsl_golden_case",
                dslGoldenCaseMapper::selectWithNullEmbedding,
                row -> joinText(row.getQuestion(), row.getDescription()),
                DslGoldenCase::getId,
                dslGoldenCaseMapper::updateEmbedding
        );
    }

    private <T> int seedTable(String tableName,
                              Supplier<List<T>> loader,
                              Function<T, String> textBuilder,
                              Function<T, Integer> idGetter,
                              BiConsumer<Integer, String> updater) {
        List<T> rows;
        try {
            rows = loader.get();
        } catch (Exception e) {
            log.warn("[{}] Failed to query rows needing embeddings: {}", tableName, e.getMessage());
            return 0;
        }
        if (rows == null || rows.isEmpty()) {
            log.debug("[{}] No missing embeddings", tableName);
            return 0;
        }
        List<Integer> batchIds = new ArrayList<>(BATCH_SIZE);
        List<String> batchTexts = new ArrayList<>(BATCH_SIZE);
        int success = 0;
        for (T row : rows) {
            Integer id = idGetter.apply(row);
            String text = textBuilder.apply(row);
            if (text == null || text.isBlank()) {
                continue;
            }
            batchIds.add(id);
            batchTexts.add(text);
            if (batchIds.size() >= BATCH_SIZE) {
                int seeded = flushBatch(tableName, batchIds, batchTexts, updater);
                if (seeded < 0) {
                    break;
                }
                success += seeded;
                batchIds.clear();
                batchTexts.clear();
            }
        }
        if (!batchIds.isEmpty()) {
            int seeded = flushBatch(tableName, batchIds, batchTexts, updater);
            if (seeded > 0) {
                success += seeded;
            }
        }
        log.info("[{}] Seeded embeddings: {}/{}", tableName, success, rows.size());
        return success;
    }

    private int flushBatch(String tableName,
                           List<Integer> ids,
                           List<String> texts,
                           BiConsumer<Integer, String> updater) {
        try {
            List<float[]> vectors = embeddingClient.embedBatch(texts);
            int count = Math.min(ids.size(), vectors.size());
            for (int i = 0; i < count; i++) {
                updater.accept(ids.get(i), EmbeddingClient.toVectorStr(vectors.get(i)));
            }
            return count;
        } catch (Exception e) {
            log.warn("[{}] batch embedding failed (size={}, aborting table seed): {}",
                    tableName, ids.size(), e.getMessage());
            return -1;
        }
    }

    private String joinText(String... parts) {
        StringBuilder sb = new StringBuilder();
        for (String part : parts) {
            if (part == null || part.isBlank()) {
                continue;
            }
            if (!sb.isEmpty()) {
                sb.append(' ');
            }
            sb.append(part.trim());
        }
        return sb.toString();
    }
}
