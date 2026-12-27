package com.xbleey.goldpricealert.web;

import com.xbleey.goldpricealert.service.AuthSessionService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

public class BearerTokenAuthenticationFilter extends OncePerRequestFilter {

    public static final String AUTH_SESSION_ATTR = BearerTokenAuthenticationFilter.class.getName() + ".AUTH_SESSION";

    private final AuthSessionService authSessionService;

    public BearerTokenAuthenticationFilter(AuthSessionService authSessionService) {
        this.authSessionService = authSessionService;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        if (SecurityContextHolder.getContext().getAuthentication() == null) {
            String token = BearerTokenExtractor.extract(request.getHeader(HttpHeaders.AUTHORIZATION));
            if (token != null) {
                authSessionService.getSession(token).ifPresent(session -> {
                    Authentication authentication = authSessionService.toAuthentication(session);
                    if (authentication instanceof AbstractAuthenticationToken tokenAuth) {
                        tokenAuth.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));
                    }
                    request.setAttribute(AUTH_SESSION_ATTR, session);
                    SecurityContextHolder.getContext().setAuthentication(authentication);
                });
            }
        }
        filterChain.doFilter(request, response);
    }
}
