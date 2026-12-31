package com.basira.ntf.config;

import com.basira.ntf.grant.BizClient;
import com.basira.ntf.grant.Watermarker;
import com.basira.ntf.push.PushBus;
import com.basira.ntf.recipient.Directory;
import com.basira.sdk.iamclient.ServiceTokenProvider;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class NtfConfig {

    @Bean
    BizClient bizClient(NtfProperties props, ServiceTokenProvider tokens, ObjectMapper json) {
        return new BizClient(props.getBizUri(), tokens, json);
    }

    @Bean
    Watermarker watermarker(NtfProperties props) {
        return new Watermarker(props.getWatermark().getFontFile());
    }

    /** 账号的角色、状态变化时，所有实例清除收件人缓存。 */
    @Bean
    InitializingBean directoryEviction(PushBus bus, Directory directory) {
        return () -> bus.subscribe(m -> {
            if ("EVICT_DIRECTORY".equals(m.kind())) {
                directory.evictAll();
            }
        });
    }
}
