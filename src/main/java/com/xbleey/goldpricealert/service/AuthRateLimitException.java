package com.xbleey.goldpricealert.service;

public class AuthRateLimitException extends RuntimeException {

    public AuthRateLimitException(String message) {
        super(message);
    }
}
