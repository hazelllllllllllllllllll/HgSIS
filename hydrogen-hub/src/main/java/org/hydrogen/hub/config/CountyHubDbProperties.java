package org.hydrogen.hub.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Database connection and startup migration settings for the PII-free county aggregate database
 * ({@code hydrogen_county}), bound from {@code hydrogen.hub.db.*}.
 */
@ConfigurationProperties(prefix = "hydrogen.hub.db")
public class CountyHubDbProperties {

    public static final int DEFAULT_MAX_POOL_SIZE = 8;

    private String jdbcUrl;
    private String username;
    private String password;
    private int maxPoolSize = DEFAULT_MAX_POOL_SIZE;
    private boolean migrateOnStartup = true;

    public String getJdbcUrl() {
        return jdbcUrl;
    }

    public void setJdbcUrl(String jdbcUrl) {
        this.jdbcUrl = jdbcUrl;
    }

    public String getUsername() {
        return username;
    }

    public void setUsername(String username) {
        this.username = username;
    }

    public String getPassword() {
        return password;
    }

    public void setPassword(String password) {
        this.password = password;
    }

    public int getMaxPoolSize() {
        return maxPoolSize;
    }

    public void setMaxPoolSize(int maxPoolSize) {
        if (maxPoolSize <= 0) {
            throw new IllegalArgumentException("maxPoolSize must be positive, got " + maxPoolSize);
        }
        this.maxPoolSize = maxPoolSize;
    }

    public boolean isMigrateOnStartup() {
        return migrateOnStartup;
    }

    public void setMigrateOnStartup(boolean migrateOnStartup) {
        this.migrateOnStartup = migrateOnStartup;
    }

    @Override
    public String toString() {
        return "CountyHubDbProperties[jdbcUrlConfigured="
                + (jdbcUrl != null && !jdbcUrl.isBlank())
                + ", usernameConfigured="
                + (username != null && !username.isBlank())
                + ", maxPoolSize="
                + maxPoolSize
                + ", migrateOnStartup="
                + migrateOnStartup
                + "]";
    }
}
