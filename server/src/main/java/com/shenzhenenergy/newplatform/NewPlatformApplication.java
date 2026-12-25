package com.shenzhenenergy.newplatform;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/** 集团独立 Agent 平台的 JAR 启动入口。 */
@SpringBootApplication
@EnableScheduling
public class NewPlatformApplication {
    /** 启动独立端口应用，配置和数据限定当前平台目录。 */
    public static void main(String[] args) { SpringApplication.run(NewPlatformApplication.class, args); }
}
