package io.opendataagent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Tiered conversation memory configuration (short-term Redis + long-term PostgreSQL).
 */
@Data
@Component
@ConfigurationProperties(prefix = "memory")
public class MemoryProperties {

    private Duration sessionTtl = Duration.ofHours(24);
    private int maxStateMessages = 30;
    private int answerMaxChars = 500;
    private Longterm longterm = new Longterm();

    @Data
    public static class Longterm {
        private boolean archiveEnabled = true;
        private boolean jobsEnabled = true;
        private Summary summary = new Summary();
        private Profile profile = new Profile();
    }

    @Data
    public static class Summary {
        private int idleMinutes = 30;
        private long scanFixedDelayMs = 600_000L;
        private int evictMinNewTurns = 5;
        private int injectRecentCount = 3;
        private int injectMaxChars = 400;
    }

    @Data
    public static class Profile {
        private long refreshFixedDelayMs = 3_600_000L;
        private int maxChars = 300;
    }
}
