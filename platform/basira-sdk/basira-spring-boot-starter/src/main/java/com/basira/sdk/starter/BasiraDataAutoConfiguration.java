package com.basira.sdk.starter;

import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.OptimisticLockerInnerInterceptor;
import com.basira.sdk.data.CrossOrgAccessAspect;
import com.basira.sdk.data.CrossOrgAccessListener;
import com.basira.sdk.data.OrgAwareDataSource;
import com.basira.sdk.data.OrgDataInnerInterceptor;
import com.basira.sdk.data.OrgTableRegistry;
import java.util.List;
import javax.sql.DataSource;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

/** 组织数据隔离：MyBatis-Plus 拦截器 + 行级安全会话变量 + 跨组织例外切面。 */
@AutoConfiguration(after = BasiraSecurityAutoConfiguration.class)
@ConditionalOnClass(MybatisPlusInterceptor.class)
public class BasiraDataAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    OrgTableRegistry orgTableRegistry() {
        return new OrgTableRegistry();
    }

    @Bean
    @ConditionalOnMissingBean
    MybatisPlusInterceptor mybatisPlusInterceptor(OrgTableRegistry registry) {
        MybatisPlusInterceptor i = new MybatisPlusInterceptor();
        i.addInnerInterceptor(new OrgDataInnerInterceptor(registry));
        i.addInnerInterceptor(new OptimisticLockerInnerInterceptor());
        return i;
    }

    @Bean
    CrossOrgAccessAspect crossOrgAccessAspect(List<CrossOrgAccessListener> listeners) {
        return new CrossOrgAccessAspect(listeners);
    }

    /** 包装应用的数据源，使行级安全的会话变量在每次取连接时设置。 */
    @Bean
    static BeanPostProcessor orgAwareDataSourcePostProcessor(Environment env) {
        boolean rls = env.getProperty("basira.data.rls", Boolean.class, true);
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String name) {
                if (rls && bean instanceof DataSource ds && !(bean instanceof OrgAwareDataSource)) {
                    return new OrgAwareDataSource(ds);
                }
                return bean;
            }
        };
    }
}
