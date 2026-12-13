package org.hydrogen;

import org.hydrogen.cli.HydrogenCliRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class HydrogenApplication {

    public static void main(String[] args) {
        // A command such as generate-iis-config does one job and exits. It runs before Spring and Tomcat
        // start, so it needs no database and no tenancy configuration.
        if (HydrogenCliRunner.isCliCommand(args)) {
            System.exit(HydrogenCliRunner.run(args, System.out, System.err));
            return;
        }
        SpringApplication.run(HydrogenApplication.class, args);
    }
}
