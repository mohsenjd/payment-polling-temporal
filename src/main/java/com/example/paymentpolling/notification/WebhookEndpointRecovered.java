package com.example.paymentpolling.notification;

/** A paused endpoint accepted a webhook (a test or a redelivery): it should be resumed. Published after the send. */
public record WebhookEndpointRecovered(String merchantId, WebhookDeliveryLog.Trigger trigger) {
}
