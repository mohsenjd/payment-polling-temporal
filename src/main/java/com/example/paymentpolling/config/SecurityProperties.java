package com.example.paymentpolling.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Who may use the ops endpoints. Passwords carry a Spring Security encoding prefix: {@code {bcrypt}$2a$...}
 * in production (generate with {@code htpasswd -bnBC 12 "" <password> | tr -d ':\n'}), {@code {noop}...} for the demo.
 *
 * @param ops     admin API ({@code /api/admin/**}) and every actuator endpoint
 * @param metrics only {@code /actuator/prometheus}, for the Prometheus scraper
 */
@ConfigurationProperties("demo.security")
public record SecurityProperties(Account ops, Account metrics) {

    public record Account(String username, String password) {
    }
}
