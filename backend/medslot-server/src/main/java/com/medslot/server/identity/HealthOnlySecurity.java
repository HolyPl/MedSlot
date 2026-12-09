package com.medslot.server.identity;
import org.springframework.context.annotation.*;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;
@Configuration @Profile("!identity")
public class HealthOnlySecurity {
 @Bean SecurityFilterChain healthOnly(HttpSecurity http) throws Exception {
  return http.csrf(c->c.disable()).authorizeHttpRequests(a->a.requestMatchers("/api/**").denyAll().anyRequest().permitAll()).build();
 }
}

