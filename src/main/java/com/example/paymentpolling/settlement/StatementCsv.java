package com.example.paymentpolling.settlement;

import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * A statement as CSV, one row per settled line, for a finance team's spreadsheet. Signed amounts (refunds and
 * chargebacks negative), so a column sum per currency is the statement's net.
 */
final class StatementCsv {

    static final String HEADER = "type,settled_at,reference,payment_id,refund_id,idempotency_key,amount,currency";

    private StatementCsv() {
    }

    static String of(Statement s) {
        return Stream.concat(Stream.of(HEADER), s.items().stream().map(i -> String.join(",",
                        i.type(), i.settledAt().toString(), field(i.reference()), str(i.paymentId()), str(i.refundId()),
                        field(i.idempotencyKey()),
                        ("PAYMENT".equals(i.type()) ? i.amount() : i.amount().negate()).toPlainString(), i.currency())))
                .collect(Collectors.joining("\r\n", "", "\r\n"));
    }

    private static String str(Object o) {
        return o == null ? "" : o.toString();
    }

    /**
     * RFC 4180 quoting; and a value a spreadsheet would run as a formula (=, +, -, @ first) gets a leading quote,
     * since the idempotency key is the merchant's own text.
     */
    static String field(String v) {
        if (v == null) {
            return "";
        }
        if (!v.isEmpty() && "=+-@\t\r".indexOf(v.charAt(0)) >= 0) {
            v = "'" + v;
        }
        boolean quote = v.indexOf('"') >= 0 || v.indexOf(',') >= 0 || v.indexOf('\n') >= 0 || v.indexOf('\r') >= 0;
        return quote ? "\"" + v.replace("\"", "\"\"") + "\"" : v;
    }
}
