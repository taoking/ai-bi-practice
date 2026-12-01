package org.aibi.datasource.connect;

import java.util.Optional;

/**
 * Looks up the stored connection settings of a datasource, with the decrypted password.
 *
 * <p>Used by {@code DatasourcePoolRegistry.borrow} and by the connection test when the form leaves the
 * password empty for an existing datasource (US-11). The datasource table arrives with #34, which
 * implements this interface and removes {@link NoStoredDatasources}. A password that cannot be decrypted
 * is the implementation's to report (500 {@code CREDENTIAL_DECRYPT_FAILED}, US-13).
 */
public interface ConnectionSpecLookup {

    /** Empty when no datasource has this ID. */
    Optional<ConnectionSpec> find(long datasourceId);
}
