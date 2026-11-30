package org.aibi.common.config;

import jakarta.validation.constraints.NotBlank;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Required connection settings of the metadata database (架构 §4.1).
 *
 * <p>application.yml maps {@code BI_DB_*} to {@code spring.datasource.*} with an empty default, so a
 * missing variable binds as "" and fails {@code @NotBlank}. Without the default Spring would keep the
 * unresolved {@code ${BI_DB_URL}} text as the value and fail later with a misleading connection error.
 * Each message names the environment variable to set.
 */
@Validated
@ConfigurationProperties("spring.datasource")
public record MetadbProperties(
        @NotBlank(message = "必须设置环境变量 BI_DB_URL（元数据库 JDBC URL）") String url,
        @NotBlank(message = "必须设置环境变量 BI_DB_USERNAME（元数据库应用账号）") String username,
        @NotBlank(message = "必须设置环境变量 BI_DB_PASSWORD（元数据库应用账号的密码）") String password) {

    @Override
    public String toString() {
        return "MetadbProperties[url=" + url + ", username=" + username + ", password=***]";
    }
}
