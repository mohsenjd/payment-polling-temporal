package com.example.paymentpolling.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Runs before Spring's HTTP Basic check, on every request that sends Basic credentials (there is no login page:
 * with Basic every request is a login). A limited address gets 429 before the password is checked. Afterwards,
 * a 401 means the credentials were wrong (nothing else answers 401 to a Basic request), anything else that they
 * worked.
 *
 * <p>Not a Spring bean, for the same reason as {@link MerchantApiKeyFilter}.
 */
class OpsLoginLimitFilter extends OncePerRequestFilter {

    private static final String BASIC = "Basic ";

    private final OpsLoginLimiter limiter;
    private final ClientAddresses addresses;

    OpsLoginLimitFilter(OpsLoginLimiter limiter, ClientAddresses addresses) {
        this.limiter = limiter;
        this.addresses = addresses;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (header == null || !header.regionMatches(true, 0, BASIC, 0, BASIC.length())) {
            chain.doFilter(request, response);
            return;
        }
        String credentials = header.substring(BASIC.length()).trim();
        String address = addresses.of(request);
        Duration blocked = limiter.blockedFor(address, credentials);
        if (!blocked.isZero()) {
            long seconds = Math.max(1, (blocked.toMillis() + 999) / 1000);
            response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
            response.setHeader(HttpHeaders.RETRY_AFTER, String.valueOf(seconds));
            response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
            response.getWriter().write("{\"status\":429,\"title\":\"Too Many Requests\",\"detail\":\"Too many wrong "
                    + "passwords from your address. Retry after " + seconds + " s.\"}");
            return;
        }
        chain.doFilter(request, response);
        if (response.getStatus() == HttpStatus.UNAUTHORIZED.value()) {
            limiter.recordFailure(address, username(credentials));
        } else {
            limiter.recordSuccess(credentials);
        }
    }

    private static String username(String base64) {
        try {
            String decoded = new String(Base64.getDecoder().decode(base64), StandardCharsets.UTF_8);
            int colon = decoded.indexOf(':');
            return colon < 0 ? decoded : decoded.substring(0, colon);
        } catch (IllegalArgumentException notBase64) {
            return "";
        }
    }
}
