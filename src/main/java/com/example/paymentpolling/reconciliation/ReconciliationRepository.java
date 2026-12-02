package com.example.paymentpolling.reconciliation;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/** Every write is a guarded update, so activity retries are harmless. */
public interface ReconciliationRepository extends JpaRepository<Reconciliation, UUID> {

    @Modifying
    @Query(value = """
            insert into reconciliations (payment_id, status, psp_reference, created_at, updated_at, version)
            values (:id, 'CHECKING', :ref, :now, :now, 0)
            on conflict (payment_id) do nothing
            """, nativeQuery = true)
    int insertIfAbsent(@Param("id") UUID paymentId, @Param("ref") String pspReference, @Param("now") Instant now);

    /** CHECKING → the outcome. {@code closedAt} is null for NEEDS_ACTION, which stays open. */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update Reconciliation r
               set r.status = :status, r.providerStatus = :providerStatus,
                   r.pspReference = coalesce(:ref, r.pspReference), r.detail = :detail,
                   r.updatedAt = :now, r.closedAt = :closedAt, r.version = r.version + 1
             where r.paymentId = :id and r.status = com.example.paymentpolling.reconciliation.ReconciliationStatus.CHECKING
            """)
    int recordOutcome(@Param("id") UUID paymentId, @Param("status") ReconciliationStatus status,
                      @Param("providerStatus") String providerStatus, @Param("ref") String pspReference,
                      @Param("detail") String detail, @Param("now") Instant now, @Param("closedAt") Instant closedAt);

    /** NEEDS_ACTION → ACCEPTED or RESOLVED. */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update Reconciliation r
               set r.status = :status, r.resolutionNote = :note, r.updatedAt = :now, r.closedAt = :now,
                   r.version = r.version + 1
             where r.paymentId = :id and r.status = com.example.paymentpolling.reconciliation.ReconciliationStatus.NEEDS_ACTION
            """)
    int close(@Param("id") UUID paymentId, @Param("status") ReconciliationStatus status, @Param("note") String note,
              @Param("now") Instant now);

    long countByStatus(ReconciliationStatus status);

    List<Reconciliation> findTop200ByOrderByCreatedAtDesc();

    List<Reconciliation> findTop200ByStatusOrderByCreatedAtDesc(ReconciliationStatus status);
}
