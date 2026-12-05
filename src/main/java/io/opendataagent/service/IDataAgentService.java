package io.opendataagent.service;

import io.opendataagent.agent.trace.HostTraceRecord;
import io.opendataagent.model.vo.ConfirmRequest;
import io.opendataagent.model.vo.ConfirmResponse;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Map;

/**
 * Core Data Agent orchestration service (A2A Host + HITL + Memory + Trace).
 */
public interface IDataAgentService {

    Flux<String> chat(String sessionId, String question);

    Flux<String> chat(String sessionId, String userId, String question);

    default Flux<String> chat(String sessionId,
                              String userId,
                              String question,
                              String domainCode,
                              Map<String, String> userContext) {
        return chat(sessionId, userId, question);
    }

    ConfirmResponse confirm(ConfirmRequest request);

    List<HostTraceRecord> listTraces();

    HostTraceRecord getTrace(String sessionId);
}
