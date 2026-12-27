package com.xbleey.goldpricealert.controller;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.LinkedHashMap;
import java.util.Map;

public final class ApiResponses {

    private ApiResponses() {
    }

    public static ResponseEntity<Map<String, Object>> badRequest(String message) {
        return error(HttpStatus.BAD_REQUEST, "bad_request", message);
    }

    public static ResponseEntity<Map<String, Object>> unauthorized(String message) {
        return error(HttpStatus.UNAUTHORIZED, "unauthorized", message);
    }

    public static ResponseEntity<Map<String, Object>> notFound(String message) {
        return error(HttpStatus.NOT_FOUND, "not_found", message);
    }

    public static ResponseEntity<Map<String, Object>> conflict(String message) {
        return error(HttpStatus.CONFLICT, "conflict", message);
    }

    public static ResponseEntity<Map<String, Object>> tooManyRequests(String message) {
        return error(HttpStatus.TOO_MANY_REQUESTS, "too_many_requests", message);
    }

    public static ResponseEntity<Map<String, Object>> error(HttpStatus status, String code, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", code);
        body.put("message", message);
        return ResponseEntity.status(status).body(body);
    }
}
