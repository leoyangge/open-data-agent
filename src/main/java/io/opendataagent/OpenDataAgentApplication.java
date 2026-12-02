package io.opendataagent;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@EnableScheduling
@MapperScan("io.opendataagent.mapper")
@SpringBootApplication
public class OpenDataAgentApplication {

    public static void main(String[] args) {
        SpringApplication.run(OpenDataAgentApplication.class, args);
    }
}
