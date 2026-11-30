package com.example.paymentpolling.payment;

import jakarta.validation.Valid;
import java.net.URI;
import java.util.UUID;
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

    @PostMapping("/{id}/check-now")
    public ResponseEntity<Void> checkNow(@PathVariable UUID id) {
        service.checkNow(id);
        return ResponseEntity.accepted().build();
    }
}
