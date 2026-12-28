package com.muleguard.switchcore;

import com.muleguard.config.MuleGuardProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.env.Environment;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Optional API key guard for {@code /api/v1/**}.
 * Enforced when {@code muleguard.security.require-api-key=true} or when running
 * under a non-dev profile with {@code muleguard.security.api-key} configured.
 */
@Component
public class ApiKeyAuthFilter extends OncePerRequestFilter {

    public static final String HEADER_NAME = "X-API-Key";

    private final MuleGuardProperties properties;
    private final Environment environment;

    public ApiKeyAuthFilter(MuleGuardProperties properties, Environment environment) {
        this.properties = properties;
        this.environment = environment;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        if (path == null || !path.startsWith("/api/v1/")) {
            return true;
        }
        if ("/api/v1/health".equals(path)) {
            return true;
        }
        boolean requireKey = properties.getSecurity().isRequireApiKey();
        boolean nonDevProfile = environment != null
                && environment.getActiveProfiles().length > 0
                && !environment.matchesProfiles("dev", "default", "test");
        return !requireKey && !nonDevProfile;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {

        String expected = properties.getSecurity().getApiKey();
        String provided = request.getHeader(HEADER_NAME);

        if (expected == null || expected.isBlank() || provided == null
                || !MessageDigest.isEqual(
                        expected.getBytes(StandardCharsets.UTF_8),
                        provided.getBytes(StandardCharsets.UTF_8))) {
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.getWriter().write("{\"error\":\"Unauthorized\",\"message\":\"Missing or invalid X-API-Key\"}");
            return;
        }

        filterChain.doFilter(request, response);
    }
}
