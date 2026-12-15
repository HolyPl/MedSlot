package com.medslot.server.openapi;

import org.springframework.context.annotation.*;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;

@Configuration
public class DevelopmentDocsSecurity {
    @Bean @Order(0)
    SecurityFilterChain documentationSecurity(HttpSecurity http, org.springframework.core.env.Environment environment) throws Exception {
        boolean enabled=environment.matchesProfiles("identity & dev-openapi & !prod");
        return http.securityMatcher("/v3/api-docs/**", "/v3/api-docs.yaml", "/swagger-ui/**", "/swagger-ui.html")
            .authorizeHttpRequests(a -> {if(enabled)a.anyRequest().permitAll();else a.anyRequest().denyAll();}).build();
    }
}
