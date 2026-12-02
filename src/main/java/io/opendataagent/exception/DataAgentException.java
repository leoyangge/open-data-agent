package io.opendataagent.exception;

/**
 * Data Agent business exception (DSL validation, enrichment, SQL safety, or orchestration failure).
 */
public class DataAgentException extends RuntimeException {

    public DataAgentException(String message) {
        super(message);
    }

    public DataAgentException(String message, Throwable cause) {
        super(message, cause);
    }
}
