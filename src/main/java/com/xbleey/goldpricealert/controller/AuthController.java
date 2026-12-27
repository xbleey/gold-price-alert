package com.xbleey.goldpricealert.controller;

import com.xbleey.goldpricealert.service.AuthRateLimitException;
import com.xbleey.goldpricealert.service.AuthSessionService;
import com.xbleey.goldpricealert.web.BearerTokenAuthenticationFilter;
import com.xbleey.goldpricealert.web.BearerTokenExtractor;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.Optional;

@RestController
@RequestMapping("/auth")
public class AuthController {

    private final AuthSessionService authSessionService;

    public AuthController(AuthSessionService authSessionService) {
        this.authSessionService = authSessionService;
    }

    @PostMapping("/login")
    public ResponseEntity<Map<String, Object>> login(@RequestBody(required = false) LoginRequest request) {
        if (request == null) {
            return ApiResponses.badRequest("request body must not be null");
        }
        try {
            AuthSessionService.AuthSession session = authSessionService.login(request.username(), request.password());
            return ResponseEntity.ok(Map.of(
                    "status", "ok",
                    "tokenType", "Bearer",
                    "accessToken", session.token(),
                    "expiresAt", session.expiresAt(),
                    "username", session.username(),
                    "role", session.role()
            ));
        } catch (IllegalArgumentException ex) {
            return ApiResponses.badRequest(ex.getMessage());
        } catch (AuthRateLimitException ex) {
            return ApiResponses.tooManyRequests(ex.getMessage());
        } catch (AuthenticationException ex) {
            return ApiResponses.unauthorized("invalid username or password");
        } catch (IllegalStateException ex) {
            return ApiResponses.error(HttpStatus.INTERNAL_SERVER_ERROR, "internal_error", "login failed");
        }
    }

    @PostMapping("/logout")
    public ResponseEntity<Map<String, Object>> logout(HttpServletRequest request) {
        String token = BearerTokenExtractor.extract(request.getHeader(HttpHeaders.AUTHORIZATION));
        if (token == null) {
            return ResponseEntity.ok(Map.of(
                    "status", "logged_out",
                    "revoked", false
            ));
        }
        try {
            boolean revoked = authSessionService.logout(token);
            return ResponseEntity.ok(Map.of(
                    "status", "logged_out",
                    "revoked", revoked
            ));
        } catch (IllegalStateException ex) {
            return ApiResponses.error(HttpStatus.INTERNAL_SERVER_ERROR, "internal_error", "logout failed");
        }
    }

    @GetMapping("/me")
    public ResponseEntity<Map<String, Object>> me(HttpServletRequest request, Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()) {
            return ApiResponses.unauthorized("invalid or expired token");
        }
        Optional<AuthSessionService.AuthSession> sessionOpt = resolveSession(request);
        return sessionOpt
                .map(session -> ResponseEntity.ok(Map.of(
                        "username", session.username(),
                        "role", session.role(),
                        "authorities", extractAuthorities(authentication),
                        "expiresAt", session.expiresAt()
                )))
                .orElseGet(() -> ApiResponses.unauthorized("invalid or expired token"));
    }

    private Optional<AuthSessionService.AuthSession> resolveSession(HttpServletRequest request) {
        Object attr = request.getAttribute(BearerTokenAuthenticationFilter.AUTH_SESSION_ATTR);
        if (attr instanceof AuthSessionService.AuthSession cachedSession) {
            return Optional.of(cachedSession);
        }
        String token = BearerTokenExtractor.extract(request.getHeader(HttpHeaders.AUTHORIZATION));
        if (token == null) {
            return Optional.empty();
        }
        return authSessionService.getSession(token);
    }

    private List<String> extractAuthorities(Authentication authentication) {
        return authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .toList();
    }

    public record LoginRequest(String username, String password) {
    }
}
