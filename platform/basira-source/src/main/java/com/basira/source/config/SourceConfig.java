package com.basira.source.config;

import com.basira.sdk.audit.AuditEvents;
import com.basira.sdk.audit.AuditSink;
import com.basira.sdk.event.EventPublisher;
import com.basira.sdk.iamclient.ServiceTokenProvider;
import com.basira.source.collect.AdapterRegistry;
import com.basira.source.collect.Collector;
import com.basira.source.collect.CredentialStore;
import com.basira.source.collect.EgressFactory;
import com.basira.source.collect.FetchRunner;
import com.basira.source.collect.LeaseManager;
import com.basira.source.collect.MemoryLeaseManager;
import com.basira.source.collect.RedisLeaseManager;
import com.basira.source.collect.SourceRepository;
import com.basira.source.data.DataClient;
import com.basira.source.support.OrgScope;
import com.basira.source.text.TextIngest;
import com.basira.source.track.KafkaTrackSink;
import com.basira.source.track.MemoryTrackSink;
import com.basira.source.track.TrackPipeline;
import com.basira.source.track.TrackSink;
import com.basira.source.upload.ClamdScanner;
import com.basira.source.upload.FfprobeMediaProbe;
import com.basira.source.upload.MediaProbe;
import com.basira.source.upload.UploadPolicy;
import com.basira.source.upload.UploadService;
import com.basira.source.upload.VirusScanner;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.transaction.PlatformTransactionManager;

@Configuration(proxyBeanMethods = false)
public class SourceConfig {

    @Bean
    DataClient dataClient(SourceProperties props, ServiceTokenProvider tokens, ObjectMapper json) {
        return new DataClient(props.getDataUri(), tokens, json);
    }

    @Bean(destroyMethod = "close")
    com.basira.source.situation.SituationService situationService(SourceProperties props, ObjectMapper json, Clock clock) {
        return new com.basira.source.situation.SituationService(props.getSituation(), props.getEgress().getProxy(), json, clock);
    }

    @Bean
    CredentialStore credentialStore(SourceProperties props) {
        return new CredentialStore(props.getEgress().getCredentialsDir());
    }

    @Bean
    EgressFactory egressFactory(SourceProperties props, Clock clock) {
        return new EgressFactory(props.getEgress(), clock);
    }

    @Bean
    LeaseManager leaseManager(SourceProperties props, ObjectProvider<StringRedisTemplate> redis, Clock clock) {
        return "memory".equals(props.getLease()) ? new MemoryLeaseManager(clock) : new RedisLeaseManager(redis.getObject());
    }

    @Bean
    @SuppressWarnings("unchecked")
    TrackSink trackSink(SourceProperties props, ObjectProvider<KafkaTemplate<?, ?>> kafka, ObjectMapper json, Clock clock,
                        @Value("${basira.service-name}") String serviceName) {
        if ("memory".equals(props.getTrackSink())) {
            return new MemoryTrackSink();
        }
        return new KafkaTrackSink((KafkaTemplate<String, String>) kafka.getObject(), json, clock, serviceName);
    }

    @Bean
    TrackPipeline trackPipeline(TrackSink sink, Clock clock) {
        return new TrackPipeline(sink, clock, 1000);
    }

    @Bean
    FetchRunner fetchRunner(SourceRepository repo, AdapterRegistry adapters, TextIngest text, TrackPipeline tracks,
                            EgressFactory egress, CredentialStore credentials, OrgScope orgScope, PlatformTransactionManager tm,
                            EventPublisher events, Clock clock, SourceProperties props,
                            com.basira.source.data.DataClient dataClient) {
        FetchRunner f = new FetchRunner(repo, adapters, text, tracks, egress, credentials, orgScope, tm, events, clock, props);
        f.setDataClient(dataClient);
        return f;
    }

    @Bean
    com.basira.source.collect.StreamRunner streamRunner(SourceRepository repo, AdapterRegistry adapters, FetchRunner runner,
                                                       TextIngest text, TrackPipeline tracks, EgressFactory egress, OrgScope orgScope,
                                                       Clock clock, SourceProperties props) {
        return new com.basira.source.collect.StreamRunner(repo, adapters, runner, text, tracks, egress, orgScope, clock, props);
    }

    @Bean
    Collector collector(SourceRepository repo, AdapterRegistry adapters, FetchRunner runner, LeaseManager leases, Clock clock,
                        SourceProperties props, com.basira.source.collect.StreamRunner streams) {
        Collector c = new Collector(repo, adapters, runner, leases, clock, props.getCollector());
        c.setStreamRunner(streams);
        return c;
    }

    @Bean
    @ConditionalOnMissingBean
    MediaProbe mediaProbe(SourceProperties props) {
        return new FfprobeMediaProbe(props.getUpload().getFfprobe());
    }

    @Bean
    @ConditionalOnMissingBean
    VirusScanner virusScanner(SourceProperties props) {
        return new ClamdScanner(props.getUpload().getClamdHost(), props.getUpload().getClamdPort());
    }

    @Bean(destroyMethod = "shutdown")
    ExecutorService uploadValidationExecutor() {
        return Executors.newFixedThreadPool(4, Thread.ofPlatform().name("src-upload-", 0).factory());
    }

    @Bean
    UploadService uploadService(JdbcTemplate jdbc, DataClient data, UploadPolicy policy, MediaProbe media, VirusScanner scanner,
                                EventPublisher events, AuditEvents auditEvents, AuditSink auditSink, OrgScope orgScope,
                                PlatformTransactionManager tm, ExecutorService uploadValidationExecutor, Clock clock,
                                SourceProperties props) {
        return new UploadService(jdbc, data, policy, media, scanner, events, auditEvents, auditSink, orgScope, tm,
                uploadValidationExecutor, clock, props);
    }

    @Bean
    com.basira.source.search.SearchService searchService(JdbcTemplate jdbc, SourceRepository repo, AdapterRegistry adapters,
                                                         EgressFactory egress, FetchRunner runner, TextIngest text, OrgScope orgScope,
                                                         Clock clock, SourceProperties props) {
        return new com.basira.source.search.SearchService(jdbc, repo, adapters, egress, runner, text, orgScope, clock, props);
    }
}
