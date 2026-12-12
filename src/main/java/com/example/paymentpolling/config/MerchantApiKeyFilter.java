package com.example.paymentpolling.config;

import com.example.paymentpolling.merchant.MerchantDirectory;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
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
 * <p>Before any lookup, the address's limit on failed authentications ({@link AuthFailureLimiter}): an address that
 * keeps sending no key or a wrong one gets 429, unless it sends a key that worked recently.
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
    private static final String BASIC = "Basic ";
    /** Request attribute: the client address, for the 401 entry point to count a missing key against. */
    static final String CLIENT_ADDRESS = MerchantApiKeyFilter.class.getName() + ".clientAddress";

    private final MerchantRateLimiter rateLimiter;
    private final AuthFailureLimiter authFailures;
    private final ClientAddresses addresses;

    MerchantApiKeyFilter(MerchantDirectory merchants, MerchantRateLimiter rateLimiter, AuthFailureLimiter authFailures,
                         ClientAddresses addresses) {
        this.merchants = merchants;
        this.rateLimiter = rateLimiter;
        this.authFailures = authFailures;
        this.addresses = addresses;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (header != null && header.regionMatches(true, 0, BASIC, 0, BASIC.length())) {
            chain.doFilter(request, response); // ops: checked by Spring against in-memory users, no lookup to protect
            return;
        }
        String address = addresses.of(request);
        request.setAttribute(CLIENT_ADDRESS, address);
        boolean bearer = header != null && header.regionMatches(true, 0, PREFIX, 0, PREFIX.length());
        String key = bearer ? header.substring(PREFIX.length()).trim() : null;
        String keyHash = bearer && !key.isEmpty() && key.length() <= 512 ? MerchantDirectory.hash(key) : null;
        if (keyHash == null || !authFailures.isKnownKey(keyHash)) {
            Duration blocked = authFailures.blockedFor(address);
            if (!blocked.isZero()) {
                long seconds = seconds(blocked);
                writeTooManyRequests(response, seconds, "Too many requests without a valid API key from your address. Retry after "
                        + seconds + " s.");
                return;
            }
        }
        if (!bearer) {
            chain.doFilter(request, response); // no key: refused by the entry point, which counts the failure
            return;
        }
        Optional<MerchantDirectory.ApiKeyMatch> match = merchants.merchantForApiKey(key);
        if (match.isEmpty()) {
            authFailures.recordFailure(address, AuthFailureLimiter.Reason.UNKNOWN_KEY);
            SecurityConfig.writeUnauthorized(response, "Unknown or revoked API key");
            return;
        }
        authFailures.rememberKey(keyHash);
        String merchant = match.get().merchantId();
        var decision = rateLimiter.tryAcquire(merchant);
        if (!decision.allowed()) {
            long seconds = seconds(decision.retryAfter());
            writeTooManyRequests(response, seconds, "Rate limit for merchant " + merchant + " exceeded ("
                    + fmt(decision.limit().requestsPerSecond()) + " requests per second, bursts up to "
                    + decision.limit().burst() + "). Retry after " + seconds + " s.");
            return;
        }
        var auth = new UsernamePasswordAuthenticationToken(merchant, null,
                List.of(new SimpleGrantedAuthority("ROLE_" + ROLE)));
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(auth);
        SecurityContextHolder.setContext(context);
        chain.doFilter(request, response);
    }

    private static long seconds(Duration wait) {
        return Math.max(1, (wait.toMillis() + 999) / 1000);
    }

    private static void writeTooManyRequests(HttpServletResponse response, long retryAfterSeconds, String detail)
            throws IOException {
        response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
        response.setHeader(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfterSeconds));
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        response.getWriter().write("{\"status\":429,\"title\":\"Too Many Requests\",\"detail\":\"" + detail + "\"}");
    }

    private static String fmt(double d) {
        return d == Math.rint(d) ? String.valueOf((long) d) : String.valueOf(d);
    }
}
