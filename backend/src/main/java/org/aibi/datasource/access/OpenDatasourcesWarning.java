package org.aibi.datasource.access;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.stereotype.Component;

/**
 * One warning per start while datasources are open to every EDITOR (架构 §2.14.6), as all of them are after the upgrade
 * to v1.4. Runs like {@code user.AdminBootstrap}: after the migrations, before the web server listens.
 */
@Component
class OpenDatasourcesWarning implements SmartInitializingSingleton {

    private static final Logger log = LoggerFactory.getLogger(OpenDatasourcesWarning.class);

    private final DatasourceGrantQueries queries;

    OpenDatasourcesWarning(DatasourceGrantQueries queries) {
        this.queries = queries;
    }

    @Override
    public void afterSingletonsInstantiated() {
        long count = queries.countOpenToAllEditors();
        if (count > 0) {
            log.warn("datasource.open_to_all_editors count={}", count);
        }
    }
}
