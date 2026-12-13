package com.example.paymentpolling.settlement;

import com.example.paymentpolling.audit.Actor;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/** Ops endpoints for the daily settlement reconciliation (HTTP Basic, ops account). Dates are UTC days. */
@RestController
@RequestMapping("/api/admin/settlements")
public class SettlementController {

    private static final Set<String> STATUSES = Set.of("OPEN", "RESOLVED", "CLEARED");

    private final SettlementService service;

    public SettlementController(SettlementService service) {
        this.service = service;
    }

    /** The latest days, newest first, with each run's counts. */
    @GetMapping
    public List<SettlementStore.Run> recent(@RequestParam(defaultValue = "30") int limit) {
        if (limit < 1 || limit > 366) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "limit must be between 1 and 366");
        }
        return service.recent(limit);
    }

    /** One day: its run, what moved (per line type and currency), and its discrepancies by kind and status. */
    @GetMapping("/{date}")
    public SettlementService.DayView day(@PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return service.day(date);
    }

    /** 202: the day's run started (again; today reconciles the report so far). 409 if one is already running. */
    @PostMapping("/{date}/run")
    public ResponseEntity<Map<String, String>> run(@PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        if (!service.start(date)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Settlement " + date + " is already being reconciled");
        }
        return ResponseEntity.accepted().body(Map.of("date", date.toString(), "workflowId", "settlement-" + date));
    }

    /** Newest first, up to 200; filter by status (OPEN, RESOLVED, CLEARED), date and kind. */
    @GetMapping("/discrepancies")
    public List<Discrepancy> discrepancies(@RequestParam(required = false) String status,
                                           @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
                                           @RequestParam(required = false) DiscrepancyKind kind,
                                           @RequestParam(defaultValue = "100") int limit) {
        if (status != null && !STATUSES.contains(status)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "status must be OPEN, RESOLVED or CLEARED");
        }
        if (limit < 1 || limit > 200) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "limit must be between 1 and 200");
        }
        return service.discrepancies(status, date, kind, limit);
    }

    public record ResolveRequest(String note) {
    }

    /** 200 with the discrepancy, now RESOLVED; 400 without a note; 409 if it isn't open. */
    @PostMapping("/discrepancies/{id}/resolve")
    public Discrepancy resolve(@PathVariable UUID id, @RequestBody(required = false) ResolveRequest body, Authentication user) {
        return service.resolve(id, body == null ? null : body.note(), Actor.of(user));
    }
}
