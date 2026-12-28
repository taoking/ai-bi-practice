package org.aibi.common.security;

import java.util.List;

/**
 * openapi {@code ResourceVisibilitySettings}, for charts and dashboards.
 *
 * @param users   by username ignoring case; also present for {@code ALL_USERS}, without effect then
 * @param version the version of the chart or dashboard itself
 */
public record ResourceVisibilitySettings(ResourceVisibility visibility, List<VisibilityUser> users, long version) {
}
