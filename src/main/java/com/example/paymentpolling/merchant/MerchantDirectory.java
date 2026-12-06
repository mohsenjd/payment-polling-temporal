package com.example.paymentpolling.merchant;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Finds the merchant an API key belongs to. Keys are looked up by their hash; the table never holds a key. */
@Component
public class MerchantDirectory {

    private final JdbcClient jdbc;

    public MerchantDirectory(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<String> merchantForApiKey(String apiKey) {
        if (apiKey == null || apiKey.isBlank() || apiKey.length() > 512) {
            return Optional.empty();
        }
        return jdbc.sql("select id from merchants where api_key_hash = ?").param(hash(apiKey)).query(String.class).optional();
    }

    static String hash(String apiKey) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(apiKey.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
