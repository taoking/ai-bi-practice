package org.aibi.datasource;

import jakarta.validation.Valid;

import org.aibi.common.security.AdminOnly;
import org.aibi.datasource.test.ConnectionTestResult;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** {@code /api/datasources/**}. Create, update and delete arrive with #34. */
@RestController
public class DatasourceController {

    private final ConnectionTestService connectionTests;

    DatasourceController(ConnectionTestService connectionTests) {
        this.connectionTests = connectionTests;
    }

    /**
     * POST /api/datasources/connection-test (openapi {@code testDatasourceConnection}, US-11, US-12): always
     * 200 with the result in the body; 400 only for invalid parameters.
     */
    @AdminOnly
    @PostMapping("/api/datasources/connection-test")
    ConnectionTestResult testConnection(@Valid @RequestBody ConnectionTestRequest request) {
        return connectionTests.test(request);
    }
}
