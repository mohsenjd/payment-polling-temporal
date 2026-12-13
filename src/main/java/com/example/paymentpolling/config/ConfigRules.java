package com.example.paymentpolling.config;

import java.time.Duration;

/**
 * Checks for settings that can't work, called from the properties records' constructors: a bad value stops the app
 * at startup, with the setting, its value and the rule in the message, instead of failing quietly later (e.g.
 * Temporal rejecting every notification's retry policy).
 */
final class ConfigRules {

    private ConfigRules() {
    }

    /** As in application.yml: 2s, 10m, 1h30m, 0.2s. */
    static String fmt(Duration d) {
        return d.toString().substring(2).toLowerCase();
    }

    static void required(String name, Object value) {
        if (value == null) {
            throw new IllegalArgumentException(name + " must be set");
        }
    }

    static void positive(String name, Duration value) {
        required(name, value);
        if (value.isNegative() || value.isZero()) {
            throw new IllegalArgumentException(name + " (" + fmt(value) + ") must be greater than 0");
        }
    }

    static void notNegative(String name, Duration value) {
        required(name, value);
        if (value.isNegative()) {
            throw new IllegalArgumentException(name + " (" + fmt(value) + ") must not be negative");
        }
    }

    static void atLeast(String name, long value, long min) {
        if (value < min) {
            throw new IllegalArgumentException(name + " (" + value + ") must be at least " + min);
        }
    }

    static void between(String name, long value, long min, long max) {
        if (value < min || value > max) {
            throw new IllegalArgumentException(name + " (" + value + ") must be between " + min + " and " + max);
        }
    }

    static void atLeast(String name, double value, double min, String why) {
        if (!(value >= min)) { // also NaN
            throw new IllegalArgumentException(name + " (" + value + ") must be at least " + min + ": " + why);
        }
    }

    static void positive(String name, double value) {
        if (!(value > 0)) {
            throw new IllegalArgumentException(name + " (" + value + ") must be greater than 0");
        }
    }

    /** {@code value} must not be below {@code min}, another setting (or a fixed value) named {@code minName}. */
    static void notBelow(String name, Duration value, String minName, Duration min, String why) {
        if (value.compareTo(min) < 0) {
            throw new IllegalArgumentException(name + " (" + fmt(value) + ") must not be below " + minName + " (" + fmt(min) + "): " + why);
        }
    }

    /** {@code value} must be longer than {@code min}. */
    static void longerThan(String name, Duration value, String minName, Duration min, String why) {
        if (value.compareTo(min) <= 0) {
            throw new IllegalArgumentException(name + " (" + fmt(value) + ") must be longer than " + minName + " (" + fmt(min) + "): " + why);
        }
    }
}
