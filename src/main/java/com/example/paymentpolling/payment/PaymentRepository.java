package com.example.paymentpolling.payment;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface PaymentRepository extends JpaRepository<Payment, UUID> {

    /**
     * Compare-and-set transition out of PENDING. Returns 1 if this call moved the payment
     * to its final state, 0 if it was already final (a retry, a replay or a race).
     * {@code finalizedBy} records who made the change, so a retry by the same caller can tell
     * its own earlier commit apart from someone else's.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update Payment p
               set p.status = :status, p.failureReason = :reason, p.finalizedAt = :at, p.finalizedBy = :by,
                   p.version = p.version + 1
             where p.id = :id and p.status = com.example.paymentpolling.payment.PaymentStatus.PENDING
            """)
    int finalizeIfPending(@Param("id") UUID id,
                          @Param("status") PaymentStatus status,
                          @Param("reason") String reason,
                          @Param("at") Instant at,
                          @Param("by") String finalizedBy);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update Payment p set p.pspReference = :ref, p.version = p.version + 1
             where p.id = :id and p.pspReference is null
            """)
    int setPspReferenceIfMissing(@Param("id") UUID id, @Param("ref") String pspReference);

    long countByStatus(PaymentStatus status);

    Optional<Payment> findByMerchantIdAndIdempotencyKey(String merchantId, String idempotencyKey);

    @Query("select min(p.createdAt) from Payment p where p.status = com.example.paymentpolling.payment.PaymentStatus.PENDING")
    Instant oldestPendingCreatedAt();

    /** Payments saved but never submitted to the provider: candidates for the workflow starter to (re)start. */
    List<Payment> findTop100ByStatusAndPspReferenceIsNullAndCreatedAtBeforeOrderByCreatedAt(PaymentStatus status, Instant before);
}
