package com.example.paymentpolling.notification;

/**
 * An automatic webhook was held, not sent: the merchant's endpoint is paused. Not a failure: the notification is
 * done (no retry, no dead letter), and the webhook is sent once the endpoint is resumed.
 */
public class WebhookPausedException extends RuntimeException {

    public WebhookPausedException(String merchantId, String eventId) {
        super("Webhook " + eventId + " held: merchant " + merchantId + "'s endpoint is paused");
    }
}
