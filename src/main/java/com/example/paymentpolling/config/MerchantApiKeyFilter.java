package com.example.paymentpolling.config;

import com.example.paymentpolling.merchant.MerchantDirectory;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.Optional;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * {@code Authorization: Bearer <api key>} → authenticated as that merchant (principal name = merchant id,
 * role MERCHANT). A bearer token that matches no merchant is answered 401 right here. Requests without a bearer
 * token pass through untouched (they may use HTTP Basic as ops, or be refused later).
 *
 * <p>Deliberately not a Spring bean: Spring Boot would also register it as a servlet filter for every request.
 */
class MerchantApiKeyFilter extends OncePerRequestFilter {

    static final String ROLE = "MERCHANT";
    private static final String PREFIX = "Bearer ";

    private final MerchantDirectory merchants;

    MerchantApiKeyFilter(MerchantDirectory merchants) {
        this.merchants = merchants;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (header == null || !header.regionMatches(true, 0, PREFIX, 0, PREFIX.length())) {
            chain.doFilter(request, response);
            return;
        }
        Optional<String> merchant = merchants.merchantForApiKey(header.substring(PREFIX.length()).trim());
        if (merchant.isEmpty()) {
            SecurityConfig.writeUnauthorized(response, "Unknown API key");
            return;
        }
        var auth = new UsernamePasswordAuthenticationToken(merchant.get(), null,
                List.of(new SimpleGrantedAuthority("ROLE_" + ROLE)));
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(auth);
        SecurityContextHolder.setContext(context);
        chain.doFilter(request, response);
    }
}
