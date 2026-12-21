package io.opendataagent.controller;

import io.opendataagent.exception.DataAgentException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Unified REST exception handler returning structured JSON errors:
 * {@code {"ok": false, "code": "...", "message": "..."}}.
 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, Object>> handleIllegalArgument(IllegalArgumentException ex) {
        log.warn("[API] Invalid argument: {}", ex.getMessage());
        return buildError(HttpStatus.BAD_REQUEST, "INVALID_ARGUMENT", safeMessage(ex, "Invalid request argument"));
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MissingServletRequestParameterException.class})
    public ResponseEntity<Map<String, Object>> handleBadRequest(Exception ex) {
        log.warn("[API] Malformed request: {}", ex.getMessage());
        return buildError(HttpStatus.BAD_REQUEST, "BAD_REQUEST", safeMessage(ex, "Malformed request"));
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<Map<String, Object>> handleNotFound(NoResourceFoundException ex) {
        log.debug("[API] Static resource not found: {}", ex.getResourcePath());
        return buildError(HttpStatus.NOT_FOUND, "NOT_FOUND", safeMessage(ex, "Resource not found"));
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<Map<String, Object>> handleMethodNotSupported(HttpRequestMethodNotSupportedException ex) {
        log.warn("[API] Method not supported: {}", ex.getMessage());
        return buildError(HttpStatus.METHOD_NOT_ALLOWED, "METHOD_NOT_ALLOWED", safeMessage(ex, "Method not allowed"));
    }

    @ExceptionHandler(DataAgentException.class)
    public ResponseEntity<Map<String, Object>> handleDataAgentException(DataAgentException ex) {
        log.warn("[API] Business error: {}", ex.getMessage());
        return buildError(HttpStatus.UNPROCESSABLE_ENTITY, "DATA_AGENT_ERROR", safeMessage(ex, "Data agent processing error"));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handleGenericException(Exception ex) {
        log.error("[API] Unexpected internal error", ex);
        return buildError(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", safeMessage(ex, "Internal server error"));
    }

    private static ResponseEntity<Map<String, Object>> buildError(HttpStatus status, String code, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", false);
        body.put("code", code);
        body.put("message", message);
        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_JSON)
                .body(body);
    }

    private static String safeMessage(Throwable ex, String fallback) {
        return (ex != null && ex.getMessage() != null && !ex.getMessage().isBlank())
                ? ex.getMessage()
                : fallback;
    }
}
