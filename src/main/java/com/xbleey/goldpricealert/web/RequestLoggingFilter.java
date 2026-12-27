package com.xbleey.goldpricealert.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingRequestWrapper;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class RequestLoggingFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(RequestLoggingFilter.class);
    private static final int MAX_BODY_LENGTH = 2048;
    private static final String REDACTED = "[REDACTED]";
    private static final Set<String> SENSITIVE_PARAM_NAMES = Set.of(
            "password",
            "passwd",
            "pwd",
            "token",
            "accesstoken",
            "apikey",
            "api_key",
            "secret",
            "authorization"
    );
    private static final Pattern SENSITIVE_JSON_FIELD_PATTERN = Pattern.compile(
            "(\"(?:password|passwd|pwd|token|accessToken|apiKey|api_key|secret|authorization)\"\\s*:\\s*)(\"(?:\\\\.|[^\"\\\\])*\"|null|true|false|-?\\d+(?:\\.\\d+)?)",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern SENSITIVE_KV_PATTERN = Pattern.compile(
            "((?:^|[&\\s])(?:password|passwd|pwd|token|accessToken|apiKey|api_key|secret|authorization)=)([^&\\s]*)",
            Pattern.CASE_INSENSITIVE
    );

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        ContentCachingRequestWrapper wrappedRequest = wrapRequest(request);
        String method = wrappedRequest.getMethod();
        String path = wrappedRequest.getRequestURI();
        String query = sanitizeQuery(wrappedRequest.getQueryString());
        long startNanos = System.nanoTime();

        log.info("Request start: method={} path={} query={}", method, path, query);
        try {
            filterChain.doFilter(wrappedRequest, response);
        } finally {
            long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            int status = response.getStatus();
            boolean asyncStarted = wrappedRequest.isAsyncStarted();
            String params = formatParams(wrappedRequest);
            String body = resolveBody(wrappedRequest, path);
            log.info("Request end: method={} path={} status={} async={} durationMs={} params={} body={}",
                    method, path, status, asyncStarted, durationMs, params, body);
        }
    }

    private static ContentCachingRequestWrapper wrapRequest(HttpServletRequest request) {
        if (request instanceof ContentCachingRequestWrapper wrapped) {
            return wrapped;
        }
        return new ContentCachingRequestWrapper(request, MAX_BODY_LENGTH);
    }

    static String sanitizeQuery(String query) {
        if (query == null || query.isBlank()) {
            return "-";
        }
        return SENSITIVE_KV_PATTERN.matcher(query).replaceAll("$1" + REDACTED);
    }

    static String sanitizeBody(String payload) {
        if (payload == null || payload.isBlank()) {
            return "-";
        }
        String masked = SENSITIVE_JSON_FIELD_PATTERN.matcher(payload).replaceAll("$1\"" + REDACTED + "\"");
        masked = SENSITIVE_KV_PATTERN.matcher(masked).replaceAll("$1" + REDACTED);
        return masked;
    }

    static boolean isSensitiveBodyPath(String path) {
        if (path == null) {
            return false;
        }
        return path.equals("/auth/login")
                || path.equals("/auth/logout")
                || path.equals("/users")
                || path.startsWith("/users/")
                || path.equals("/ai/chat");
    }

    private static String formatParams(HttpServletRequest request) {
        Map<String, String[]> params = request.getParameterMap();
        if (params == null || params.isEmpty()) {
            return "-";
        }
        return params.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .map(entry -> {
                    String key = entry.getKey();
                    if (isSensitiveParamName(key)) {
                        return key + "=[" + REDACTED + "]";
                    }
                    return key + "=" + Arrays.toString(entry.getValue());
                })
                .collect(Collectors.joining(", "));
    }

    private static boolean isSensitiveParamName(String key) {
        if (key == null) {
            return false;
        }
        return SENSITIVE_PARAM_NAMES.contains(key.trim().toLowerCase(Locale.ROOT));
    }

    private static String resolveBody(ContentCachingRequestWrapper request, String path) {
        if (!isBodyLoggable(request)) {
            return "-";
        }
        if (isSensitiveBodyPath(path)) {
            return REDACTED;
        }
        byte[] content = request.getContentAsByteArray();
        if (content.length == 0) {
            return "-";
        }
        int length = Math.min(content.length, MAX_BODY_LENGTH);
        Charset charset = resolveCharset(request);
        String payload = new String(content, 0, length, charset);
        payload = sanitizeBody(payload.replaceAll("\\s+", " ").trim());
        if (content.length > MAX_BODY_LENGTH) {
            payload = payload + "...(" + content.length + " bytes)";
        }
        return payload.isEmpty() ? "-" : payload;
    }

    private static Charset resolveCharset(ContentCachingRequestWrapper request) {
        String encoding = Optional.ofNullable(request.getCharacterEncoding())
                .orElse(StandardCharsets.UTF_8.name());
        try {
            return Charset.forName(encoding);
        } catch (Exception ex) {
            return StandardCharsets.UTF_8;
        }
    }

    private static boolean isBodyLoggable(ContentCachingRequestWrapper request) {
        String contentType = request.getContentType();
        if (contentType == null || contentType.isBlank()) {
            return false;
        }
        if (contentType.startsWith(MediaType.APPLICATION_JSON_VALUE)) {
            return true;
        }
        if (contentType.startsWith(MediaType.APPLICATION_FORM_URLENCODED_VALUE)) {
            return true;
        }
        return contentType.startsWith("text/");
    }
}
