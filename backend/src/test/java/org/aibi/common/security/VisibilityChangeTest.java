package org.aibi.common.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Arrays;
import java.util.List;
import java.util.TreeSet;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

/** 按人可见范围设计 §2.4.2: what an EDITOR needs grants for, and the difference of the lists (§3.3 step 4). */
class VisibilityChangeTest {

    private static final List<Long> NOBODY = List.of();

    static Stream<Arguments> expanding() {
        return Stream.of(
                Arguments.of("specific to all", specific(1, 2), all(1, 2)),
                Arguments.of("specific to all, list emptied", specific(1, 2), all()),
                Arguments.of("empty list to all", specific(), all()),
                Arguments.of("user added", specific(1), specific(1, 2)),
                Arguments.of("first user added", specific(), specific(1)),
                Arguments.of("user replaced, same count", specific(1, 2), specific(1, 3)),
                Arguments.of("more removed than added", specific(1, 2, 3), specific(4)),
                Arguments.of("published for all", unpublished(), all()),
                Arguments.of("published for users", unpublished(), specific(1)),
                Arguments.of("published for the users already listed", unpublished(1), specific(1)),
                Arguments.of("published for fewer than listed", unpublished(1, 2), specific(1)),
                Arguments.of("published for an empty list", unpublished(), specific()));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("expanding")
    void expands(String name, VisibilityScope before, VisibilityScope after) {
        assertThat(VisibilityChange.between(before, after).expands()).isTrue();
    }

    static Stream<Arguments> notExpanding() {
        return Stream.of(
                Arguments.of("all to specific", all(1), specific(1)),
                Arguments.of("all to specific, users added", all(1), specific(1, 2)),
                Arguments.of("all to an empty list", all(), specific()),
                Arguments.of("user removed", specific(1, 2), specific(1)),
                Arguments.of("all users removed", specific(1, 2), specific()),
                Arguments.of("unpublished from all", all(), unpublished()),
                Arguments.of("unpublished from specific", specific(1), unpublished(1)),
                Arguments.of("unpublished, users added", specific(1), unpublished(1, 2)),
                Arguments.of("unchanged all", all(1), all(1)),
                Arguments.of("unchanged specific", specific(1, 2), specific(2, 1)),
                Arguments.of("unchanged empty list", specific(), specific()),
                Arguments.of("unchanged unpublished", unpublished(1), unpublished(1)),
                Arguments.of("users added to a list not in use, all", all(1), all(1, 2)),
                Arguments.of("users added to a list not in use, unpublished", unpublished(1), unpublished(1, 2)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("notExpanding")
    void doesNotExpand(String name, VisibilityScope before, VisibilityScope after) {
        assertThat(VisibilityChange.between(before, after).expands()).isFalse();
    }

    @Test
    void differencesAreAscendingAndLeaveOutWhoStays() {
        VisibilityChange change = VisibilityChange.between(specific(900, 5, 300, 7), specific(7, 1000, 2, 300, 40));

        assertThat(change.addedUserIds()).containsExactly(2L, 40L, 1000L);
        assertThat(change.removedUserIds()).containsExactly(5L, 900L);
    }

    /** The rows of the list are saved in every mode, so the difference does not depend on whether the list counts. */
    @Test
    void differencesIncludeListsNotInUse() {
        VisibilityChange change = VisibilityChange.between(all(1, 2), unpublished(2, 3));

        assertThat(change.addedUserIds()).containsExactly(3L);
        assertThat(change.removedUserIds()).containsExactly(1L);
        assertThat(change.expands()).isFalse();
    }

    @Test
    void nothingChanged() {
        VisibilityChange change = VisibilityChange.between(specific(1, 2), specific(1, 2));

        assertThat(change.addedUserIds()).isEmpty();
        assertThat(change.removedUserIds()).isEmpty();
    }

    /** A missing audience would count as one that does not expand (review of PR #651). */
    @Test
    void anAudienceIsRequired() {
        assertThatThrownBy(() -> new VisibilityScope(null, new TreeSet<>())).isInstanceOf(NullPointerException.class)
                .hasMessage("audience");
    }

    /** The grant check comes before the 400 for duplicates (§4.2.1), so they do get here. */
    @Test
    void duplicatesInTheRequestCountOnce() {
        VisibilityChange change = VisibilityChange.between(specific(1), specific(1, 1, 2, 2));

        assertThat(change.addedUserIds()).containsExactly(2L);
        assertThat(VisibilityChange.between(specific(1), specific(1, 1)).expands()).isFalse();
    }

    @Test
    void resultsCannotBeModified() {
        VisibilityChange change = VisibilityChange.between(specific(1), specific(2));

        assertThatThrownBy(() -> change.addedUserIds().add(9L)).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> change.removedUserIds().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> specific(1).userIds().add(9L)).isInstanceOf(UnsupportedOperationException.class);
    }

    @ParameterizedTest
    @EnumSource(ResourceVisibility.class)
    void chartAndDashboardValuesKeepTheirMeaning(ResourceVisibility visibility) {
        assertThat(VisibilityScope.of(visibility, NOBODY).audience().name()).isEqualTo(visibility.name());
        assertThat(VisibilityScope.of(visibility, List.of(3L, 1L)).userIds()).containsExactly(1L, 3L);
    }

    private static VisibilityScope all(long... ids) {
        return VisibilityScope.allUsers(list(ids));
    }

    private static VisibilityScope specific(long... ids) {
        return VisibilityScope.specificUsers(list(ids));
    }

    private static VisibilityScope unpublished(long... ids) {
        return VisibilityScope.unpublished(list(ids));
    }

    private static List<Long> list(long... ids) {
        return Arrays.stream(ids).boxed().toList();
    }
}
