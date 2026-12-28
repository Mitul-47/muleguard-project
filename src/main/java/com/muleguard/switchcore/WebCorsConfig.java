package com.muleguard.switchcore;

import com.muleguard.config.MuleGuardProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Configures CORS for the Vite/React operator dashboard ({@code frontend/}).
 */
@Configuration
public class WebCorsConfig implements WebMvcConfigurer {

    private final MuleGuardProperties properties;

    public WebCorsConfig(MuleGuardProperties properties) {
        this.properties = properties;
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        String[] origins = properties.getCors().getAllowedOrigins().toArray(String[]::new);
        registry.addMapping("/api/**")
                .allowedOrigins(origins)
                .allowedMethods("GET", "POST", "OPTIONS")
                .allowedHeaders("Content-Type", ApiKeyAuthFilter.HEADER_NAME)
                .maxAge(3600);
    }
}
