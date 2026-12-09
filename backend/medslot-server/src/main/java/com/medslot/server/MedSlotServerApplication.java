package com.medslot.server;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication(exclude = org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration.class)
public class MedSlotServerApplication {

    public static void main(String[] args) {
        SpringApplication.run(MedSlotServerApplication.class, args);
    }
}
