package org.aibi.datasource.connect;

import java.time.Duration;
import java.util.List;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Settings of datasource connections (架构 §4.1). application.yml maps the {@code BI_*} variables; an
 * out-of-range value stops the application at startup with a message naming the variable.
 *
 * @param connectionTestTimeoutSeconds {@code BI_CONNECTION_TEST_TIMEOUT_SECONDS}: connect timeout of a
 *                                     connection test and statement timeout of its checks (US-11)
 * @param forbiddenHosts               {@code BI_METADB_SERVICE_HOSTS}: host names of the metadata database
 *                                     (ADR-006 §2 rule 4)
 * @param pool                         per-datasource pool (US-14)
 */
@Validated
@ConfigurationProperties("bi.datasource")
public record DatasourceProperties(
        @DefaultValue("10")
        @Min(value = 1, message = "BI_CONNECTION_TEST_TIMEOUT_SECONDS 必须在 1～300 之间")
        @Max(value = 300, message = "BI_CONNECTION_TEST_TIMEOUT_SECONDS 必须在 1～300 之间")
        int connectionTestTimeoutSeconds,
        @DefaultValue("metadb") List<String> forbiddenHosts,
        @DefaultValue @NotNull @Valid Pool pool) {

    public DatasourceProperties {
        forbiddenHosts = forbiddenHosts == null ? List.of()
                : forbiddenHosts.stream().map(String::trim).filter(h -> !h.isEmpty()).toList();
    }

    public Duration connectionTestTimeout() {
        return Duration.ofSeconds(connectionTestTimeoutSeconds);
    }

    /**
     * @param maxSize             {@code BI_POOL_MAX_SIZE}
     * @param connectionTimeoutMs {@code BI_POOL_CONNECTION_TIMEOUT_MS}: longest wait for a free connection;
     *                            beyond it the request fails with 503 {@code QUERY_BUSY}. Hikari's minimum is 250
     * @param idleTimeoutMs       {@code BI_POOL_IDLE_TIMEOUT_MS}: idle connections are closed after this.
     *                            Hikari's minimum is 10000
     */
    public record Pool(
            @DefaultValue("5")
            @Min(value = 1, message = "BI_POOL_MAX_SIZE 必须在 1～100 之间")
            @Max(value = 100, message = "BI_POOL_MAX_SIZE 必须在 1～100 之间")
            int maxSize,
            @DefaultValue("5000")
            @Min(value = 250, message = "BI_POOL_CONNECTION_TIMEOUT_MS 不能小于 250")
            @Max(value = 600000, message = "BI_POOL_CONNECTION_TIMEOUT_MS 不能大于 600000")
            long connectionTimeoutMs,
            @DefaultValue("600000")
            @Min(value = 10000, message = "BI_POOL_IDLE_TIMEOUT_MS 不能小于 10000")
            long idleTimeoutMs) {
    }
}
