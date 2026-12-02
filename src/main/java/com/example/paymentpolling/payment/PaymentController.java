package com.example.paymentpolling.payment;

import jakarta.validation.Valid;
import java.net.URI;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/payments")
public class PaymentController {

    private final PaymentService service;

    public PaymentController(PaymentService service) {
        this.service = service;
    }

    @PostMapping
    public ResponseEntity<PaymentView> create(@Valid @RequestBody CreatePaymentRequest request) {
        Payment payment = service.create(request);
        return ResponseEntity.created(URI.create("/api/payments/" + payment.getId()))
                .body(PaymentView.of(payment, null));
    }

    @GetMapping("/{id}")
    public ResponseEntity<PaymentView> get(@PathVariable UUID id) {
        return ResponseEntity.of(service.find(id));
    }

    public record CheckNowResponse(PaymentStatus status, String message) {
    }

    /**
     * 202 when the workflow was asked to poll; 409 with the current status when there is nothing to poll
     * (already final, or tracking not started yet); 404 for an unknown payment.
     */
    @PostMapping("/{id}/check-now")
    public ResponseEntity<CheckNowResponse> checkNow(@PathVariable UUID id) {
        var result = service.checkNow(id);
        return switch (result.outcome()) {
            case SIGNALLED -> ResponseEntity.accepted()
                    .body(new CheckNowResponse(result.status(), "Checking with the provider now"));
            case ALREADY_FINAL -> ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(new CheckNowResponse(result.status(), "Payment is already final; nothing to check"));
            case NOT_TRACKED -> ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(new CheckNowResponse(result.status(), "Tracking has not started yet; it starts automatically shortly"));
            case UNKNOWN_PAYMENT -> ResponseEntity.notFound().build();
        };
    }
}
