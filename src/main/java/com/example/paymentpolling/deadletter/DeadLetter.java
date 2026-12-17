package com.example.paymentpolling.deadletter;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "dead_letters")
public class DeadLetter {

    @Id
    private UUID id;

    @Column(nullable = false)
    private UUID paymentId;

    /** Set when the notification was about a refund of the payment; null for the payment's own. */
    private UUID refundId;

    /** Set when the notification was about a chargeback of the payment. */
    private UUID chargebackId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private NotificationChannel channel;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private DeadLetterStatus status;

    @Column(length = 2000)
    private String lastError;

    @Column(nullable = false)
    private int replayAttempts;

    @Column(nullable = false)
    private Instant createdAt;

    @Column(nullable = false)
    private Instant updatedAt;

    private Instant closedAt;

    @Column(length = 1000)
    private String resolutionNote;

    @Version
    private long version;

    protected DeadLetter() {
    }

    public DeadLetter(UUID paymentId, NotificationChannel channel, String lastError) {
        this(paymentId, null, channel, lastError);
    }

    public DeadLetter(UUID paymentId, UUID refundId, NotificationChannel channel, String lastError) {
        this(paymentId, refundId, null, channel, lastError);
    }

    public DeadLetter(UUID paymentId, UUID refundId, UUID chargebackId, NotificationChannel channel, String lastError) {
        this.refundId = refundId;
        this.chargebackId = chargebackId;
        this.id = UUID.randomUUID();
        this.paymentId = paymentId;
        this.channel = channel;
        this.status = DeadLetterStatus.OPEN;
        this.lastError = truncate(lastError, 2000);
        this.createdAt = Instant.now();
        this.updatedAt = createdAt;
    }

    public void failedAgain(String error) {
        this.lastError = truncate(error, 2000);
        this.updatedAt = Instant.now();
    }

    /** A replay that finishes after the letter was closed another way (resolved, redelivered) changes nothing. */
    public void replayFailed(String error) {
        if (status != DeadLetterStatus.OPEN) {
            return;
        }
        replayAttempts++;
        failedAgain(error);
    }

    public void replayed() {
        if (status != DeadLetterStatus.OPEN) {
            return;
        }
        replayAttempts++;
        close(DeadLetterStatus.REPLAYED, null);
    }

    public void resolve(String note) {
        close(DeadLetterStatus.RESOLVED, truncate(note, 1000));
    }

    private void close(DeadLetterStatus newStatus, String note) {
        this.status = newStatus;
        this.resolutionNote = note;
        this.updatedAt = Instant.now();
        this.closedAt = updatedAt;
    }

    private static String truncate(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }

    public UUID getId() { return id; }
    public UUID getPaymentId() { return paymentId; }
    public UUID getRefundId() { return refundId; }
    public UUID getChargebackId() { return chargebackId; }
    public NotificationChannel getChannel() { return channel; }
    public DeadLetterStatus getStatus() { return status; }
    public String getLastError() { return lastError; }
    public int getReplayAttempts() { return replayAttempts; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public Instant getClosedAt() { return closedAt; }
    public String getResolutionNote() { return resolutionNote; }
}
