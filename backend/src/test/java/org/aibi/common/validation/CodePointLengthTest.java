package org.aibi.common.validation;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Length in code points without stripping (login password, openapi {@code LoginRequest.password}). */
class CodePointLengthTest {

    private static final String EMOJI = "😀";

    record Secret(@CodePointLength(min = 1, max = 64) String value) {
    }

    private static ValidatorFactory factory;
    private static Validator validator;

    @BeforeAll
    static void start() {
        factory = Validation.buildDefaultValidatorFactory();
        validator = factory.getValidator();
    }

    @AfterAll
    static void stop() {
        factory.close();
    }

    @Test
    void countsCodePoints() {
        assertThat(validator.validate(new Secret(EMOJI.repeat(64)))).isEmpty();
        assertThat(validator.validate(new Secret(EMOJI.repeat(65)))).hasSize(1);
        assertThat(validator.validate(new Secret("a".repeat(64)))).isEmpty();
        assertThat(validator.validate(new Secret("a".repeat(65)))).hasSize(1);
    }

    @Test
    void doesNotStripAndLeavesNullToNotNull() {
        assertThat(validator.validate(new Secret(" "))).isEmpty();
        assertThat(validator.validate(new Secret(""))).hasSize(1);
        assertThat(validator.validate(new Secret(null))).isEmpty();
    }
}
