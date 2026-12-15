package com.example.paymentpolling.settlement;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class StatementCsvTest {

    @Test
    void quotesAndDefusesMerchantText() {
        assertThat(StatementCsv.field("order-7")).isEqualTo("order-7");
        assertThat(StatementCsv.field(null)).isEmpty();
        assertThat(StatementCsv.field("a,b")).isEqualTo("\"a,b\"");
        assertThat(StatementCsv.field("say \"hi\"")).isEqualTo("\"say \"\"hi\"\"\"");
        assertThat(StatementCsv.field("=HYPERLINK(\"x\")")).isEqualTo("\"'=HYPERLINK(\"\"x\"\")\"");
        assertThat(StatementCsv.field("+1")).isEqualTo("'+1");
        assertThat(StatementCsv.field("-1")).isEqualTo("'-1");
        assertThat(StatementCsv.field("@x")).isEqualTo("'@x");
    }
}
