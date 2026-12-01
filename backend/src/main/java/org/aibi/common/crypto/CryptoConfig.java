package org.aibi.common.crypto;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AbstractDependsOnBeanFactoryPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Builds the {@link CredentialCipher} from {@code BI_ENCRYPTION_KEY} at startup (PRD US-13, 架构 §2.9, §4.1).
 *
 * <p>A missing or malformed key stops the application with a message naming the variable, never the value. The
 * key is read as a plain string on purpose: a {@code @Validated @ConfigurationProperties} record would print the
 * rejected value in Boot's failure report.
 */
@Configuration(proxyBeanMethods = false)
public class CryptoConfig {

    private static final Logger log = LoggerFactory.getLogger(CryptoConfig.class);

    /** Configuration is checked before the metadata database is touched (架构 §2.11), like {@code BI_DB_*}. */
    @Bean
    static AbstractDependsOnBeanFactoryPostProcessor dataSourceDependsOnCredentialCipher() {
        return new AbstractDependsOnBeanFactoryPostProcessor(DataSource.class, CredentialCipher.class) {
        };
    }

    @Bean
    CredentialCipher credentialCipher(@Value("${bi.security.encryption-key:}") String encryptionKey) {
        try {
            return CredentialCipher.fromBase64Key(encryptionKey);
        } catch (CredentialCipher.InvalidEncryptionKeyException e) {
            log.error(e.getMessage());
            throw e;
        }
    }
}
