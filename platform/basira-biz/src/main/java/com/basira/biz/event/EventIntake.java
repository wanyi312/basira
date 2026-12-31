package com.basira.biz.event;

import com.basira.biz.assessment.AssessmentService;
import com.basira.biz.corroboration.CorroborationTasks;
import com.basira.biz.fusion.FusionService;
import com.basira.biz.ontology.OntologyService;
import com.basira.biz.support.OrgScope;
import com.basira.biz.track.TrackService;
import com.basira.biz.watch.WatchIndex;
import com.basira.sdk.context.Orgs;
import com.basira.sdk.event.EventEnvelope;
import com.basira.sdk.event.IdempotentConsumer;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 消费的事件（第 11 章）。
 * <ul>
 *   <li>{@code data.machine.stored}：融合（{@code biz_fusion} 保证同一素材、任务只融合一次；失败时抛出，由消息重试）。</li>
 *   <li>{@code data.graph.changed}：图谱模式规则；变化的关系登记重新印证（2.1，融合和强度写回自己产生的变化除外）。</li>
 *   <li>{@code data.assessment.basis-changed}：结论加上“依据已变化”标记。</li>
 *   <li>{@code source.track.batch}：航迹规则（只接受信源服务发出的公共数据）。</li>
 *   <li>{@code iam.org.disabled}：记录停用的组织，之后不再融合、不再分发公共素材、不再执行它的航迹规则。</li>
 *   <li>{@code biz.watchlist.changed}、{@code biz.ontology.published}、告警规则变化：刷新本实例的缓存。</li>
 * </ul>
 */
public class EventIntake {

    public static final String CONSUMER = "biz";
    private static final Logger log = LoggerFactory.getLogger(EventIntake.class);

    private final IdempotentConsumer consumer;
    private final FusionService fusion;
    private final TrackService tracks;
    private final AssessmentService assessments;
    private final WatchIndex watch;
    private final OntologyService ontology;
    private final OrgScope orgScope;
    private final ObjectMapper json;
    private final com.basira.biz.support.OrgStatus orgStatus;

    /** 一个图谱变化事件最多登记重新印证的关系数。 */
    static final int MAX_RECORROBORATE = 200;

    private com.basira.biz.rule.GraphPatternRules graphRules;
    private com.basira.biz.outbound.Outbound outbound;

    public void setGraphRules(com.basira.biz.rule.GraphPatternRules graphRules) {
        this.graphRules = graphRules;
    }

    private com.basira.biz.rule.RiskScorer risk;

    public void setRiskScorer(com.basira.biz.rule.RiskScorer risk) {
        this.risk = risk;
    }

    public void setOutbound(com.basira.biz.outbound.Outbound outbound) {
        this.outbound = outbound;
    }

    public EventIntake(IdempotentConsumer consumer, FusionService fusion, TrackService tracks, AssessmentService assessments,
                       WatchIndex watch, OntologyService ontology, OrgScope orgScope, ObjectMapper json,
                       com.basira.biz.support.OrgStatus orgStatus) {
        this.orgStatus = orgStatus;
        this.consumer = consumer;
        this.fusion = fusion;
        this.tracks = tracks;
        this.assessments = assessments;
        this.watch = watch;
        this.ontology = ontology;
        this.orgScope = orgScope;
        this.json = json;
    }

    public EventEnvelope parse(Map<String, String> headers, String payload) {
        EventEnvelope env;
        try {
            env = json.readValue(payload, EventEnvelope.class);
        } catch (Exception e) {
            throw new IllegalArgumentException("Malformed event payload", e);
        }
        if (headers.get("org_id") != null && !headers.get("org_id").equals(env.orgId())) {
            throw new IllegalArgumentException("Event org_id does not match message header: " + env.eventId());
        }
        return env;
    }

    /** @return 是否执行了处理 */
    public boolean handle(Map<String, String> headers, String payload) {
        EventEnvelope env = parse(headers, payload);
        Map<String, Object> d = env.data();
        return switch (env.type()) {
            case "data.machine.stored" -> {
                if (!"basira-data".equals(env.producer()) || d.get("asset_id") == null || d.get("task_id") == null) {
                    throw new IllegalArgumentException("Unexpected machine.stored event: " + env.eventId());
                }
                yield orgScope.call(env.orgId(), () -> fusion.fuse(d.get("asset_id").toString(), d.get("task_id").toString()));
            }
            case "data.graph.changed" -> {
                if (!"basira-data".equals(env.producer())) {
                    throw new IllegalArgumentException("Unexpected graph.changed producer: " + env.eventId());
                }
                yield consumer.consume(CONSUMER, headers, ctx -> {
                    if (graphRules != null) {
                        graphRules.onChange(d, env.occurredAt() == null ? java.time.Instant.now() : env.occurredAt());
                    }
                    recorroborate(d);
                });
            }
            case "data.assessment.basis-changed" -> consumer.consume(CONSUMER, headers,
                    ctx -> assessments.basisChanged(String.valueOf(d.get("assessment_id")), d.get("changed_objects")));
            case "source.track.batch" -> {
                if (!"basira-source".equals(env.producer()) || !Orgs.PUBLIC.equals(env.orgId())) {
                    throw new IllegalArgumentException("Unexpected track batch producer/org: " + env.eventId());
                }
                yield trackBatch(d) >= 0;
            }
            case "biz.watchlist.changed" -> {
                watch.invalidate();
                yield true;
            }
            case "biz.alert-rule.changed" -> {
                tracks.invalidate();
                // 内容规则发布、停用后按现在的规则重新计算本组织最近 7 天素材的风险分（doc/风险分制设计.md 第 4 节）
                if (risk == null || env.orgId() == null || Orgs.isReserved(env.orgId())) {
                    yield true;
                }
                yield consumer.consume(CONSUMER, headers, ctx -> orgScope.run(env.orgId(), risk::rescore));
            }
            case "iam.org.disabled" -> {
                if (!"basira-iam".equals(env.producer()) || d.get("org_id") == null) {
                    throw new IllegalArgumentException("Unexpected org.disabled event: " + env.eventId());
                }
                orgStatus.disable(d.get("org_id").toString());
                yield true;
            }
            case "biz.ontology.published" -> {
                ontology.reload();
                yield true;
            }
            default -> {
                log.debug("Ignored event {} of type {}", env.eventId(), env.type());
                yield false;
            }
        };
    }

    /**
     * 图谱变化后重新印证（2.1）：合并、拆分、手工修改、证据作废都可能改变关系的证据或两端实体，
     * 把事件中变化的关系登记到异步队列（与规则集发布后的重算是同一个任务），在消费事件的事务中登记。
     * 融合写入（融合时已印证本批关系）和强度写回（只改强度字段）产生的变化跳过。
     */
    private void recorroborate(Map<String, Object> d) {
        if (outbound == null || !(d.get("objects") instanceof List<?> objects)) {
            return;
        }
        String reason = d.get("reason") == null ? "" : d.get("reason").toString();
        if (reason.startsWith(FusionService.REASON_PREFIX) || reason.equals(CorroborationTasks.STRENGTH_REASON)) {
            return;
        }
        java.util.Set<String> ids = new java.util.LinkedHashSet<>();
        java.util.Set<String> entities = new java.util.LinkedHashSet<>();
        for (Object o : objects) {
            if (o instanceof Map<?, ?> m && "relation".equals(m.get("object_type")) && m.get("object_id") != null
                    && ids.size() < MAX_RECORROBORATE) {
                ids.add(m.get("object_id").toString());
            }
            // 实体坐标、识别码变了：它的关系由任务查出后重新印证（航迹锚点依赖这两项）
            if (o instanceof Map<?, ?> m && "entity".equals(m.get("object_type")) && Boolean.TRUE.equals(m.get("corroboration_inputs"))
                    && m.get("object_id") != null && entities.size() < MAX_RECORROBORATE) {
                entities.add(m.get("object_id").toString());
            }
        }
        if (!ids.isEmpty()) {
            outbound.enqueue("recorroborate", ids.iterator().next(), Map.of("relation_ids", List.copyOf(ids)));
        }
        if (!entities.isEmpty()) {
            outbound.enqueue("recorroborate", "entity:" + entities.iterator().next(), Map.of("entity_ids", List.copyOf(entities)));
        }
    }

    private int trackBatch(Map<String, Object> d) {
        String key = d.get("track_key") == null ? null : d.get("track_key").toString();
        String kind = d.get("track_kind") == null ? null : d.get("track_kind").toString();
        List<TrackService.Point> points = new ArrayList<>();
        if (d.get("points") instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> m) {
                    TrackService.Point p = TrackService.parse(m);
                    if (p != null) {
                        points.add(p);
                    }
                }
            }
        }
        return orgScope.call(Orgs.PUBLIC, () -> tracks.batch(key, kind, points));
    }
}
