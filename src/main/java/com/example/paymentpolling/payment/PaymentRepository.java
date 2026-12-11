package com.example.paymentpolling.payment;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Pageable;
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

    /**
     * EXPIRED → SUCCEEDED, after ops accepted a payment the provider settled late. Compare-and-set like
     * {@link #finalizeIfPending}; {@code finalizedBy} lets a retry recognise its own earlier commit.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update Payment p
               set p.status = com.example.paymentpolling.payment.PaymentStatus.SUCCEEDED, p.failureReason = null,
                   p.finalizedAt = :at, p.finalizedBy = :by, p.version = p.version + 1
             where p.id = :id and p.status = com.example.paymentpolling.payment.PaymentStatus.EXPIRED
            """)
    int acceptLateSuccess(@Param("id") UUID id, @Param("at") Instant at, @Param("by") String finalizedBy);

    /** Expired payments that have no reconciliation yet: candidates for {@code ExpiredPaymentReconciler}. */
    @Query("""
            select p from Payment p
             where p.status = com.example.paymentpolling.payment.PaymentStatus.EXPIRED
               and not exists (select r from com.example.paymentpolling.reconciliation.Reconciliation r where r.paymentId = p.id)
             order by p.finalizedAt
            """)
    List<Payment> findExpiredWithoutReconciliation(Pageable page);

    long countByStatus(PaymentStatus status);

    /** Locks the row until the transaction ends: refunds check and record the amount left under this lock. */
    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from Payment p where p.id = :id")
    Optional<Payment> findByIdForUpdate(@Param("id") UUID id);

    /**
     * One page of a merchant's payments, newest first, strictly after the cursor position {@code (afterCreatedAt,
     * afterId)} (both null for the first page). Keyset paging: stable while new payments arrive, and served by
     * {@code payments_merchant_created_idx}. {@code status} null means any.
     */
    @Query(value = """
            select * from payments p
             where p.merchant_id = :merchant
               and (cast(:status as varchar) is null or p.status = cast(:status as varchar))
               and (cast(:afterCreatedAt as timestamptz) is null
                    or (p.created_at, p.id) < (cast(:afterCreatedAt as timestamptz), cast(:afterId as uuid)))
             order by p.created_at desc, p.id desc
             limit :limit
            """, nativeQuery = true)
    List<Payment> pageForMerchant(@Param("merchant") String merchantId, @Param("status") String status,
                                  @Param("afterCreatedAt") Instant afterCreatedAt, @Param("afterId") UUID afterId,
                                  @Param("limit") int limit);

    Optional<Payment> findByMerchantIdAndIdempotencyKey(String merchantId, String idempotencyKey);

    @Query("select min(p.createdAt) from Payment p where p.status = com.example.paymentpolling.payment.PaymentStatus.PENDING")
    Instant oldestPendingCreatedAt();

    /** Payments saved but never submitted to the provider: candidates for the workflow starter to (re)start. */
    List<Payment> findTop100ByStatusAndPspReferenceIsNullAndCreatedAtBeforeOrderByCreatedAt(PaymentStatus status, Instant before);
}
