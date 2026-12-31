package com.basira.ntf;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

/** 通知交付服务：待办、站内消息、实时推送、报告交付与跨组织授权。设计见《通知交付服务详细设计》。 */
@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
public class NtfApplication {

    public static void main(String[] args) {
        SpringApplication.run(NtfApplication.class, args);
    }
}
