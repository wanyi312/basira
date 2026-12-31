package com.basira.model.event;

import com.basira.sdk.event.DeadLetterReplayer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 死信重放：交给本服务的事件处理逻辑重新处理一次（SDK 据此启用 /admin/dead-letters）。收集见 KafkaIntakeConfig。 */
@Configuration(proxyBeanMethods = false)
public class DeadLetterConfig {

    @Bean
    DeadLetterReplayer deadLetterReplayer(EventIntake intake) {
        return (topic, headers, payload) -> intake.handle(headers, payload);
    }
}
