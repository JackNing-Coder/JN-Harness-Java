package com.jn.harness.app;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;

/** JN Harness 统一运行时启动器。 */
@SpringBootApplication
public class HarnessApplication {

    public static void main(String[] args) {
        ConfigurableApplicationContext context = SpringApplication.run(HarnessApplication.class, args);
        // 演示模式（harness.demo.run=true）在 ApplicationRunner 执行完毕后主动退出并传递退出码
        if (context.getEnvironment().getProperty("harness.demo.run", Boolean.class, false)) {
            System.exit(SpringApplication.exit(context));
        }
    }
}
