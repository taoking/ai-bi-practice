package org.aibi.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.aibi.datasource.pool.DatasourcePoolRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.test.context.TestContext;
import org.springframework.test.context.TestContextManager;

class DatasourcePoolCleanupTest {

    private final TestContext testContext = mock(TestContext.class);

    /** Without the registration nothing fails until the sample database runs out of connections. */
    @Test
    void isRegisteredForEverySpringTest() {
        assertThat(new TestContextManager(DatasourcePoolCleanupTest.class).getTestExecutionListeners())
                .hasAtLeastOneElementOfType(DatasourcePoolCleanup.class);
    }

    @Test
    void closesThePoolsAfterTheClass() {
        DatasourcePoolRegistry pools = mock(DatasourcePoolRegistry.class);
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBean(DatasourcePoolRegistry.class, () -> pools, definition -> definition.setDestroyMethodName(""));
            context.refresh();
            when(testContext.hasApplicationContext()).thenReturn(true);
            when(testContext.getApplicationContext()).thenReturn(context);

            new DatasourcePoolCleanup().afterTestClass(testContext);

            verify(pools).destroy();
        }
    }

    @Test
    void doesNotStartAContextThatIsNotThere() {
        new DatasourcePoolCleanup().afterTestClass(testContext);

        verify(testContext, never()).getApplicationContext();
    }
}
