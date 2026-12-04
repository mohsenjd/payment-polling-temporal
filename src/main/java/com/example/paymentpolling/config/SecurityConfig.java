package com.example.paymentpolling.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.actuate.autoconfigure.security.servlet.EndpointRequest;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;

/**
 * HTTP Basic on the ops surface: {@code /api/admin/**} and actuator (except health and info, for load balancers
 * and probes). The merchant API and the two fakes, which stand in for outside systems, stay open in this demo.
 *
 * <p>Stateless: no session cookie is ever issued, credentials come with every request. CSRF protection is off
 * because nothing here relies on cookies; browsers do cache Basic credentials, though, so call these endpoints
 * from curl or a tool, not a browser tab you also use for other sites.
 */
@Configuration
@EnableConfigurationProperties(SecurityProperties.class)
public class SecurityConfig {

    static final String OPS = "OPS";
    static final String METRICS = "METRICS";

    private static final Logger log = LoggerFactory.getLogger(SecurityConfig.class);

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        http.authorizeHttpRequests(auth -> auth
                        .requestMatchers(EndpointRequest.to("health", "info")).permitAll()
                        .requestMatchers(EndpointRequest.to("prometheus")).hasAnyRole(METRICS, OPS)
                        .requestMatchers(EndpointRequest.toAnyEndpoint()).hasRole(OPS)
                        .requestMatchers("/api/admin/**").hasRole(OPS)
                        .anyRequest().permitAll())
                .httpBasic(Customizer.withDefaults())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .csrf(csrf -> csrf.disable());
        return http.build();
    }

    @Bean
    PasswordEncoder passwordEncoder() {
        return PasswordEncoderFactories.createDelegatingPasswordEncoder(); // {bcrypt}, {noop}, ... by prefix
    }

    @Bean
    UserDetailsService users(SecurityProperties props) {
        warnIfDemoPassword(props.ops());
        warnIfDemoPassword(props.metrics());
        return new InMemoryUserDetailsManager(
                User.withUsername(props.ops().username()).password(props.ops().password()).roles(OPS).build(),
                User.withUsername(props.metrics().username()).password(props.metrics().password()).roles(METRICS).build());
    }

    private static void warnIfDemoPassword(SecurityProperties.Account account) {
        if (account.password().contains("change-me")) {
            log.warn("User '{}' still has the demo password: set demo.security.*.password before exposing this app",
                    account.username());
        }
    }
}
