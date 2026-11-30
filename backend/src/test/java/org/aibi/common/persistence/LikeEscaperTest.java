package org.aibi.common.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class LikeEscaperTest {

    @Test
    void escapesWildcardsAndTheEscapeCharacter() {
        assertThat(LikeEscaper.escape("50%")).isEqualTo("50\\%");
        assertThat(LikeEscaper.escape("a_b")).isEqualTo("a\\_b");
        assertThat(LikeEscaper.escape("C:\\x")).isEqualTo("C:\\\\x");
        assertThat(LikeEscaper.escape("\\%_")).isEqualTo("\\\\\\%\\_");
    }

    @Test
    void leavesOtherTextAlone() {
        assertThat(LikeEscaper.escape("销售 sales [a-z]*")).isEqualTo("销售 sales [a-z]*");
        assertThat(LikeEscaper.escape("")).isEmpty();
    }

    @Test
    void containsWrapsInPercentSigns() {
        assertThat(LikeEscaper.contains("_")).isEqualTo("%\\_%");
    }
}
