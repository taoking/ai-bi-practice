package org.aibi.user;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code BI_ADMIN_USERNAME} / {@code BI_ADMIN_PASSWORD} (架构 §4.1). Only read when {@code app_user} is
 * empty, so not validated at binding time: {@link AdminBootstrap} checks them when it needs them.
 */
@ConfigurationProperties("bi.bootstrap")
record AdminBootstrapProperties(String adminUsername, String adminPassword) {

    @Override
    public String toString() {
        return "AdminBootstrapProperties[adminUsername=" + adminUsername + ", adminPassword=***]";
    }
}
