package org.aibi.report;

import org.aibi.export.ExcelReader;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Registers the report settings so they are validated at startup (架构 §2.11, §2.15.1, §4.1), and the reader of uploads. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ReportProperties.class)
class ReportConfig {

    /** Keeps nothing between two files. */
    @Bean
    ExcelReader excelReader() {
        return new ExcelReader();
    }
}
