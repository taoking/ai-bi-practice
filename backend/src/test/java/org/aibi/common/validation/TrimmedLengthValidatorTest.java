package org.aibi.common.validation;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Set;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** PRD §2.8 name length: 1-64 characters (code points) after stripping. */
class TrimmedLengthValidatorTest {

    private static final String EMOJI = "😀";

    record Named(@TrimmedLength(max = 64) String name) {
    }

    private static jakarta.validation.ValidatorFactory factory;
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

    @ParameterizedTest
    @ValueSource(strings = {"a", "  a  ", "张三", "x"})
    void accepts(String name) {
        assertThat(validator.validate(new Named(name))).isEmpty();
    }

    @Test
    void nullIsLeftToNotNull() {
        assertThat(validator.validate(new Named(null))).isEmpty();
    }

    @Test
    void sixtyFourCharactersAfterStrippingPass() {
        assertThat(validator.validate(new Named("  " + "a".repeat(64) + "\t"))).isEmpty();
        assertThat(validator.validate(new Named("a".repeat(65)))).hasSize(1);
    }

    /** {@code @Size} would count 128 UTF-16 units here and reject it. */
    @Test
    void emojiCountsAsOneCharacter() {
        assertThat(validator.validate(new Named(EMOJI.repeat(64)))).isEmpty();
        assertThat(validator.validate(new Named(EMOJI.repeat(65)))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", "\t\n", "　"})
    void blankIsTooShort(String name) {
        Set<ConstraintViolation<Named>> violations = validator.validate(new Named(name));

        assertThat(violations).singleElement().satisfies(v -> assertThat(v.getMessage()).contains("1", "64"));
    }

    @Test
    void nulCharacterIsRejected() {
        Set<ConstraintViolation<Named>> violations = validator.validate(new Named("a\u0000b"));

        assertThat(violations).singleElement()
                .satisfies(v -> assertThat(v.getMessage()).isEqualTo(TrimmedLengthValidator.NUL_MESSAGE));
    }
}
