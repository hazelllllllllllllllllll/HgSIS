package org.hydrogen.domain.roles;

/** One row of the permission catalog ({@code dbo.permissions}). */
public record PermissionDef(
        String key, String area, String label, String description, boolean sensitive, int sortOrder) {}
