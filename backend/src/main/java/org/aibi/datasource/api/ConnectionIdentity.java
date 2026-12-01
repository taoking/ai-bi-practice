package org.aibi.datasource.api;

/**
 * Where a datasource points, without the password. Used to strip these values out of driver messages
 * ({@code datasource.session.ConnectionErrors#sanitize}).
 */
public record ConnectionIdentity(String host, int port, String database, String username) {
}
