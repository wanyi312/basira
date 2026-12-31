package com.basira.biz.rule;

import com.basira.biz.alert.AlertRuleService;
import com.basira.biz.alert.AlertService;
import com.basira.biz.config.BizProperties;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 在当前组织中执行内容规则和印证规则（4.1）：满足条件后按窗口和阈值计数（{@link RuleWindow}），达到阈值时生成或合并告警。每条规则单独判断、单独写入，一条规则出错不影响其他规则。
 */
public class RuleRunner {

    private final AlertRuleService rules;
    private final AlertService alerts;
    private final TransactionTemplate tx;
    private final BizProperties props;

    private FactLog facts;
    private RuleWindow window;
    private RiskScorer risk;
    private RuleFailures failures;

    /** 规则执行失败记录（评审 Z58）。 */
    public void setFailures(RuleFailures failures) {
        this.failures = failures;
    }

    /** 风险分（doc/风险分制设计.md）：内容规则执行时一并计算素材的风险分。 */
    public void setRiskScorer(RiskScorer risk) {
        this.risk = risk;
    }

    /** 窗口计数（评审 Z54）；未设置时命中即触发（只用于单元测试）。 */
    public void setWindow(RuleWindow window) {
        this.window = window;
    }

    /** 事实日志（试运行用）。 */
    public void setFactLog(FactLog facts) {
        this.facts = facts;
    }

    public RuleRunner(AlertRuleService rules, AlertService alerts, TransactionTemplate tx, BizProperties props) {
        this.rules = rules;
        this.alerts = alerts;
        this.tx = tx;
        this.props = props;
    }

    /**
     * @param type        content、corroboration 或 graph_pattern
     * @param subjectKey  告警主体（去重用）
     * @param subjectName 告警标题中的主体名称
     * @return 命中的告警 ID
     */
    public List<String> run(String type, Map<String, Object> facts, String subjectKey, Map<String, Object> subject,
                            String subjectName, Map<String, Object> evidence, Instant at) {
        List<String> out = new ArrayList<>();
        if (this.facts != null) {
            this.facts.record(type, subjectKey, facts, at);
        }
        score(type, subjectKey, facts);
        for (AlertRuleService.Rule r : rules.published(type)) {
            runOne(r, type, facts, subjectKey, subject, subjectName, evidence, at).ifPresent(out::add);
        }
        return out;
    }

    /**
     * 执行一条规则。出错（异常、正则超时）时记录失败（评审 Z58），不影响其他规则；超时按未命中处理。
     */
    private java.util.Optional<String> runOne(AlertRuleService.Rule r, String type, Map<String, Object> facts, String subjectKey,
                                              Map<String, Object> subject, String subjectName, Map<String, Object> evidence, Instant at) {
        try {
            RuleDef.takeTimeout();
            boolean hit = r.def().matches(facts, props.getRegexTimeoutMs());
            if (RuleDef.takeTimeout()) {
                fail(r, type, "TIMEOUT", subjectKey, "regex timeout (" + props.getRegexTimeoutMs() + " ms)", facts, subject, subjectName,
                        evidence, at);
            }
            if (!hit) {
                return java.util.Optional.empty();
            }
            // 同一主体在窗口内命中次数达到阈值才告警（与试运行相同的计算）
            return tx.execute(s -> window != null && !window.hit(r.def(), r.id(), subjectKey, List.of(at))
                    ? java.util.Optional.<String>empty()
                    : alerts.hit(r, subjectKey, subject, r.def().name() + "：" + subjectName, evidence, at));
        } catch (RuntimeException e) {
            org.slf4j.LoggerFactory.getLogger(RuleRunner.class).error("Rule {} on {} failed: {}", r.id(), subjectKey, e.toString());
            fail(r, type, "ERROR", subjectKey, e.toString(), facts, subject, subjectName, evidence, at);
            return java.util.Optional.empty();
        }
    }

    private void fail(AlertRuleService.Rule r, String type, String kind, String subjectKey, String error, Map<String, Object> facts,
                      Map<String, Object> subject, String subjectName, Map<String, Object> evidence, Instant at) {
        if (failures == null) {
            return;
        }
        Map<String, Object> in = new java.util.LinkedHashMap<>();
        in.put("facts", facts);
        in.put("subject", subject);
        in.put("subject_name", subjectName);
        in.put("evidence", evidence);
        in.put("at", at.toString());
        failures.record(new RuleFailures.AlertRuleRef(r.id(), r.def().name()), type, kind, subjectKey, error, in);
    }

    /**
     * 重试一条失败记录（评审 Z58）：按记录的输入重新执行该规则的当前发布版本。规则已停用或删除时只把记录标为已处理。
     * 重试再次失败时记录保持“未处理”，次数加一。
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> retry(String failureId) {
        if (failures == null) {
            throw new IllegalStateException("rule failures not configured");
        }
        Map<String, Object> f = tx.execute(s -> failures.claim(failureId));
        Map<String, Object> in = (Map<String, Object>) f.get("input");
        if (in == null || in.containsKey("truncated")) {
            throw new com.basira.sdk.core.error.BasiraException(com.basira.biz.domain.BizErrors.STATE,
                    com.basira.sdk.core.error.Msg.of("biz.rule-failure.not-retryable"));
        }
        String type = (String) f.get("rule_type");
        AlertRuleService.Rule rule = rules.published(type).stream().filter(x -> x.id().equals(f.get("rule_id"))).findFirst().orElse(null);
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("id", failureId);
        if (rule == null) {
            failures.resolve(failureId, "RETRIED");
            out.put("result", "RULE_GONE");
            return out;
        }
        Map<String, Object> facts = (Map<String, Object>) in.get("facts");
        String subjectKey = (String) f.get("subject_key");
        RuleDef.takeTimeout();
        java.util.Optional<String> alert;
        try {
            boolean hit = rule.def().matches(facts, props.getRegexTimeoutMs());
            if (RuleDef.takeTimeout()) {
                failures.record(new RuleFailures.AlertRuleRef(rule.id(), rule.def().name()), type, "TIMEOUT", subjectKey,
                        "regex timeout (retry)", in);
                out.put("result", "FAILED_AGAIN");
                return out;
            }
            Instant at = Instant.parse((String) in.get("at"));
            alert = !hit ? java.util.Optional.empty() : tx.execute(s -> window != null && !window.hit(rule.def(), rule.id(), subjectKey,
                    List.of(at)) ? java.util.Optional.<String>empty()
                    : alerts.hit(rule, subjectKey, (Map<String, Object>) in.get("subject"),
                            rule.def().name() + "：" + in.get("subject_name"), (Map<String, Object>) in.get("evidence"), at));
        } catch (RuntimeException e) {
            failures.record(new RuleFailures.AlertRuleRef(rule.id(), rule.def().name()), type, "ERROR", subjectKey, e.toString(), in);
            out.put("result", "FAILED_AGAIN");
            out.put("error", e.toString());
            return out;
        }
        failures.resolve(failureId, "RETRIED");
        out.put("result", alert.isPresent() ? "ALERTED" : "NO_MATCH");
        alert.ifPresent(a -> out.put("alert_id", a));
        return out;
    }

    /** 只计算风险分、不产生告警（公共素材在没有关注它的组织中打分）。也记录规则事实，规则变化后可以重新计算。 */
    public void scoreOnly(String type, Map<String, Object> facts, String subjectKey, Instant at) {
        if (this.facts != null) {
            this.facts.record(type, subjectKey, facts, at);
        }
        score(type, subjectKey, facts);
    }

    private void score(String type, String subjectKey, Map<String, Object> facts) {
        if (risk == null || !"content".equals(type) || !subjectKey.startsWith("asset:")) {
            return;
        }
        try {
            risk.score(subjectKey.substring("asset:".length()), facts);
        } catch (RuntimeException e) {
            // 打分失败不影响告警
            org.slf4j.LoggerFactory.getLogger(RuleRunner.class).warn("Risk score of {} failed: {}", subjectKey, e.toString());
        }
    }
}
