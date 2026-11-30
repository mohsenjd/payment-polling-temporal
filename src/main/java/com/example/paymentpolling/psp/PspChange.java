package com.example.paymentpolling.psp;

import java.time.Instant;

/** One entry of the provider's "changed since" feed. */
public record PspChange(String reference, String clientReference, PspStatus status, String declineReason,
                        Instant updatedAt) {

    public PspPaymentResponse toResponse() {
        return new PspPaymentResponse(reference, clientReference, null, null, status, declineReason);
    }
}
