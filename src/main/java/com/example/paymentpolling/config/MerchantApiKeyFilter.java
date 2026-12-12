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
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * {@code Authorization: Bearer <api key>} → authenticated as that merchant (principal name = merchant id,
 * role MERCHANT). A bearer token that matches no merchant is answered 401 right here. Requests without a bearer
 * token pass through untouched (they may use HTTP Basic as ops, or be refused later).
 *
 * <p>Then the merchant's rate limit: over it, 429 with {@code Retry-After}, before any work is done. Ops (Basic)
 * are not limited.
 *
 * <p>Deliberately not a Spring bean: Spring Boot would also register it as a servlet filter for every request.
 */
class MerchantApiKeyFilter extends OncePerRequestFilter {

    static final String ROLE = "MERCHANT";
    private static final String PREFIX = "Bearer ";

    private final MerchantDirectory merchants;
    private final MerchantRateLimiter rateLimiter;

    MerchantApiKeyFilter(MerchantDirectory merchants, MerchantRateLimiter rateLimiter) {
        this.merchants = merchants;
        this.rateLimiter = rateLimiter;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (header == null || !header.regionMatches(true, 0, PREFIX, 0, PREFIX.length())) {
            chain.doFilter(request, response);
            return;
        }
        Optional<MerchantDirectory.ApiKeyMatch> match = merchants.merchantForApiKey(header.substring(PREFIX.length()).trim());
        if (match.isEmpty()) {
            SecurityConfig.writeUnauthorized(response, "Unknown or revoked API key");
            return;
        }
        String merchant = match.get().merchantId();
        var decision = rateLimiter.tryAcquire(merchant);
        if (!decision.allowed()) {
            long seconds = Math.max(1, (decision.retryAfter().toMillis() + 999) / 1000);
            response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
            response.setHeader(HttpHeaders.RETRY_AFTER, String.valueOf(seconds));
            response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
            response.getWriter().write("{\"status\":429,\"title\":\"Too Many Requests\",\"detail\":\"Rate limit for merchant "
                    + merchant + " exceeded (" + fmt(decision.limit().requestsPerSecond()) + " requests per second, bursts up to "
                    + decision.limit().burst() + "). Retry after " + seconds + " s.\"}");
            return;
        }
        var auth = new UsernamePasswordAuthenticationToken(merchant, null,
                List.of(new SimpleGrantedAuthority("ROLE_" + ROLE)));
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(auth);
        SecurityContextHolder.setContext(context);
        chain.doFilter(request, response);
    }

    private static String fmt(double d) {
        return d == Math.rint(d) ? String.valueOf((long) d) : String.valueOf(d);
    }
}
