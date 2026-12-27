package com.example.paymentpolling.config;

import com.example.paymentpolling.merchant.MerchantDirectory;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.security.autoconfigure.actuate.web.servlet.EndpointRequest;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.www.BasicAuthenticationFilter;

/**
 * Two kinds of caller:
 * <ul>
 *   <li>Merchants, on the payment API ({@code /api/payments/**}, {@code /api/audit}, {@code /api/statements/*}):
 *       {@code Authorization: Bearer <api key>}, see
 *       {@link MerchantApiKeyFilter}. Ops may also read payments and ask for a check (support), with HTTP Basic.</li>
 *   <li>Ops, on {@code /api/admin/**} and actuator (except health and info, for load balancers and probes): HTTP Basic.</li>
 * </ul>
 * The two fakes, which stand in for outside systems, and the demo page stay open.
 *
 * <p>Stateless: no session cookie is ever issued, credentials come with every request. CSRF protection is off
 * because nothing here relies on cookies; browsers do cache Basic credentials, though, so call these endpoints
 * from curl or a tool, not a browser tab you also use for other sites.
 */
@Configuration
@EnableConfigurationProperties({SecurityProperties.class, RateLimitProperties.class, AuthFailureLimitProperties.class,
        OpsLoginLimitProperties.class})
public class SecurityConfig {

    static final String OPS = "OPS";
    static final String METRICS = "METRICS";

    private static final Logger log = LoggerFactory.getLogger(SecurityConfig.class);

    /** The merchant API: who is calling decides whose payments (and audit events) they see (checked again in the controllers). */
    @Bean
    @Order(1)
    SecurityFilterChain merchantApi(HttpSecurity http, MerchantDirectory merchants, MerchantRateLimiter rateLimiter,
                                    AuthFailureLimiter authFailures, OpsLoginLimiter opsLogins, ClientAddresses addresses)
            throws Exception {
        http.securityMatcher("/api/payments", "/api/payments/**", "/api/audit", "/api/statements/*", "/api/webhook", "/api/webhook/**",
                        "/api/keys", "/api/keys/**")
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.GET, "/api/audit").hasRole(MerchantApiKeyFilter.ROLE) // ops: /api/admin/audit
                        .requestMatchers(HttpMethod.GET, "/api/statements/*").hasRole(MerchantApiKeyFilter.ROLE) // ops: /api/admin/statements
                        .requestMatchers("/api/webhook", "/api/webhook/**").hasRole(MerchantApiKeyFilter.ROLE)
                        .requestMatchers("/api/keys", "/api/keys/**").hasRole(MerchantApiKeyFilter.ROLE) // ops: /api/admin/merchants/{id}/keys
                        .requestMatchers(HttpMethod.POST, "/api/payments").hasRole(MerchantApiKeyFilter.ROLE)
                        .requestMatchers(HttpMethod.GET, "/api/payments", "/api/payments/*").hasAnyRole(MerchantApiKeyFilter.ROLE, OPS)
                        .requestMatchers(HttpMethod.GET, "/api/payments/*/refunds", "/api/payments/*/refunds/*")
                        .hasAnyRole(MerchantApiKeyFilter.ROLE, OPS)
                        .requestMatchers(HttpMethod.POST, "/api/payments/*/check-now", "/api/payments/*/cancel", "/api/payments/*/refunds")
                        .hasAnyRole(MerchantApiKeyFilter.ROLE, OPS)
                        .anyRequest().denyAll())
                .addFilterBefore(new MerchantApiKeyFilter(merchants, rateLimiter, authFailures, addresses), BasicAuthenticationFilter.class)
                .addFilterBefore(new OpsLoginLimitFilter(opsLogins, addresses), BasicAuthenticationFilter.class)
                .httpBasic(basic -> basic.authenticationEntryPoint((req, res, e) -> writeUnauthorized(res, "Unknown ops credentials")))
                .exceptionHandling(ex -> ex.authenticationEntryPoint((req, res, e) -> {
                    // No credentials at all (a wrong key was answered in the filter, a wrong ops password by Basic).
                    if (req.getAttribute(MerchantApiKeyFilter.CLIENT_ADDRESS) instanceof String address) {
                        authFailures.recordFailure(address, AuthFailureLimiter.Reason.MISSING);
                    }
                    writeUnauthorized(res, "Send your API key: Authorization: Bearer <key>");
                }))
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .csrf(csrf -> csrf.disable());
        return http.build();
    }

    /** 401 as a problem detail, pointing at the Bearer scheme (not Basic, so browsers don't pop up a login box). */
    static void writeUnauthorized(HttpServletResponse response, String detail) throws IOException {
        response.setStatus(HttpStatus.UNAUTHORIZED.value());
        response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer realm=\"payments\"");
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        response.getWriter().write("{\"status\":401,\"title\":\"Unauthorized\",\"detail\":\"" + detail + "\"}");
    }

    @Bean
    @Order(2)
    SecurityFilterChain securityFilterChain(HttpSecurity http, OpsLoginLimiter opsLogins, ClientAddresses addresses,
                                            org.springframework.core.env.Environment env) throws Exception {
        boolean production = ProductionReadiness.isProduction(env);
        http.authorizeHttpRequests(auth -> auth
                        // Production mode: the demo page and the fake provider and merchant don't exist for anyone.
                        .requestMatchers("/demo.html", "/fake-psp/**", "/fake-merchant/**")
                        .access((authentication, context) -> new org.springframework.security.authorization.AuthorizationDecision(!production))
                        .requestMatchers(EndpointRequest.to("health", "info")).permitAll()
                        .requestMatchers(EndpointRequest.to("prometheus")).hasAnyRole(METRICS, OPS)
                        .requestMatchers(EndpointRequest.toAnyEndpoint()).hasRole(OPS)
                        .requestMatchers("/api/admin/**").hasRole(OPS)
                        // Alertmanager's heartbeat (WatchdogController), with the monitoring account
                        .requestMatchers("/api/watchdog/**").hasAnyRole(METRICS, OPS)
                        .anyRequest().permitAll())
                .addFilterBefore(new OpsLoginLimitFilter(opsLogins, addresses), BasicAuthenticationFilter.class)
                .httpBasic(Customizer.withDefaults())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .csrf(csrf -> csrf.disable());
        return http.build();
    }

    /** Who is calling, by address: for the limits on wrong API keys and wrong ops passwords. */
    @Bean
    ClientAddresses clientAddresses(AuthFailureLimitProperties props) {
        return new ClientAddresses(props.trustedProxies());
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
