package com.example.fixchain.exchange;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.ComponentScan;

@SpringBootApplication
@ComponentScan(basePackages = {"com.example.fixchain.exchange", "com.example.fixchain.common"})
public class ExchangeApp {

    public static void main(String[] args) {
        SpringApplication.run(ExchangeApp.class, args);
    }
}
