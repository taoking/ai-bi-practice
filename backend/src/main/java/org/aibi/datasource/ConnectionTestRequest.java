package org.aibi.datasource;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

import org.aibi.datasource.api.DatabaseKind;

/**
 * Body of {@code POST /api/datasources/connection-test} (openapi {@code ConnectionTestRequest}).
 *
 * @param datasourceId set when editing an existing datasource; an empty password then means "the stored one"
 * @param port         defaults to the type's port (US-10)
 * @param timezone     IANA name, defaults to {@code UTC}
 */
record ConnectionTestRequest(
        @Positive(message = "必须是正整数") Long datasourceId,
        @NotNull DatabaseKind type,
        @NotBlank @Pattern(regexp = "^[A-Za-z0-9.-]{1,253}$", message = "只能是主机名或 IPv4，只允许字母、数字、.、-") String host,
        @Min(value = 1, message = "端口必须在 1～65535 之间") @Max(value = 65535, message = "端口必须在 1～65535 之间") Integer port,
        @NotBlank @Pattern(regexp = DB_IDENTIFIER, message = DB_IDENTIFIER_MESSAGE) String database,
        @NotBlank @Pattern(regexp = DB_IDENTIFIER, message = DB_IDENTIFIER_MESSAGE) String username,
        @Size(max = 256, message = "长度不能超过 256") String password,
        @Size(min = 1, max = 64, message = "长度必须在 1～64 之间") String timezone) {

    static final String DB_IDENTIFIER = "^[A-Za-z0-9_$-]{1,64}$";
    static final String DB_IDENTIFIER_MESSAGE = "只允许字母、数字、_、-、$，长度 1～64";

    @Override
    public String toString() {
        return "ConnectionTestRequest[datasourceId=" + datasourceId + ", type=" + type + ", host=" + host + ", port="
                + port + ", database=" + database + ", username=" + username + ", password=***, timezone=" + timezone + "]";
    }
}
