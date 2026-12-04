package org.aibi.datasource.metadata;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/** Registers the sync settings so they are validated at startup (架构 §2.11, §4.1). */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(MetadataSyncProperties.class)
class MetadataConfig {
}
