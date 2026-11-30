package org.aibi.common.web;

/**
 * One allowed {@code sort} field of a list endpoint: the API name ({@code x-sort-fields} in openapi.yaml)
 * and the column it sorts by. Implement it with an enum per resource and name the enum in
 * {@link SortWhitelist} (架构 §2.5.5):
 *
 * <pre>{@code
 * enum UserSort implements SortField {
 *     USERNAME("username", "username"), DISPLAY_NAME("displayName", "display_name"), ...;
 * }
 * }</pre>
 *
 * <p>The column goes into {@code ORDER BY} verbatim, so it must be a constant, never request input.
 */
public interface SortField {

    String apiName();

    String column();
}
