package org.hydrogen.domain.audit;

import java.util.Objects;

/**
 * One request for student data, as {@code dbo.access_log_entries} stores it.
 *
 * @param userId who asked (the effective user when impersonating), or null when nobody was signed in or the sign-in
 *     is not known yet
 * @param districtSlug the district whose database the row is written to
 * @param action what was done, such as {@code students.profile.view}; at most 100 characters
 * @param path the request path, without the query string, which can carry student data
 * @param httpStatus the status the request ended with, or null when it is not known
 * @param impersonatedByUserId the real administrator's user id when the request ran under active impersonation, or
 *     null for normal requests
 */
public record AccessLogEntry(
        Long userId,
        String districtSlug,
        String action,
        String path,
        Integer httpStatus,
        Long impersonatedByUserId) {

    public static final int MAX_ACTION_LENGTH = 100;
    public static final int MAX_DISTRICT_SLUG_LENGTH = 63;

    public AccessLogEntry(Long userId, String districtSlug, String action, String path, Integer httpStatus) {
        this(userId, districtSlug, action, path, httpStatus, null);
    }

    public AccessLogEntry {
        Objects.requireNonNull(districtSlug, "districtSlug");
        Objects.requireNonNull(action, "action");
        Objects.requireNonNull(path, "path");
        if (districtSlug.isBlank() || districtSlug.length() > MAX_DISTRICT_SLUG_LENGTH) {
            throw new IllegalArgumentException("districtSlug must be 1-" + MAX_DISTRICT_SLUG_LENGTH + " characters");
        }
        if (action.isBlank() || action.length() > MAX_ACTION_LENGTH) {
            throw new IllegalArgumentException("action must be 1-" + MAX_ACTION_LENGTH + " characters");
        }
    }
}
