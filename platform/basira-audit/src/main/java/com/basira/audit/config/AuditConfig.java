package com.basira.audit.config;

import com.basira.audit.alert.AlertService;
import com.basira.audit.alert.RuleSettings;
import com.basira.audit.alert.SecurityRules;
import com.basira.audit.chain.AnchorService;
import com.basira.audit.chain.AnchorSigner;
import com.basira.audit.chain.ChainVerifier;
import com.basira.audit.export.ExportService;
import com.basira.audit.ingest.AuditWriter;
import com.basira.audit.query.AccessAudit;
import com.basira.audit.query.QueryService;
import com.basira.audit.store.ObjectStore;
import com.basira.audit.support.Maintenance;
import com.basira.audit.support.OrgScope;
import com.basira.sdk.audit.AuditEvents;
import com.basira.sdk.audit.AuditSink;
import com.basira.sdk.event.EventPublisher;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import javax.sql.DataSource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration(proxyBeanMethods = false)
public class AuditConfig {

    @Bean
    @ConditionalOnMissingBean
    AnchorSigner anchorSigner(AuditProperties props) {
        AuditProperties.Anchor a = props.getAnchor();
        return AnchorSigner.fromFiles(a.getKeyId(), blank(a.getPrivateKeyFile()), blank(a.getPublicKeyFile()),
                a.getPreviousPublicKeyFiles());
    }

    /** 未配置对象存储地址时为空：不上传锚点副本，导出不可用。 */
    @Bean
    ObjectStoreHolder objectStore(AuditProperties props, Clock clock) {
        AuditProperties.Store s = props.getStore();
        return new ObjectStoreHolder(blank(s.getEndpoint()) == null ? null
                : new ObjectStore(s.getEndpoint(), s.getPublicEndpoint(), s.getRegion(), s.getAccessKey(), s.getSecretKey(), clock));
    }

    public record ObjectStoreHolder(ObjectStore store) {
    }

    @Bean
    AlertService alertService(JdbcTemplate jdbc, EventPublisher events, Clock clock) {
        return new AlertService(jdbc, events, clock);
    }

    @Bean
    RuleSettings ruleSettings(JdbcTemplate jdbc, Clock clock) {
        return new RuleSettings(jdbc, clock);
    }

    @Bean
    SecurityRules securityRules(JdbcTemplate jdbc, AlertService alerts, RuleSettings settings, AuditProperties props) {
        return new SecurityRules(jdbc, alerts, settings, props);
    }

    @Bean
    AuditWriter auditWriter(JdbcTemplate jdbc, TransactionTemplate tx, OrgScope orgScope, SecurityRules rules,
                            AlertService alerts, ObjectMapper json, Clock clock, AuditProperties props) {
        return new AuditWriter(jdbc, tx, orgScope, rules, alerts, json, clock).signatures(
                com.basira.audit.ingest.ProducerSignatures.fromDirectory(props.getSignature().getMode(), props.getSignature().getKeysDir()));
    }

    @Bean
    ChainVerifier chainVerifier(DataSource ds, JdbcTemplate jdbc, TransactionTemplate tx, AnchorSigner signer,
                                AlertService alerts, ObjectMapper json, Clock clock) {
        return new ChainVerifier(ds, jdbc, tx, signer, alerts, json, clock);
    }

    @Bean
    AnchorService anchorService(JdbcTemplate jdbc, AnchorSigner signer, ObjectStoreHolder store, AuditProperties props,
                                Clock clock) {
        return new AnchorService(jdbc, signer, store.store(), props, clock);
    }

    @Bean
    AccessAudit accessAudit(AuditEvents events, AuditSink sink) {
        return new AccessAudit(events, sink);
    }

    @Bean
    QueryService queryService(JdbcTemplate jdbc, TransactionTemplate tx, AuditProperties props, AccessAudit access) {
        return new QueryService(jdbc, tx, props, access);
    }

    @Bean
    ExportService exportService(DataSource ds, JdbcTemplate jdbc, TransactionTemplate tx, ObjectStoreHolder store,
                                AnchorSigner signer, AccessAudit access, AuditProperties props, ObjectMapper json, Clock clock) {
        return new ExportService(ds, jdbc, tx, store.store(), signer, access, props, json, clock);
    }

    @Bean
    com.basira.audit.archive.ArchiveService archiveService(DataSource ds, JdbcTemplate jdbc, TransactionTemplate tx,
                                                           ObjectStoreHolder store, AnchorSigner signer, AlertService alerts,
                                                           AuditProperties props, ObjectMapper json, Clock clock) {
        return new com.basira.audit.archive.ArchiveService(ds, jdbc, tx, store.store(), signer, alerts, props, json, clock);
    }

    @Bean
    Maintenance maintenance(JdbcTemplate jdbc, TransactionTemplate tx, OrgScope orgScope, AnchorService anchors,
                            ChainVerifier verifier, AlertService alerts, RuleSettings settings, ExportService exports,
                            AuditProperties props, Clock clock, com.basira.audit.archive.ArchiveService archives) {
        return new Maintenance(jdbc, tx, orgScope, anchors, verifier, alerts, settings, exports, props, clock, archives);
    }

    private static String blank(String s) {
        return s == null || s.isBlank() ? null : s;
    }
}
