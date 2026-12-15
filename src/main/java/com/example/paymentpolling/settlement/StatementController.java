package com.example.paymentpolling.settlement;

import java.time.LocalDate;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * Daily statements: merchants read their own with their API key ({@code /api/statements/{date}}), ops any merchant's
 * ({@code /api/admin/statements/{merchantId}/{date}}). JSON, or CSV with {@code Accept: text/csv}. 409 with
 * Retry-After until the day is reconciled in full.
 */
@RestController
public class StatementController {

    static final MediaType CSV = MediaType.parseMediaType("text/csv");

    private final StatementService service;

    public StatementController(StatementService service) {
        this.service = service;
    }

    /** The merchant comes from the API key, never from the request. */
    @GetMapping(value = "/api/statements/{date}", produces = MediaType.APPLICATION_JSON_VALUE)
    public Statement own(@PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date, Authentication merchant) {
        return service.statement(merchant.getName(), date);
    }

    @GetMapping(value = "/api/statements/{date}", produces = "text/csv")
    public ResponseEntity<String> ownCsv(@PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
                                         Authentication merchant) {
        return csv(service.statement(merchant.getName(), date));
    }

    @GetMapping(value = "/api/admin/statements/{merchantId}/{date}", produces = MediaType.APPLICATION_JSON_VALUE)
    public Statement any(@PathVariable String merchantId, @PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return service.statement(known(merchantId), date);
    }

    @GetMapping(value = "/api/admin/statements/{merchantId}/{date}", produces = "text/csv")
    public ResponseEntity<String> anyCsv(@PathVariable String merchantId,
                                         @PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return csv(service.statement(known(merchantId), date));
    }

    private String known(String merchantId) {
        if (!service.merchantExists(merchantId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No merchant " + merchantId);
        }
        return merchantId;
    }

    private static ResponseEntity<String> csv(Statement s) {
        return ResponseEntity.ok()
                .contentType(CSV)
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"statement-" + s.merchantId() + "-" + s.date() + ".csv\"")
                .body(StatementCsv.of(s));
    }
}
