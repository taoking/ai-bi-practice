package org.aibi.support;

import org.aibi.datasource.pool.DatasourcePoolRegistry;
import org.springframework.test.context.TestContext;
import org.springframework.test.context.TestExecutionListener;

/**
 * Closes the datasource pools of a test class when the class is done (#508).
 *
 * <p>Spring keeps the application contexts of all test classes until the JVM exits, and a pool keeps idle connections
 * for {@code BI_POOL_IDLE_TIMEOUT_MS} (10 minutes). Without this, the pools of finished classes add up on the one
 * {@link SamplePg} until its {@code max_connections} is reached. A class that shares the context just gets new pools:
 * the registry builds them on the next borrow.
 *
 * <p>Registered for all Spring tests in {@code META-INF/spring.factories}. Tests that build a
 * {@link DatasourcePoolRegistry} themselves have to close it themselves.
 */
public class DatasourcePoolCleanup implements TestExecutionListener {

    @Override
    public void afterTestClass(TestContext testContext) {
        // False when the context failed to start; asking for it would start it again.
        if (testContext.hasApplicationContext()) {
            testContext.getApplicationContext().getBeanProvider(DatasourcePoolRegistry.class)
                    .ifAvailable(DatasourcePoolRegistry::destroy);
        }
    }
}
