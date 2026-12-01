package org.aibi.datasource;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.PositiveOrZero;

import org.aibi.common.validation.CodePointLength;
import org.aibi.common.validation.TrimmedLength;
import org.aibi.datasource.DatasourceConstraints.IanaTimezone;
import org.aibi.datasource.DatasourceConstraints.SupportedKind;
import org.aibi.datasource.api.DatabaseKind;

/**
 * Request bodies of {@code /api/datasources} (openapi {@code DatasourceCreateRequest}, {@code DatasourceUpdateRequest}).
 * Unknown and read-only fields ({@code id}, {@code ownerId}, {@code createdAt}, {@code privilege}, ...) are ignored
 * by Jackson (PRD §2.8). {@code toString()} never prints the password.
 */
final class DatasourceRequests {

    static final String DEFAULT_TIMEZONE = "UTC";

    private DatasourceRequests() {
    }

    /**
     * @param port                 defaults to the type's port (US-10)
     * @param timezone             defaults to {@code UTC}
     * @param acknowledgeWriteRisk must be {@code true} to save a WRITABLE / UNKNOWN account (US-12)
     */
    record Create(
            @NotNull(message = "请输入名称") @TrimmedLength(max = 64, message = DatasourceConstraints.NAME_MESSAGE) String name,
            @NotNull(message = "请选择类型") @SupportedKind DatabaseKind type,
            @NotNull(message = "请输入主机") @Pattern(regexp = DatasourceConstraints.HOST, message = DatasourceConstraints.HOST_MESSAGE)
            String host,
            @Min(value = 1, message = DatasourceConstraints.PORT_MESSAGE) @Max(value = 65535, message = DatasourceConstraints.PORT_MESSAGE)
            Integer port,
            @NotNull(message = "请输入数据库名")
            @Pattern(regexp = DatasourceConstraints.DB_IDENTIFIER, message = DatasourceConstraints.DB_IDENTIFIER_MESSAGE)
            String database,
            @NotNull(message = "请输入用户名")
            @Pattern(regexp = DatasourceConstraints.DB_IDENTIFIER, message = DatasourceConstraints.DB_IDENTIFIER_MESSAGE)
            String username,
            @NotEmpty(message = "请输入密码") @CodePointLength(max = 256, message = "密码长度不能超过 256") String password,
            @CodePointLength(min = 1, max = 64, message = "时区长度须为 1～64") @IanaTimezone String timezone,
            @CodePointLength(max = 500, message = "描述不能超过 500 个字符") String description,
            Boolean acknowledgeWriteRisk) {

        int effectivePort() {
            return port != null ? port : type.defaultPort();
        }

        String effectiveTimezone() {
            return timezone != null ? timezone : DEFAULT_TIMEZONE;
        }

        @Override
        public String toString() {
            return "DatasourceRequests.Create[name=" + name + ", type=" + type + ", host=" + host + ", port=" + port
                    + ", database=" + database + ", username=" + username + ", password=***, timezone=" + timezone
                    + ", acknowledgeWriteRisk=" + acknowledgeWriteRisk + "]";
        }
    }

    /**
     * PUT replaces everything; {@code port} and {@code timezone} are required so a missing value is never mistaken
     * for a change. {@code password} empty ({@code null} or {@code ""}) keeps the stored one, unless the connection
     * target changed (#73). {@code description} {@code null} clears it.
     */
    record Update(
            @NotNull(message = "请输入名称") @TrimmedLength(max = 64, message = DatasourceConstraints.NAME_MESSAGE) String name,
            @NotNull(message = "请选择类型") @SupportedKind DatabaseKind type,
            @NotNull(message = "请输入主机") @Pattern(regexp = DatasourceConstraints.HOST, message = DatasourceConstraints.HOST_MESSAGE)
            String host,
            @NotNull(message = "请输入端口")
            @Min(value = 1, message = DatasourceConstraints.PORT_MESSAGE) @Max(value = 65535, message = DatasourceConstraints.PORT_MESSAGE)
            Integer port,
            @NotNull(message = "请输入数据库名")
            @Pattern(regexp = DatasourceConstraints.DB_IDENTIFIER, message = DatasourceConstraints.DB_IDENTIFIER_MESSAGE)
            String database,
            @NotNull(message = "请输入用户名")
            @Pattern(regexp = DatasourceConstraints.DB_IDENTIFIER, message = DatasourceConstraints.DB_IDENTIFIER_MESSAGE)
            String username,
            @CodePointLength(max = 256, message = "密码长度不能超过 256") String password,
            @NotNull(message = "请选择时区") @CodePointLength(min = 1, max = 64, message = "时区长度须为 1～64") @IanaTimezone
            String timezone,
            @CodePointLength(max = 500, message = "描述不能超过 500 个字符") String description,
            Boolean acknowledgeWriteRisk,
            @NotNull(message = "缺少版本号") @PositiveOrZero(message = "版本号不能为负数") Long version) {

        @Override
        public String toString() {
            return "DatasourceRequests.Update[name=" + name + ", type=" + type + ", host=" + host + ", port=" + port
                    + ", database=" + database + ", username=" + username + ", password=***, timezone=" + timezone
                    + ", acknowledgeWriteRisk=" + acknowledgeWriteRisk + ", version=" + version + "]";
        }
    }
}
