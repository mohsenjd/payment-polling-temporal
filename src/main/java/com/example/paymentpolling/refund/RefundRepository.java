package com.example.paymentpolling.refund;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface RefundRepository extends JpaRepository<Refund, UUID> {

    List<Refund> findByPaymentIdOrderByCreatedAt(UUID paymentId);

    Optional<Refund> findByPaymentIdAndIdempotencyKey(UUID paymentId, String idempotencyKey);

    /** Total of this payment's refunds in the given statuses (0 if none). */
    @Query("select coalesce(sum(r.amount), 0) from Refund r where r.paymentId = :paymentId and r.status in :statuses")
    BigDecimal sumAmount(@Param("paymentId") UUID paymentId, @Param("statuses") Collection<RefundStatus> statuses);

    /** Compare-and-set out of PENDING, like {@code PaymentRepository.finalizeIfPending}. */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update Refund r
               set r.status = :status, r.failureReason = :reason, r.finalizedAt = :at, r.finalizedBy = :by,
                   r.version = r.version + 1
             where r.id = :id and r.status = com.example.paymentpolling.refund.RefundStatus.PENDING
            """)
    int finalizeIfPending(@Param("id") UUID id, @Param("status") RefundStatus status, @Param("reason") String reason,
                          @Param("at") Instant at, @Param("by") String finalizedBy);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update Refund r set r.pspReference = :ref, r.version = r.version + 1 where r.id = :id and r.pspReference is null")
    int setPspReferenceIfMissing(@Param("id") UUID id, @Param("ref") String pspReference);

    long countByStatus(RefundStatus status);

    @Query("select min(r.createdAt) from Refund r where r.status = com.example.paymentpolling.refund.RefundStatus.PENDING")
    Instant oldestPendingCreatedAt();

    /** Refunds saved but never sent to the provider: candidates for PendingRefundStarter. */
    List<Refund> findTop100ByStatusAndPspReferenceIsNullAndCreatedAtBeforeOrderByCreatedAt(RefundStatus status, Instant before);
}
