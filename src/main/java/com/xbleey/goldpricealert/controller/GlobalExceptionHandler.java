package com.xbleey.goldpricealert.controller;

import com.xbleey.goldpricealert.service.AiChatException;
import com.xbleey.goldpricealert.service.AuthRateLimitException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;
import java.util.NoSuchElementException;

@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, Object>> handleIllegalArgument(IllegalArgumentException ex) {
        return ApiResponses.badRequest(ex.getMessage() == null ? "invalid request parameter" : ex.getMessage());
    }

    @ExceptionHandler(NoSuchElementException.class)
    public ResponseEntity<Map<String, Object>> handleNotFound(NoSuchElementException ex) {
        return ApiResponses.notFound(ex.getMessage() == null ? "resource not found" : ex.getMessage());
    }

    @ExceptionHandler(AiChatException.class)
    public ResponseEntity<Map<String, Object>> handleAiChatException(AiChatException ex) {
        return ApiResponses.error(ex.httpStatus(), ex.statusCode(), ex.getMessage());
    }

    @ExceptionHandler(AuthRateLimitException.class)
    public ResponseEntity<Map<String, Object>> handleRateLimit(AuthRateLimitException ex) {
        return ApiResponses.tooManyRequests(ex.getMessage());
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, Object>> handleUnreadableBody(HttpMessageNotReadableException ex) {
        return ApiResponses.badRequest("invalid or malformed request body");
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<Map<String, Object>> handleMissingParam(MissingServletRequestParameterException ex) {
        return ApiResponses.badRequest("missing required parameter: " + ex.getParameterName());
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<Map<String, Object>> handleTypeMismatch(MethodArgumentTypeMismatchException ex) {
        return ApiResponses.badRequest("invalid value for parameter: " + ex.getName());
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, Object>> handleResponseStatus(ResponseStatusException ex) {
        HttpStatus status = HttpStatus.resolve(ex.getStatusCode().value());
        HttpStatus effective = status == null ? HttpStatus.INTERNAL_SERVER_ERROR : status;
        String code = effective.is4xxClientError() ? "bad_request" : "internal_error";
        if (effective == HttpStatus.NOT_FOUND) {
            code = "not_found";
        } else if (effective == HttpStatus.UNAUTHORIZED) {
            code = "unauthorized";
        } else if (effective == HttpStatus.FORBIDDEN) {
            code = "forbidden";
        } else if (effective == HttpStatus.TOO_MANY_REQUESTS) {
            code = "too_many_requests";
        }
        String message = ex.getReason() == null ? effective.getReasonPhrase() : ex.getReason();
        return ApiResponses.error(effective, code, message);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handleUnexpected(Exception ex) {
        log.error("Unhandled exception while processing HTTP request", ex);
        return ApiResponses.error(HttpStatus.INTERNAL_SERVER_ERROR, "internal_error", "internal server error");
    }
}
