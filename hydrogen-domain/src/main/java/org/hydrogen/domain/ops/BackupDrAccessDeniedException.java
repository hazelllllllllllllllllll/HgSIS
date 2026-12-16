package org.hydrogen.domain.ops;

/**
 * Thrown when an actor lacks the required district backup/DR permission
 * ({@code district.backups_manage} or {@code district.settings}) to inspect backup health,
 * update backup policy, trigger backup/DR rehearsal runs, or generate backup scripts.
 */
public final class BackupDrAccessDeniedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public BackupDrAccessDeniedException(String message) {
        super(message);
    }

    public BackupDrAccessDeniedException(String message, Throwable cause) {
        super(message, cause);
    }
}
