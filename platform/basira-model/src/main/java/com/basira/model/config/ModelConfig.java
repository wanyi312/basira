package com.basira.model.config;

import com.basira.model.admin.AdminService;
import com.basira.model.capability.Capabilities;
import com.basira.model.data.DataClient;
import com.basira.model.event.EventIntake;
import com.basira.model.job.JobRunner;
import com.basira.model.job.JobService;
import com.basira.model.ontology.BizClient;
import com.basira.model.ontology.OntologyStore;
import com.basira.model.org.OrgExternalService;
import com.basira.model.pipeline.PipelineStore;
import com.basira.model.prompt.PromptStore;
import com.basira.model.provider.CircuitBreakers;
import com.basira.model.provider.CredentialStore;
import com.basira.model.provider.ModelClient;
import com.basira.model.provider.OpenAiCompatibleClient;
import com.basira.model.provider.ProviderRepository;
import com.basira.model.quota.QuotaService;
import com.basira.model.routing.Router;
import com.basira.model.support.Maintenance;
import com.basira.model.support.OrgScope;
import com.basira.model.sync.SyncService;
import com.basira.sdk.context.Orgs;
import com.basira.sdk.event.EventPublisher;
import com.basira.sdk.event.IdempotentConsumer;
import com.basira.sdk.iamclient.ServiceTokenProvider;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration(proxyBeanMethods = false)
public class ModelConfig {

    private static final Logger log = LoggerFactory.getLogger(ModelConfig.class);

    /** 消费入库事件时为公共素材创建作业（数据写入走数据服务，这里只需要本服务自己的表）。 */
    @Bean
    @Primary
    IdempotentConsumer modelIdempotentConsumer(JdbcTemplate jdbc, TransactionTemplate tx, Clock clock,
                                               @Value("${basira.service-name}") String serviceName) {
        return new IdempotentConsumer(jdbc, tx, serviceName, Set.of(), clock);
    }

    @Bean
    CredentialStore credentialStore(ModelProperties props, JdbcTemplate jdbc, Clock clock) {
        return new CredentialStore(props.getCredentialsDir(), jdbc, props.getCredential().getKey(),
                props.getCredential().getCache(), clock);
    }

    /** 容量控制（4.5）：并发名额与限流处理。名额在单独的短事务中占用（每次只锁一个提供方，不会互相等待）。 */
    @Bean
    com.basira.model.provider.CapacityGate capacityGate(JdbcTemplate jdbc, PlatformTransactionManager tm, ModelProperties props,
                                                         Clock clock) {
        TransactionTemplate fresh = new TransactionTemplate(tm);
        fresh.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return new com.basira.model.provider.CapacityGate(jdbc, fresh, props.getCapacity(), clock);
    }

    @Bean
    com.basira.model.provider.ProviderLimiter providerLimiter(JdbcTemplate jdbc, PlatformTransactionManager tm,
                                                               ModelProperties props, Clock clock) {
        TransactionTemplate fresh = new TransactionTemplate(tm);
        fresh.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return new com.basira.model.provider.ProviderLimiter(jdbc, fresh, props.getCapacity(), clock);
    }

    @Bean
    com.basira.model.provider.CapacityMonitor capacityMonitor(JdbcTemplate jdbc, TransactionTemplate tx, OrgScope orgScope,
                                                               EventPublisher events, ModelProperties props, Clock clock) {
        return new com.basira.model.provider.CapacityMonitor(jdbc, tx, orgScope, events, props.getCapacity(), clock);
    }

    @Bean
    @ConditionalOnMissingBean
    ModelClient modelClient(ObjectMapper json, CredentialStore credentials, ModelProperties props,
                            com.basira.model.provider.ProviderLimiter limiter) {
        OpenAiCompatibleClient client = new OpenAiCompatibleClient(json, credentials, props.getEgressProxy());
        client.setContentRejectionCodes(props.getContentRejectionCodes());
        return new com.basira.model.provider.GovernedModelClient(client, limiter);
    }

    @Bean
    DataClient dataClient(ModelProperties props, ServiceTokenProvider tokens, ObjectMapper json) {
        return new DataClient(props.getDataUri(), tokens, json);
    }

    @Bean
    BizClient bizClient(ModelProperties props, ServiceTokenProvider tokens, ObjectMapper json) {
        return new BizClient(props.getBizUri(), tokens, json);
    }

    @Bean
    OntologyStore ontologyStore(JdbcTemplate jdbc, BizClient biz, ObjectMapper json, Clock clock) {
        return new OntologyStore(jdbc, biz, json, clock);
    }

    @Bean
    ProviderRepository providerRepository(JdbcTemplate jdbc) {
        return new ProviderRepository(jdbc);
    }

    /** 熔断状态变化发出 me.provider.health-changed（平台事件，新事务）。 */
    @Bean
    CircuitBreakers circuitBreakers(ModelProperties props, Clock clock, OrgScope orgScope, EventPublisher events,
                                    PlatformTransactionManager tm, ProviderRepository providers) {
        CircuitBreakers b = new CircuitBreakers(props.getBreaker(), clock);
        TransactionTemplate fresh = new TransactionTemplate(tm);
        fresh.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        b.onStateChange((id, state) -> {
            try {
                orgScope.run(Orgs.PLATFORM, () -> fresh.executeWithoutResult(s -> {
                    Map<String, Object> d = new LinkedHashMap<>();
                    d.put("provider_id", id);
                    providers.find(id).ifPresent(p -> {
                        d.put("provider", p.name());
                        d.put("capability", p.capability());
                    });
                    d.putIfAbsent("provider", id);
                    d.put("status", state == CircuitBreakers.State.OPEN ? "DOWN" : "UP");
                    d.put("breaker", state.name());
                    events.publish(JobService.TOPIC, id, "me.provider.health-changed", d);
                }));
            } catch (RuntimeException e) {
                log.warn("Cannot publish provider health change for {}: {}", id, e.toString());
            }
        });
        return b;
    }

    @Bean
    Router router(ProviderRepository providers, CircuitBreakers breakers, JdbcTemplate jdbc, ModelProperties props) {
        return new Router(providers, breakers, jdbc, props);
    }

    @Bean
    PromptStore promptStore(JdbcTemplate jdbc) {
        return new PromptStore(jdbc);
    }

    @Bean
    PipelineStore pipelineStore(JdbcTemplate jdbc, ObjectMapper json, Clock clock) {
        return new PipelineStore(jdbc, json, clock);
    }

    @Bean
    QuotaService quotaService(JdbcTemplate jdbc, EventPublisher events, ModelProperties props, Clock clock) {
        return new QuotaService(jdbc, events, props, clock);
    }

    @Bean
    Capabilities capabilities(DataClient data, ModelClient models, PromptStore prompts, OntologyStore ontology,
                              ObjectMapper json, ModelProperties props) {
        return new Capabilities(data, models, prompts, ontology, json, props);
    }

    @Bean
    com.basira.model.voiceprint.VoiceprintService voiceprintService(JdbcTemplate jdbc, DataClient data, ModelClient models, Router router,
                                                                   ProviderRepository providers, QuotaService quotas, OrgScope orgScope,
                                                                   Clock clock, ModelProperties props, Capabilities capabilities,
                                                                   com.basira.model.provider.CapacityGate gate) {
        ModelProperties.Voiceprint v = props.getVoiceprint();
        com.basira.model.voiceprint.VoiceprintService s = new com.basira.model.voiceprint.VoiceprintService(jdbc, data, models, router,
                providers, quotas, orgScope, clock, new com.basira.model.voiceprint.VoiceprintService.Settings(v.getKey(), v.getThreshold(),
                v.getTopK(), v.getMinEnrollMs(), v.getMinSearchMs()));
        capabilities.setVoiceprints(s);
        s.setCapacity(gate);
        return s;
    }

    @Bean
    JobService jobService(JdbcTemplate jdbc, PipelineStore pipelines, OntologyStore ontology, DataClient data,
                          EventPublisher events, ModelProperties props, Clock clock) {
        return new JobService(jdbc, pipelines, ontology, data, events, props, clock);
    }

    @Bean(destroyMethod = "shutdown")
    JobRunner jobRunner(JdbcTemplate jdbc, TransactionTemplate tx, OrgScope orgScope, JobService jobs, Router router,
                        CircuitBreakers breakers, QuotaService quotas, Capabilities capabilities, ModelProperties props,
                        Clock clock, com.basira.sdk.event.EventPublisher events,
                        com.basira.model.provider.ProviderRepository providers,
                        com.basira.model.provider.CapacityGate gate) {
        JobRunner r = new JobRunner(jdbc, tx, orgScope, jobs, router, breakers, quotas, capabilities, props, clock, gate);
        r.setWorkers(events, providers);
        return r;
    }

    @Bean
    com.basira.model.eval.EvaluationService evaluationService(JdbcTemplate jdbc, TransactionTemplate tx,
                                                              com.basira.model.provider.ProviderRepository providers,
                                                              Capabilities capabilities,
                                                              com.basira.model.ontology.OntologyStore ontology, OrgScope orgScope,
                                                              ModelProperties props, Clock clock,
                                                              com.basira.model.provider.CapacityGate gate) {
        com.basira.model.eval.EvaluationService e = new com.basira.model.eval.EvaluationService(jdbc, tx, providers, capabilities,
                ontology, orgScope, props, clock);
        e.setCapacity(gate);
        return e;
    }

    @org.springframework.context.event.EventListener(org.springframework.boot.context.event.ApplicationReadyEvent.class)
    public void failInterruptedEvaluations(org.springframework.boot.context.event.ApplicationReadyEvent e) {
        try {
            com.basira.model.eval.EvaluationService evals = e.getApplicationContext().getBean(com.basira.model.eval.EvaluationService.class);
            OrgScope scope = e.getApplicationContext().getBean(OrgScope.class);
            scope.run(com.basira.sdk.context.Orgs.PLATFORM, () -> evals.failInterrupted(java.time.Duration.ofHours(6)));
        } catch (RuntimeException ex) {
            org.slf4j.LoggerFactory.getLogger(ModelConfig.class).warn("Cannot sweep interrupted evaluations: {}", ex.toString());
        }
    }

    @Bean
    SyncService syncService(Router router, CircuitBreakers breakers, QuotaService quotas, Capabilities capabilities,
                            ModelClient models, TransactionTemplate tx, ModelProperties props,
                            com.basira.model.provider.CapacityGate gate) {
        return new SyncService(router, breakers, quotas, capabilities, models, tx, props, gate);
    }

    @Bean
    OrgExternalService orgExternalService(JdbcTemplate jdbc, TransactionTemplate tx, OrgScope orgScope,
                                          EventPublisher events, Clock clock) {
        return new OrgExternalService(jdbc, tx, orgScope, events, clock);
    }

    @Bean
    AdminService adminService(JdbcTemplate jdbc, ProviderRepository providers, CircuitBreakers breakers,
                              ModelProperties props, Clock clock, com.basira.model.provider.CapacityGate gate,
                              com.basira.model.provider.ProviderLimiter limiter, CredentialStore credentials) {
        return new AdminService(jdbc, providers, breakers, props, clock, gate, limiter, credentials);
    }

    @Bean
    EventIntake eventIntake(IdempotentConsumer consumer, JobService jobs, OntologyStore ontology, ObjectMapper json) {
        return new EventIntake(consumer, jobs, ontology, json);
    }

    @Bean
    Maintenance maintenance(JdbcTemplate jdbc, OrgScope orgScope, OntologyStore ontology) {
        return new Maintenance(jdbc, orgScope, ontology);
    }

    // ---------------------------------------------------------------- 问答、报告起草

    @Bean
    com.basira.model.copilot.UserDataClient userDataClient(ModelProperties props, ObjectMapper json) {
        return new com.basira.model.copilot.UserDataClient(props.getDataUri(), json);
    }

    @Bean
    com.basira.model.copilot.CopilotService copilotService(com.basira.model.copilot.UserDataClient data, Router router,
                                                           CircuitBreakers breakers, QuotaService quotas, Capabilities capabilities,
                                                           ModelClient models, PromptStore prompts, JdbcTemplate jdbc,
                                                           TransactionTemplate tx, ObjectMapper json, ModelProperties props,
                                                           Clock clock, com.basira.model.provider.CapacityGate gate) {
        com.basira.model.copilot.CopilotService c = new com.basira.model.copilot.CopilotService(data, router, breakers, quotas,
                capabilities, models, prompts, jdbc, tx, json, props, clock);
        c.setCapacity(gate);
        return c;
    }

    /** 流式生成的线程（每个进行中的回答占一个；满了返回“暂时没有可用的模型”）。 */
    @Bean(destroyMethod = "shutdown")
    java.util.concurrent.ExecutorService copilotExecutor() {
        return new java.util.concurrent.ThreadPoolExecutor(4, 32, 60, java.util.concurrent.TimeUnit.SECONDS,
                new java.util.concurrent.ArrayBlockingQueue<>(64), r -> {
                    Thread t = new Thread(r, "copilot");
                    t.setDaemon(true);
                    return t;
                });
    }
}
