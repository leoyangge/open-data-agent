package io.opendataagent.model.vo;

import lombok.Data;

/**
 * HITL SQL execution confirmation request.
 */
@Data
public class ConfirmRequest {

    /** Session ID */
    private String sessionId;

    /** Confirmation ID from pending HITL prompt */
    private String confirmId;

    /** Client hint (server evaluates rawInput) */
    private Boolean approved;

    /** Raw user confirmation input ("yes" / "确认" / "no") */
    private String rawInput;
}
