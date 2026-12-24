package org.aibi.datasource.access;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.Set;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.Role;
import org.aibi.datasource.api.UsableDatasources;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/** The rule of 架构 §2.14.1 by role; the queries behind an EDITOR are tested in {@link DatasourceAccessIT}. */
@ExtendWith(OutputCaptureExtension.class)
class StoredDatasourceAccessTest {

    private static final long USER = 7;
    private static final long GRANTED = 11;
    private static final long OTHER = 12;

    private final DatasourceGrantQueries queries = mock(DatasourceGrantQueries.class);
    private final StoredDatasourceAccess access = new StoredDatasourceAccess(queries);

    @Test
    void adminMayUseEverythingWithoutAQuery() {
        CurrentUser admin = new CurrentUser(USER, Role.ADMIN);

        assertThat(access.canUse(admin, OTHER)).isTrue();
        assertThatCode(() -> access.requireUsable(admin, OTHER)).doesNotThrowAnyException();
        assertThat(access.usable(admin)).isEqualTo(new UsableDatasources.All());
        verifyNoInteractions(queries);
    }

    @Test
    void viewerMayUseNothingWithoutAQuery() {
        CurrentUser viewer = new CurrentUser(USER, Role.VIEWER);

        assertThat(access.canUse(viewer, GRANTED)).isFalse();
        assertThat(access.usable(viewer)).isEqualTo(new UsableDatasources.Only(Set.of()));
        verifyNoInteractions(queries);
    }

    @Test
    void editorMayUseWhatTheQueriesSay() {
        CurrentUser editor = new CurrentUser(USER, Role.EDITOR);
        when(queries.isOpenOrGranted(GRANTED, USER)).thenReturn(true);
        when(queries.findOpenOrGranted(USER)).thenReturn(Set.of(GRANTED));

        assertThat(access.canUse(editor, GRANTED)).isTrue();
        assertThat(access.canUse(editor, OTHER)).isFalse();
        assertThat(access.usable(editor)).isEqualTo(new UsableDatasources.Only(Set.of(GRANTED)));
    }

    /** "Nothing" must not look like "no restriction". */
    @Test
    void editorWithoutAnyIsNotUnrestricted() {
        when(queries.findOpenOrGranted(USER)).thenReturn(Set.of());

        assertThat(access.usable(new CurrentUser(USER, Role.EDITOR))).isEqualTo(new UsableDatasources.Only(Set.of()))
                .isNotEqualTo(new UsableDatasources.All());
    }

    @ParameterizedTest
    @EnumSource(value = Role.class, names = {"EDITOR", "VIEWER"})
    void refusalIs403WithTheFixedMessageAndLogged(Role role, CapturedOutput output) {
        ApiException e = catchThrowableOfType(ApiException.class,
                () -> access.requireUsable(new CurrentUser(USER, role), OTHER));

        assertThat(e.code()).isEqualTo(ErrorCode.DATASOURCE_NOT_GRANTED);
        assertThat(e.getMessage()).isEqualTo("你没有这个数据源的使用授权，请联系管理员");
        assertThat(e.details()).isNull();
        assertThat(output.getAll()).containsOnlyOnce("datasource.access_denied datasourceId=12 entry=-");
    }
}
