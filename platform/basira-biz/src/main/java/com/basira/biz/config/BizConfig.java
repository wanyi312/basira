package com.basira.biz.config;

import com.basira.biz.alert.AlertRuleService;
import com.basira.biz.alert.AlertService;
import com.basira.biz.approval.ApprovalEngine;
import com.basira.biz.approval.ApprovalHandler;
import com.basira.biz.approval.ProcessDefs;
import com.basira.biz.assessment.AssessmentService;
import com.basira.biz.assessment.MergeService;
import com.basira.biz.client.DataClient;
import com.basira.biz.client.Directory;
import com.basira.biz.client.NtfClient;
import com.basira.biz.client.UserForwarder;
import com.basira.biz.corroboration.CorroborationTasks;
import com.basira.biz.corroboration.Corroborator;
import com.basira.biz.event.EventIntake;
import com.basira.biz.fusion.FusionService;
import com.basira.biz.ontology.OntologyService;
import com.basira.biz.outbound.Outbound;
import com.basira.biz.publicgraph.PublicGraphService;
import com.basira.biz.report.PdfRenderer;
import com.basira.biz.report.ReportService;
import com.basira.biz.rule.RuleRunner;
import com.basira.biz.support.Maintenance;
import com.basira.biz.support.OrgScope;
import com.basira.biz.track.TrackService;
import com.basira.biz.watch.WatchIndex;
import com.basira.biz.watch.WatchlistService;
import com.basira.sdk.event.EventPublisher;
import com.basira.sdk.event.IdempotentConsumer;
import com.basira.sdk.iamclient.IamClient;
import com.basira.sdk.iamclient.ServiceTokenProvider;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration(proxyBeanMethods = false)
public class BizConfig {

    // ---------------------------------------------------------------- 下游

    @Bean
    DataClient dataClient(BizProperties props, ServiceTokenProvider tokens, ObjectMapper json) {
        return new DataClient(props.getDataUri(), tokens, json);
    }

    @Bean
    NtfClient ntfClient(BizProperties props, ServiceTokenProvider tokens, ObjectMapper json) {
        return new NtfClient(props.getNtfUri(), tokens, json);
    }

    @Bean
    Directory directory(IamClient iam, ServiceTokenProvider tokens) {
        return new Directory(iam, tokens);
    }

    @Bean
    UserForwarder userForwarder() {
        return new UserForwarder();
    }

    // ---------------------------------------------------------------- 审批、异步调用

    @Bean
    ProcessDefs processDefs(JdbcTemplate jdbc, ObjectMapper json, Clock clock, Directory directory, EventPublisher events) {
        return new ProcessDefs(jdbc, json, clock, directory, events);
    }

    @Bean
    ApprovalEngine approvalEngine(JdbcTemplate jdbc, ProcessDefs defs, Directory directory, EventPublisher events, ObjectMapper json,
                                  Clock clock, ObjectProvider<ApprovalHandler> handlers) {
        return new ApprovalEngine(jdbc, defs, directory, events, json, clock, handlers);
    }

    @Bean
    Outbound outbound(JdbcTemplate jdbc, TransactionTemplate tx, OrgScope orgScope, ObjectMapper json, Clock clock) {
        return new Outbound(jdbc, tx, orgScope, json, clock);
    }

    // ---------------------------------------------------------------- 本体、关注范围、规则、告警、印证

    @Bean
    OntologyService ontologyService(JdbcTemplate jdbc, ObjectProvider<ApprovalEngine> approvals, EventPublisher events, ObjectMapper json,
                                    Clock clock) {
        return new OntologyService(jdbc, approvals, events, json, clock);
    }

    @Bean
    WatchIndex watchIndex(JdbcTemplate jdbc, ObjectMapper json, Clock clock, BizProperties props) {
        return new WatchIndex(jdbc, json, clock, props);
    }

    @Bean
    com.basira.biz.excerpt.ExcerptService excerptService(JdbcTemplate jdbc, com.basira.biz.client.DataClient data, Clock clock) {
        return new com.basira.biz.excerpt.ExcerptService(jdbc, data, clock);
    }

    @Bean
    WatchlistService watchlistService(JdbcTemplate jdbc, EventPublisher events, WatchIndex index, Clock clock) {
        return new WatchlistService(jdbc, events, index, clock);
    }

    @Bean
    AlertRuleService alertRuleService(JdbcTemplate jdbc, ObjectProvider<ApprovalEngine> approvals, ObjectMapper json, Clock clock,
                                      EventPublisher events) {
        return new AlertRuleService(jdbc, approvals, json, clock, events);
    }

    @Bean
    AlertService alertService(JdbcTemplate jdbc, EventPublisher events, ObjectProvider<ApprovalEngine> approvals, BizProperties props,
                              Clock clock, Directory directory) {
        return new AlertService(jdbc, events, approvals, props, clock).directory(directory);
    }

    @Bean
    ApprovalHandler alertCloseHandler(AlertService alerts) {
        return alerts.closeHandler();
    }

    @Bean
    RuleRunner ruleRunner(AlertRuleService rules, AlertService alerts, TransactionTemplate tx, BizProperties props,
                          com.basira.biz.rule.FactLog factLog, JdbcTemplate jdbc, Clock clock, com.basira.biz.rule.RiskScorer risk,
                          com.basira.biz.rule.RuleFailures failures) {
        RuleRunner r = new RuleRunner(rules, alerts, tx, props);
        r.setFactLog(factLog);
        r.setWindow(new com.basira.biz.rule.RuleWindow(jdbc, clock));
        r.setRiskScorer(risk);
        r.setFailures(failures);
        return r;
    }

    /** 规则执行失败记录与指标 basira_rule_failures_total（评审 Z58）。 */
    @Bean
    com.basira.biz.rule.RuleFailures ruleFailures(JdbcTemplate jdbc, Clock clock,
                                                  org.springframework.beans.factory.ObjectProvider<io.micrometer.core.instrument.MeterRegistry> meters) {
        com.basira.biz.rule.RuleFailures f = new com.basira.biz.rule.RuleFailures(jdbc, clock);
        io.micrometer.core.instrument.MeterRegistry m = meters.getIfAvailable();
        if (m != null) {
            io.micrometer.core.instrument.Counter c = io.micrometer.core.instrument.Counter.builder("basira_rule_failures")
                    .description("Rule evaluations that failed or timed out").register(m);
            f.setOnRecord(c::increment);
        }
        return f;
    }

    /** 事实检测（doc/事实检测设计.md）。 */
    @Bean
    com.basira.biz.fusionsession.FusionSessionService fusionSessionService(UserForwarder forwarder, BizProperties props, JdbcTemplate jdbc,
                                                                          ObjectMapper json, Clock clock) {
        return new com.basira.biz.fusionsession.FusionSessionService(forwarder, props, jdbc, json, clock);
    }

    @Bean
    com.basira.biz.factcheck.FactCheckService factCheckService(UserForwarder forwarder, BizProperties props, JdbcTemplate jdbc, ObjectMapper json,
                                                              Clock clock) {
        return new com.basira.biz.factcheck.FactCheckService(forwarder, props, jdbc, json, clock);
    }

    /** 风险分（doc/风险分制设计.md）。 */
    @Bean
    com.basira.biz.rule.RiskScorer riskScorer(AlertRuleService rules, JdbcTemplate jdbc, ObjectMapper json, Clock clock, BizProperties props) {
        return new com.basira.biz.rule.RiskScorer(rules, jdbc, json, clock, props.getRegexTimeoutMs());
    }

    /** 规则事实日志与试运行（4.2）。 */
    @Bean
    com.basira.biz.rule.FactLog factLog(JdbcTemplate jdbc, OrgScope orgScope, ObjectMapper json, Clock clock, BizProperties props) {
        return new com.basira.biz.rule.FactLog(jdbc, orgScope, json, clock, props.getDryRunTrackSampleMinutes(),
                props.getDryRunUnarchivedSampleMinutes());
    }

    @Bean
    com.basira.biz.rule.RuleDryRun ruleDryRun(JdbcTemplate jdbc, com.basira.biz.rule.FactLog factLog, ObjectMapper json, Clock clock,
                                             BizProperties props) {
        return new com.basira.biz.rule.RuleDryRun(jdbc, factLog, json, clock, props.getRegexTimeoutMs());
    }

    @Bean
    com.basira.biz.rule.GraphPatternRules graphPatternRules(DataClient data, RuleRunner runner, WatchIndex watch, OrgScope orgScope,
                                                           com.basira.biz.support.OrgStatus orgStatus) {
        return new com.basira.biz.rule.GraphPatternRules(data, runner, watch, orgScope, orgStatus);
    }

    @Bean
    Corroborator corroborator(JdbcTemplate jdbc, TransactionTemplate tx, DataClient data, ObjectProvider<ApprovalEngine> approvals,
                              Outbound outbound, ObjectMapper json, Clock clock, OntologyService ontology,
                              com.basira.biz.track.TrackLinks trackLinks, com.basira.biz.track.TrackFeatureStore trackFeatures) {
        Corroborator c = new Corroborator(jdbc, tx, data, approvals, outbound, json, clock);
        c.setOntology(ontology);
        c.setTracks(new com.basira.biz.corroboration.TrackCorroboration(data, trackLinks, trackFeatures));
        outbound.register(Corroborator.segmentTask(data));
        outbound.register(CorroborationTasks.strength(data));
        outbound.register(CorroborationTasks.recorroborate(c, outbound, tx, data));
        return c;
    }

    // ---------------------------------------------------------------- 融合、航迹

    @Bean
    FusionService fusionService(JdbcTemplate jdbc, TransactionTemplate tx, DataClient data, OntologyService ontology,
                                Corroborator corroborator, RuleRunner rules, WatchIndex watch, Outbound outbound, OrgScope orgScope,
                                BizProperties props, Clock clock, com.basira.biz.support.OrgStatus orgStatus,
                                com.basira.biz.rule.RiskScorer risk) {
        FusionService f = new FusionService(jdbc, tx, data, ontology, corroborator, rules, watch, outbound, orgScope, props, clock, orgStatus);
        f.setRiskScorer(risk);
        outbound.register(f.similarTask());
        return f;
    }

    @Bean
    com.basira.biz.track.TrackLinks trackLinks(JdbcTemplate jdbc) {
        return new com.basira.biz.track.TrackLinks(jdbc);
    }

    @Bean
    com.basira.biz.track.TrackFeatureStore trackFeatureStore(JdbcTemplate jdbc, Clock clock) {
        return new com.basira.biz.track.TrackFeatureStore(jdbc, clock);
    }

    @Bean
    com.basira.biz.corroboration.CorroborationWatch corroborationWatch(JdbcTemplate jdbc, TransactionTemplate tx, Outbound outbound,
                                                                       OrgScope orgScope, com.basira.biz.support.OrgStatus orgStatus,
                                                                       Clock clock) {
        return new com.basira.biz.corroboration.CorroborationWatch(jdbc, tx, outbound, orgScope, orgStatus, clock);
    }

    @Bean
    TrackService trackService(JdbcTemplate jdbc, TransactionTemplate tx, AlertRuleService rules, AlertService alerts, OrgScope orgScope,
                              BizProperties props, Clock clock, com.basira.biz.support.OrgStatus orgStatus, Outbound outbound,
                              DataClient data, com.basira.biz.rule.FactLog factLog,
                              com.basira.biz.track.TrackFeatureStore trackFeatures,
                              com.basira.biz.corroboration.CorroborationWatch corroborationWatch) {
        TrackService t = new TrackService(jdbc, tx, rules, alerts, orgScope, props, clock, orgStatus, outbound);
        t.setFactLog(factLog);
        t.setFeatureStore(trackFeatures);
        t.setCorroborationWatch(corroborationWatch);
        outbound.register(t.segmentTask(data));
        return t;
    }

    // ---------------------------------------------------------------- 研判、合并、报告、公共图谱

    @Bean
    AssessmentService assessmentService(JdbcTemplate jdbc, TransactionTemplate tx, DataClient data, ApprovalEngine approvals,
                                        Outbound outbound, BizProperties props, Clock clock) {
        AssessmentService s = new AssessmentService(jdbc, tx, data, approvals, outbound, props, clock);
        outbound.register(s.promoteTask());
        outbound.setEffectListener(approvals::effectSettled); // 审批执行状态（评审 Z26）
        return s;
    }

    @Bean
    ApprovalHandler assessmentVerifyHandler(AssessmentService s) {
        return s.verifyHandler();
    }

    @Bean
    ApprovalHandler relationVerifyHandler(AssessmentService s) {
        return s.relationHandler();
    }

    @Bean
    MergeService mergeService(JdbcTemplate jdbc, DataClient data, ApprovalEngine approvals, Outbound outbound, Clock clock,
                              OntologyService ontology) {
        MergeService m = new MergeService(jdbc, data, approvals, outbound, clock);
        m.setOntology(ontology);
        outbound.register(m.mergeTask());
        outbound.register(m.linkTask());
        return m;
    }

    @Bean
    com.basira.biz.assessment.AssetCorrectionService assetCorrectionService(DataClient data, ApprovalEngine approvals, Outbound outbound) {
        com.basira.biz.assessment.AssetCorrectionService s = new com.basira.biz.assessment.AssetCorrectionService(data, approvals, outbound);
        outbound.register(s.correctTask());
        return s;
    }

    @Bean
    com.basira.biz.assessment.DemoteService demoteService(DataClient data, ApprovalEngine approvals, Outbound outbound) {
        com.basira.biz.assessment.DemoteService s = new com.basira.biz.assessment.DemoteService(data, approvals, outbound);
        outbound.register(s.demoteTask());
        return s;
    }

    @Bean
    com.basira.biz.assessment.SplitService splitService(DataClient data, ApprovalEngine approvals, Outbound outbound) {
        com.basira.biz.assessment.SplitService s = new com.basira.biz.assessment.SplitService(data, approvals, outbound);
        outbound.register(s.splitTask());
        return s;
    }

    @Bean
    @ConditionalOnMissingBean
    PdfRenderer pdfRenderer(BizProperties props) {
        return new PdfRenderer(props.pdfFonts());
    }

    @Bean
    ReportService reportService(JdbcTemplate jdbc, ApprovalEngine approvals, DataClient data, NtfClient ntf, AlertService alerts,
                                EventPublisher events, Outbound outbound, PdfRenderer pdf, ObjectMapper json, Clock clock,
                                BizProperties props, Directory directory) {
        ReportService s = new ReportService(jdbc, approvals, data, ntf, alerts, events, outbound, pdf, json, clock);
        s.setReportZone(java.time.ZoneId.of(props.getReportZone()));
        s.setDirectory(directory);
        return s;
    }

    @Bean
    ApprovalHandler reportPublishHandler(ReportService s) {
        return s.publishHandler();
    }

    @Bean
    ApprovalHandler reportCrossOrgHandler(ReportService s) {
        return s.crossOrgHandler();
    }

    @Bean
    PublicGraphService publicGraphService(JdbcTemplate jdbc, DataClient data, EventPublisher events, OrgScope orgScope, Clock clock) {
        return new PublicGraphService(jdbc, data, events, orgScope, clock);
    }

    // ---------------------------------------------------------------- 事件、定时任务

    @Bean
    EventIntake eventIntake(IdempotentConsumer consumer, FusionService fusion, TrackService tracks, AssessmentService assessments,
                            WatchIndex watch, OntologyService ontology, OrgScope orgScope, ObjectMapper json,
                            com.basira.biz.support.OrgStatus orgStatus, com.basira.biz.rule.GraphPatternRules graphRules,
                            Outbound outbound, com.basira.biz.rule.RiskScorer risk) {
        EventIntake e = new EventIntake(consumer, fusion, tracks, assessments, watch, ontology, orgScope, json, orgStatus);
        e.setGraphRules(graphRules);
        e.setRiskScorer(risk);
        e.setOutbound(outbound);
        return e;
    }

    @Bean
    com.basira.biz.support.OrgStatus orgStatus(JdbcTemplate jdbc, Clock clock, BizProperties props) {
        return new com.basira.biz.support.OrgStatus(jdbc, clock, props.getWatchRefresh());
    }

    @Bean
    @ConditionalOnProperty(prefix = "biz", name = "scheduler", havingValue = "true", matchIfMissing = true)
    Maintenance maintenance(JdbcTemplate jdbc, TransactionTemplate tx, OrgScope orgScope, Outbound outbound, ApprovalEngine approvals,
                            AlertService alerts, Clock clock, com.basira.biz.rule.FactLog factLog,
                            com.basira.biz.track.TrackFeatureStore trackFeatures,
                            com.basira.biz.corroboration.CorroborationWatch corroborationWatch) {
        Maintenance m = new Maintenance(jdbc, tx, orgScope, outbound, approvals, alerts, clock);
        m.setFactLog(factLog);
        m.setTrackFeatures(trackFeatures);
        m.setCorroborationWatch(corroborationWatch);
        return m;
    }
}
