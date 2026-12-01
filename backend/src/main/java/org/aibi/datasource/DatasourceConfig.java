package org.aibi.datasource;

import org.aibi.datasource.connect.DatasourceProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/** Registers the datasource settings so they are validated at startup (架构 §2.11, §4.1). */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(DatasourceProperties.class)
class DatasourceConfig {
}
