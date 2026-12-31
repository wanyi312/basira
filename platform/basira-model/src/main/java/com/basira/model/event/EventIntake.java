package com.basira.model.event;

import com.basira.model.job.JobService;
import com.basira.model.ontology.OntologyStore;
import com.basira.sdk.event.EventEnvelope;
import com.basira.sdk.event.IdempotentConsumer;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 消费的事件（第 9 章）：{@code data.asset.stored}（创建入库作业）、{@code data.transcript.revised}（按人工修订的转写重新处理）、{@code data.asset.reclassified}、{@code data.asset.corrected}（未完成作业改用纠正后的密级、语种）、{@code biz.ontology.published}（拉取新版本本体）。
 * 每条消息只处理一次（SDK 幂等消费），在“本服务身份 + 消息头中的组织”的上下文和事务中执行。
 * {@code iam.org.created} 不需要消费：没有单独配置配额的组织使用默认配额。
 */
public class EventIntake {

    public static final String CONSUMER = "model";
    private static final Logger log = LoggerFactory.getLogger(EventIntake.class);

    private final IdempotentConsumer consumer;
    private final JobService jobs;
    private final OntologyStore ontology;
    private final ObjectMapper json;

    public EventIntake(IdempotentConsumer consumer, JobService jobs, OntologyStore ontology, ObjectMapper json) {
        this.consumer = consumer;
        this.jobs = jobs;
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
            case "data.asset.stored" -> {
                if (!"basira-data".equals(env.producer())) {
                    throw new IllegalArgumentException("Unexpected asset event producer: " + env.eventId());
                }
                yield consumer.consume(CONSUMER, headers, ctx -> jobs.ingest(env.data()));
            }
            case "data.transcript.revised" -> {
                if (!"basira-data".equals(env.producer())) {
                    throw new IllegalArgumentException("Unexpected transcript event producer: " + env.eventId());
                }
                yield consumer.consume(CONSUMER, headers, ctx -> jobs.transcriptRevised(env.data()));
            }
            case "data.asset.reclassified" -> {
                if (!"basira-data".equals(env.producer())) {
                    throw new IllegalArgumentException("Unexpected asset event producer: " + env.eventId());
                }
                yield consumer.consume(CONSUMER, headers, ctx -> jobs.assetReclassified(env.data()));
            }
            case "data.asset.corrected" -> {
                if (!"basira-data".equals(env.producer())) {
                    throw new IllegalArgumentException("Unexpected asset event producer: " + env.eventId());
                }
                yield consumer.consume(CONSUMER, headers, ctx -> jobs.assetCorrected(env.data()));
            }
            case "biz.ontology.published" -> {
                Object v = env.data().get("version");
                Integer version = v instanceof Number n ? n.intValue() : null;
                boolean first = consumer.consume(CONSUMER, headers, ctx -> { });
                if (first) {
                    ontology.refresh(version);
                }
                yield first;
            }
            default -> {
                log.debug("Ignored event {} of type {}", env.eventId(), env.type());
                yield false;
            }
        };
    }
}
