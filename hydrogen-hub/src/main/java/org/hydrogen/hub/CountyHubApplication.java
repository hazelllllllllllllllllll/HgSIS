package org.hydrogen.hub;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Standalone bootable entrypoint for the PII-free County Superintendent DMZ Hub ({@code
 * hydrogen-hub}). Runs independently of {@code hydrogen-app} with zero district PII dependencies.
 */
@SpringBootApplication
public class CountyHubApplication {

    public static void main(String[] args) {
        SpringApplication.run(CountyHubApplication.class, args);
    }
}
