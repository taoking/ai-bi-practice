package org.aibi.dataset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.error.NotFoundDetails;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.Role;
import org.aibi.datasource.api.DatasourceAccess;
import org.aibi.datasource.api.UsableDatasources;
import org.junit.jupiter.api.Test;

/** Which queries {@link StoredDatasetDirectory} makes (US-95); the results are in {@link DatasetAccessIT}. */
class StoredDatasetDirectoryTest {

    private static final CurrentUser EDITOR = new CurrentUser(20L, Role.EDITOR);

    private final DatasetQueries queries = mock(DatasetQueries.class);
    private final DatasourceAccess access = mock(DatasourceAccess.class);
    private final StoredDatasetDirectory directory = new StoredDatasetDirectory(queries, access);

    /** Not one per dataset. */
    @Test
    void findUsableAsksOnceForAllDatasets() {
        UsableDatasources usable = new UsableDatasources.Only(Set.of(10L));
        when(access.usable(EDITOR)).thenReturn(usable);
        when(queries.findUsable(List.of(1L, 2L, 3L), usable)).thenReturn(Set.of(1L, 3L));

        assertThat(directory.findUsable(EDITOR, List.of(1L, 2L, 3L))).containsExactlyInAnyOrder(1L, 3L);

        verify(access).usable(EDITOR);
        verify(queries).findUsable(List.of(1L, 2L, 3L), usable);
        verifyNoMoreInteractions(access, queries);
    }

    @Test
    void findUsableOfNothingNeedsNoQuery() {
        assertThat(directory.findUsable(EDITOR, List.of())).isEmpty();
        verifyNoInteractions(access, queries);
    }

    @Test
    void requireUsableOfAMissingDatasetIs404WithoutAskingForTheGrant() {
        when(queries.findDatasourceId(1L)).thenReturn(Optional.empty());

        ApiException e = catchThrowableOfType(ApiException.class, () -> directory.requireUsable(EDITOR, 1L));

        assertThat(e.code()).isEqualTo(ErrorCode.NOT_FOUND);
        assertThat(e.details()).isEqualTo(new NotFoundDetails(NotFoundDetails.ResourceType.DATASET));
        verifyNoInteractions(access);
    }
}
