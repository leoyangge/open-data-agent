package io.opendataagent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * HITL SQL confirmation timeout configuration.
 */
@Data
@Component
@ConfigurationProperties(prefix = "a2a.host.confirm")
public class A2aHostConfirmProperties {

    /** Confirmation wait timeout in milliseconds (default 5 minutes; treated as denied on timeout) */
    private long timeoutMs = 300_000L;
}
