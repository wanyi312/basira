package com.basira.data.event;

import com.basira.data.ontology.OntologyStore;
import com.basira.data.track.TrackStore;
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
 * 消费的事件：{@code source.track.batch}（写入航迹点）、{@code biz.ontology.published}（拉取新版本本体）、
 * {@code biz.report.published/revoked}（报告进入、退出知识库）、{@code iam.org.archived}（组织数据只读、删除投影）、
 * {@code task.status-changed}（模型引擎的处理作业：素材状态改为处理中、处理失败）。
 * 每条消息只处理一次（SDK 幂等消费），在“本服务身份 + 消息头中的组织”的上下文和事务中执行。
 */
public class EventIntake {

    public static final String CONSUMER = "data";
    private static final Logger log = LoggerFactory.getLogger(EventIntake.class);

    private final IdempotentConsumer consumer;
    private final TrackStore tracks;
    private final OntologyStore ontology;
    private final ObjectMapper json;

    private com.basira.data.kb.KnowledgeService kb;
    private com.basira.data.ontology.BizClient biz;
    private com.basira.data.support.OrgArchive orgArchive;
    private com.basira.data.support.OrgScope orgScope;

    public void setKnowledge(com.basira.data.kb.KnowledgeService kb, com.basira.data.ontology.BizClient biz,
                             com.basira.data.support.OrgArchive orgArchive, com.basira.data.support.OrgScope orgScope) {
        this.kb = kb;
        this.biz = biz;
        this.orgArchive = orgArchive;
        this.orgScope = orgScope;
    }

    private com.basira.data.asset.AssetService assets;

    public void setAssets(com.basira.data.asset.AssetService assets) {
        this.assets = assets;
    }

    public EventIntake(IdempotentConsumer consumer, TrackStore tracks, OntologyStore ontology, ObjectMapper json) {
        this.consumer = consumer;
        this.tracks = tracks;
        this.ontology = ontology;
        this.json = json;
    }

    /** @return 是否执行了处理 */
    public boolean handle(Map<String, String> headers, String payload) {
        EventEnvelope env;
        try {
            env = json.readValue(payload, EventEnvelope.class);
        } catch (Exception e) {
            throw new IllegalArgumentException("Malformed event payload", e);
        }
        if (headers.get("org_id") != null && !headers.get("org_id").equals(env.orgId())) {
            throw new IllegalArgumentException("Event org_id does not match message header: " + env.eventId());
        }
        return switch (env.type()) {
            case "source.track.batch" -> {
                // 航迹点只接受信源服务发出的公共数据
                if (!"basira-source".equals(env.producer()) || !Orgs.PUBLIC.equals(env.orgId())) {
                    throw new IllegalArgumentException("Unexpected track batch producer/org: " + env.eventId());
                }
                // 只参与规则判断的点（archive=false，态势全球航迹）不保存；整批都是时不记消费记录，直接跳过
                Map<String, Object> kept = archived(env.data());
                if (kept == null) {
                    yield false;
                }
                yield consumer.consume(CONSUMER, headers, ctx -> trackBatch(kept));
            }
            case "biz.ontology.published" -> {
                Object v = env.data().get("version");
                Integer version = v instanceof Number n ? n.intValue() : null;
                // 拉取在事务外进行：消费记录先提交，拉取失败时下次写入前会再取最新版本
                boolean first = consumer.consume(CONSUMER, headers, ctx -> { });
                if (first) {
                    ontology.refresh(version);
                }
                yield first;
            }
            case "biz.report.published" -> {
                if (!"basira-biz".equals(env.producer()) || kb == null) {
                    yield false;
                }
                String reportId = String.valueOf(env.data().get("report_id"));
                // 拉取正文在事务之外（失败时抛出，消息重试）；写入与消费记录在同一事务中
                Map<String, Object> report = orgScope.call(env.orgId(), () -> biz.reportText(reportId));
                yield consumer.consume(CONSUMER, headers, ctx -> kb.saveReport(reportId, report));
            }
            case "biz.report.revoked" -> {
                if (!"basira-biz".equals(env.producer()) || kb == null) {
                    yield false;
                }
                String reportId = String.valueOf(env.data().get("report_id"));
                yield consumer.consume(CONSUMER, headers, ctx -> kb.revokeReport(reportId));
            }
            case "iam.org.archived" -> {
                if (!"basira-iam".equals(env.producer()) || orgArchive == null) {
                    throw new IllegalArgumentException("Unexpected org archive producer: " + env.eventId());
                }
                // 处理是幂等的：先处理再记录消费
                orgArchive.archive(String.valueOf(env.data().get("org_id")));
                yield consumer.consume(CONSUMER, headers, ctx -> { });
            }
            case "task.status-changed" -> {
                // 只看模型引擎的处理作业；其他服务的任务进度与素材状态无关
                Map<String, Object> d = env.data();
                if (!"basira-model".equals(env.producer()) || !"model.pipeline".equals(d.get("type")) || assets == null
                        || d.get("asset_id") == null) {
                    yield false;
                }
                String assetId = String.valueOf(d.get("asset_id"));
                String status = String.valueOf(d.get("status"));
                String error = d.get("error_code") == null ? null : String.valueOf(d.get("error_code"));
                yield consumer.consume(CONSUMER, headers, ctx -> assets.jobStatus(assetId, status, error));
            }
            default -> {
                log.debug("Ignored event {} of type {}", env.eventId(), env.type());
                yield false;
            }
        };
    }

    /** 去掉 archive=false 的点；没有要保存的点时返回 null。 */
    static Map<String, Object> archived(Map<String, Object> data) {
        if (!(data.get("points") instanceof List<?> list)) {
            return data;
        }
        List<Object> keep = new ArrayList<>(list.size());
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> m && Boolean.FALSE.equals(m.get("archive")))) {
                keep.add(o);
            }
        }
        if (keep.isEmpty()) {
            return null;
        }
        if (keep.size() == list.size()) {
            return data;
        }
        Map<String, Object> out = new java.util.LinkedHashMap<>(data);
        out.put("points", keep);
        return out;
    }

    private void trackBatch(Map<String, Object> data) {
        String key = data.get("track_key") == null ? null : data.get("track_key").toString();
        String kind = data.get("track_kind") == null ? null : data.get("track_kind").toString();
        List<TrackStore.Point> points = new ArrayList<>();
        if (data.get("points") instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> m) {
                    TrackStore.Point p = TrackStore.parse(m, key, kind);
                    if (p != null) {
                        points.add(p);
                    }
                }
            }
        }
        tracks.insert(points);
    }
}
