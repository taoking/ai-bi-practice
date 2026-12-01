package org.aibi.datasource.connect;

import java.util.Optional;

/**
 * Looks up where a saved datasource points, without decrypting its password (架构 §2.7.6: compare first, decrypt
 * later). Callers that need the password go through {@link StoredPasswords}: {@code specOf} for the stored target
 * itself (pools), {@code resolvePassword} for a target taken from a request (connection test, update).
 *
 * <p>Implemented by {@code datasource.StoredDatasources} on the {@code datasource} table.
 */
public interface ConnectionSpecLookup {

    /** Empty when no datasource has this ID. */
    Optional<StoredTarget> find(long datasourceId);
}
