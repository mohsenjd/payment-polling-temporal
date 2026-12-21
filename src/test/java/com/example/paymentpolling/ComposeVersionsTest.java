package com.example.paymentpolling;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * The tests run on the Postgres that docker-compose.yml runs (and Dependabot keeps current there): a bump of one
 * without the other fails here, rather than the tests quietly checking a different database version.
 */
class ComposeVersionsTest {

    @Test
    void testsUseComposesPostgres() throws Exception {
        String compose = Files.readString(Path.of("docker-compose.yml"));
        var image = Pattern.compile("(?m)^\\s*image:\\s*(postgres:\\S+)").matcher(compose);
        assertThat(image.find()).as("a postgres image in docker-compose.yml").isTrue();
        assertThat(TestcontainersConfiguration.POSTGRES_IMAGE)
                .as("TestcontainersConfiguration.POSTGRES_IMAGE should match docker-compose.yml").isEqualTo(image.group(1));
    }
}
