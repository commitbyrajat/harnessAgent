package com.agent.io;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * Boots the web API and scans this package tree for components and validated configuration records.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class App {
  /**
   * Starts Spring Boot; application.yaml and environment variables provide deployment-specific
   * settings.
   */
  public static void main(String[] args) {
    SpringApplication.run(App.class, args);
  }
}
