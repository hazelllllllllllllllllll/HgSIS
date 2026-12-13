package org.hydrogen.reporting.engine;

/** One column SQL Server says a query returns, such as {@code ("last_name", "nvarchar(100)")}. */
public record ResultColumn(String name, String systemTypeName) {}
