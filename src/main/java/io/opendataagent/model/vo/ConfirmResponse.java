package io.opendataagent.model.vo;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * HITL SQL confirmation response.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ConfirmResponse {

    private boolean ok;
    private String message;

    public static ConfirmResponse ok(String message) {
        return new ConfirmResponse(true, message);
    }

    public static ConfirmResponse fail(String message) {
        return new ConfirmResponse(false, message);
    }
}
