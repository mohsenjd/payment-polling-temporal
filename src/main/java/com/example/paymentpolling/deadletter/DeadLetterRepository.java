package com.example.paymentpolling.deadletter;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface DeadLetterRepository extends JpaRepository<DeadLetter, UUID> {

    /** The payment's own notification (not one about a refund). */
    Optional<DeadLetter> findByPaymentIdAndChannelAndRefundIdIsNullAndChargebackIdIsNullAndStatus(UUID paymentId, NotificationChannel channel, DeadLetterStatus status);

    Optional<DeadLetter> findByRefundIdAndChannelAndStatus(UUID refundId, NotificationChannel channel, DeadLetterStatus status);

    Optional<DeadLetter> findByChargebackIdAndChannelAndStatus(UUID chargebackId, NotificationChannel channel, DeadLetterStatus status);

    List<DeadLetter> findTop200ByStatusOrderByCreatedAtDesc(DeadLetterStatus status);

    List<DeadLetter> findTop200ByOrderByCreatedAtDesc();

    long countByStatusAndChannel(DeadLetterStatus status, NotificationChannel channel);
}
