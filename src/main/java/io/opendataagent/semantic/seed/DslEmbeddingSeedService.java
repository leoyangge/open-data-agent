package io.opendataagent.semantic.seed;

import io.opendataagent.config.EmbeddingClient;
import io.opendataagent.mapper.dsl.DslAttributeMapper;
import io.opendataagent.mapper.dsl.DslDimensionMapper;
import io.opendataagent.mapper.dsl.DslDimensionValueMapper;
import io.opendataagent.mapper.dsl.DslEntityMapper;
import io.opendataagent.mapper.dsl.DslMetricMapper;
import io.opendataagent.mapper.dsl.DslSynonymMapper;
import io.opendataagent.model.entity.dsl.DslAttribute;
import io.opendataagent.model.entity.dsl.DslDimension;
import io.opendataagent.model.entity.dsl.DslDimensionValue;
import io.opendataagent.model.entity.dsl.DslEntity;
import io.opendataagent.model.entity.dsl.DslMetric;
import io.opendataagent.model.entity.dsl.DslSynonym;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Seeds missing pgvector embeddings for semantic metadata tables on startup.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DslEmbeddingSeedService {

    private final EmbeddingClient embeddingClient;
    private final DslEntityMapper dslEntityMapper;
    private final DslAttributeMapper dslAttributeMapper;
    private final DslMetricMapper dslMetricMapper;
    private final DslDimensionMapper dslDimensionMapper;
    private final DslDimensionValueMapper dslDimensionValueMapper;
    private final DslSynonymMapper dslSynonymMapper;

    @Value("${embedding.seed-on-startup:true}")
    private boolean seedOnStartup = true;

    @PostConstruct
    public void initDslEmbeddings() {
        if (!seedOnStartup) {
            log.info("[EmbeddingSeed] seed-on-startup=false, skipped");
            return;
        }
        log.info("━━━ DSL Embedding seed started ━━━");
        try {
            seedEntities();
            seedAttributes();
            seedMetrics();
            seedDimensions();
            seedDimensionValues();
            seedSynonyms();
            log.info("━━━ DSL Embedding seed completed ━━━");
        } catch (Exception e) {
            log.warn("DSL Embedding seed skipped/failed (application continues): {}", e.getMessage());
        }
    }

    private void seedEntities() {
        seedTable(
                "dsl_entity",
                dslEntityMapper::selectWithNullEmbedding,
                row -> joinText(row.getEntityName(), row.getDescription()),
                DslEntity::getId,
                dslEntityMapper::updateEmbedding
        );
    }

    private void seedAttributes() {
        seedTable(
                "dsl_attribute",
                dslAttributeMapper::selectWithNullEmbedding,
                row -> joinText(row.getAttributeName(), row.getDescription(), row.getEntityName()),
                DslAttribute::getId,
                dslAttributeMapper::updateEmbedding
        );
    }

    private void seedMetrics() {
        seedTable(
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

    private void seedDimensions() {
        seedTable(
                "dsl_dimension",
                dslDimensionMapper::selectWithNullEmbedding,
                row -> joinText(row.getDimensionName(), row.getDescription()),
                DslDimension::getId,
                dslDimensionMapper::updateEmbedding
        );
    }

    private void seedDimensionValues() {
        seedTable(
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

    private void seedSynonyms() {
        seedTable(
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

    private <T> void seedTable(String tableName,
                               Supplier<List<T>> loader,
                               Function<T, String> textBuilder,
                               Function<T, Integer> idGetter,
                               BiConsumer<Integer, String> updater) {
        List<T> rows = loader.get();
        if (rows == null || rows.isEmpty()) {
            log.debug("[{}] No missing embeddings", tableName);
            return;
        }
        int success = 0;
        for (T row : rows) {
            Integer id = idGetter.apply(row);
            String text = textBuilder.apply(row);
            if (text == null || text.isBlank()) {
                continue;
            }
            try {
                float[] vector = embeddingClient.embed(text);
                updater.accept(id, EmbeddingClient.toVectorStr(vector));
                success++;
            } catch (Exception e) {
                log.warn("[{}] id={} embedding failed (aborting table seed): {}", tableName, id, e.getMessage());
                break;
            }
        }
        log.info("[{}] Seeded embeddings: {}/{}", tableName, success, rows.size());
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
