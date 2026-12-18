package com.example.paymentpolling.notification;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import javax.net.ssl.SSLHandshakeException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;

/** Merchants get a category, never the exception's text (which can name internal addresses or classes). */
class DeliveryErrorsTest {

    private static ResourceAccessException io(Exception cause) {
        return new ResourceAccessException("I/O error on POST request for \"https://10.1.2.3:8443/x\": " + cause.getMessage(),
                cause instanceof java.io.IOException io ? io : new java.io.IOException(cause));
    }

    @Test
    void eachFailureIsACategoryWithoutInternalDetails() {
        assertThat(DeliveryErrors.describe(HttpServerErrorException.create(HttpStatus.BAD_GATEWAY, "Bad Gateway", null,
                "upstream 10.0.0.7 down".getBytes(), null))).isEqualTo("Your endpoint answered 502");
        assertThat(DeliveryErrors.describe(io(new ConnectException("Connection refused: 10.1.2.3:8443"))))
                .isEqualTo("Could not connect to your endpoint");
        assertThat(DeliveryErrors.describe(io(new SocketTimeoutException("Read timed out")))).isEqualTo("Your endpoint did not answer in time");
        assertThat(DeliveryErrors.describe(io(new UnknownHostException("nope.example")))).isEqualTo("Your endpoint's host name does not resolve");
        assertThat(DeliveryErrors.describe(io(new SSLHandshakeException("PKIX path building failed")))).isEqualTo("TLS failed: check your endpoint's certificate");
        assertThat(DeliveryErrors.describe(io(new CheckedDnsResolver.BlockedAddressException("rebind.example")))).isEqualTo(DeliveryErrors.NOT_ALLOWED);
        assertThat(DeliveryErrors.describe(new CallbackUrlPolicy.UnsafeCallbackUrlException("x"))).isEqualTo(DeliveryErrors.NOT_ALLOWED);
        assertThat(DeliveryErrors.describe(new IllegalStateException("org.example.Internal at 10.0.0.1"))).isEqualTo("Delivery failed");
    }
}
