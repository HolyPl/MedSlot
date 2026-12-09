package com.medslot.server.identity;

import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import org.springframework.context.annotation.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.web.filter.OncePerRequestFilter;
import java.util.List;

@Configuration
@Profile("identity")
public class IdentityConfiguration {
 @Bean IdentityService identityService(@Value("${medslot.db.schema:medslot}") String schema) {
  if(!schema.matches("[a-z][a-z0-9_]{0,62}")) throw new IllegalArgumentException("Invalid schema");
  var ds=DatabaseMigrations.environmentDataSource();
  DatabaseMigrations.configure(ds,schema).migrate();
  ds.setCurrentSchema(schema+",public");
  return new IdentityService(ds);
 }
 @Bean SecurityFilterChain identitySecurity(HttpSecurity http,IdentityService service) throws Exception {
  return http.csrf(c->c.disable()).sessionManagement(s->s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
   .requestCache(c->c.disable()).httpBasic(c->c.disable()).formLogin(c->c.disable())
   .authorizeHttpRequests(a->a.dispatcherTypeMatchers(DispatcherType.ERROR).permitAll().requestMatchers("/actuator/health/**").permitAll()
    .requestMatchers(org.springframework.http.HttpMethod.POST,"/api/auth/login").permitAll().anyRequest().authenticated())
   .exceptionHandling(e->e.authenticationEntryPoint((q,r,x)->r.sendError(401)).accessDeniedHandler((q,r,x)->r.sendError(403)))
   .addFilterBefore(new OncePerRequestFilter() {
    protected void doFilterInternal(HttpServletRequest q,HttpServletResponse r,FilterChain chain) throws ServletException,IOException {
     String header=q.getHeader("Authorization");
     if(header!=null) {
      try {
       if(!header.startsWith("Bearer ")) throw new IdentityService.Denied();
       var actor=service.authenticate(header.substring(7));
       SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(actor,null,List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
      } catch(IdentityService.Denied e) {r.sendError(401);return;}
     }
     chain.doFilter(q,r);
    }
   },AnonymousAuthenticationFilter.class).build();
 }
}

