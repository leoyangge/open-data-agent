package io.opendataagent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Open Data Agent observability trace configuration (JSONL file + in-memory ring store).
 */
@Data
@Component
@ConfigurationProperties(prefix = "data-agent.trace")
public class DataAgentTraceProperties {

    private boolean enabled = true;
    private Path jsonlFile = Paths.get("./traces/data-agent.jsonl");
    private int maxRecords = 200;
    private long ttlMs = 3_600_000L;
    private boolean flushEveryLine = true;
}
