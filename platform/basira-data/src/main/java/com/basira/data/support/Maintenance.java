package com.basira.data.support;

import com.basira.data.asset.AssetService;
import com.basira.data.ontology.OntologyStore;
import com.basira.data.track.TrackStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;

/** 定时任务：清理过期的上传登记、维护航迹分区、研判结论到期；启动时预取本体。多实例同时执行也是安全的。 */
public class Maintenance {

    private static final Logger log = LoggerFactory.getLogger(Maintenance.class);

    private final AssetService assets;
    private final TrackStore tracks;
    private final OntologyStore ontology;
    private final com.basira.data.graph.AssessmentService assessments;
    private final com.basira.data.config.DataProperties props;
    private final javax.sql.DataSource ds;

    public Maintenance(AssetService assets, TrackStore tracks, OntologyStore ontology,
                       com.basira.data.graph.AssessmentService assessments, com.basira.data.config.DataProperties props,
                       javax.sql.DataSource ds) {
        this.ds = ds;
        this.assets = assets;
        this.tracks = tracks;
        this.ontology = ontology;
        this.assessments = assessments;
        this.props = props;
    }

    private com.basira.data.projection.Projector projector;
    private com.basira.data.kb.KnowledgeService kb;
    private OrgArchive orgArchive;

    public void setKnowledge(com.basira.data.kb.KnowledgeService kb, OrgArchive orgArchive) {
        this.kb = kb;
        this.orgArchive = orgArchive;
    }

    /** 知识库段落向量（默认每 5 秒，每批 32 段；模型引擎不可用时跳过，失败的段落最多重试 5 次）。 */
    @Scheduled(fixedDelayString = "${data.kb.embed-interval:5000}", initialDelayString = "${data.kb.embed-interval:5000}")
    public void embedKnowledge() {
        if (kb == null || !props.getKb().isEmbed()) {
            return;
        }
        try {
            for (int i = 0; i < 20 && kb.embedPending(32) > 0; i++) {
                // 继续处理积压
            }
        } catch (RuntimeException e) {
            log.warn("Knowledge embedding run failed: {}", e.toString());
        }
    }

    /** 已归档组织（只读）：启动时和每分钟刷新。 */
    @Scheduled(fixedDelay = 60000, initialDelay = 0)
    public void refreshArchivedOrgs() {
        if (orgArchive == null) {
            return;
        }
        try {
            orgArchive.refresh();
        } catch (RuntimeException e) {
            log.warn("Refreshing archived organizations failed: {}", e.toString());
        }
    }

    public void setProjector(com.basira.data.projection.Projector projector) {
        this.projector = projector;
    }

    /** 投影：把登记的素材、实体、关系写入 Elasticsearch、Neo4j（默认每 2 秒；一批处理完立即取下一批）。 */
    @Scheduled(fixedDelayString = "${data.projection.interval:2000}", initialDelayString = "${data.projection.interval:2000}")
    public void project() {
        if (projector == null) {
            return;
        }
        try {
            for (int i = 0; i < 50 && projector.runOnce() > 0; i++) {
                // 继续处理积压
            }
        } catch (RuntimeException e) {
            log.warn("Projection run failed: {}", e.toString());
        }
    }

    /** 研判结论到期：到期前提醒作者，到期后标记为过期（默认每 10 分钟检查一次）。 */
    @Scheduled(fixedDelayString = "${data.assessment.sweep-interval:600000}", initialDelayString = "${data.assessment.sweep-interval:600000}")
    public void sweepAssessments() {
        alone("data-assessment-sweep", this::sweepAssessmentsNow);
    }

    private void sweepAssessmentsNow() {
        try {
            int[] n = assessments.sweepExpiry(props.getAssessment().getRemindAhead());
            if (n[0] + n[1] > 0) {
                log.info("Assessment expiry: {} reminded, {} expired", n[0], n[1]);
            }
            // 证据作废后：撤销证据归零的候选关系，再按指纹巡检结论依据（评审 Z33、Z34）
            int orphans = assessments.sweepOrphans(props.getAssessment().getVoidGrace());
            int alerted = assessments.sweepBasis(props.getAssessment().getVoidGrace());
            if (orphans + alerted > 0) {
                log.info("Basis sweep: {} orphan relation(s) revoked, {} assessment(s) notified", orphans, alerted);
            }
        } catch (RuntimeException e) {
            log.warn("Assessment expiry sweep failed: {}", e.toString());
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    public void warmUp() {
        try {
            tracks.maintain();
        } catch (RuntimeException e) {
            log.warn("Track partition maintenance failed: {}", e.toString());
        }
        ontology.refresh(null);
    }

    @Scheduled(fixedDelayString = "${data.upload.sweep-interval:60000}", initialDelayString = "${data.upload.sweep-interval:60000}")
    public void sweepUploads() {
        alone("data-upload-sweep", this::sweepUploadsNow);
    }

    private void sweepUploadsNow() {
        try {
            int n = assets.sweepExpired();
            if (n > 0) {
                log.info("Expired {} unfinished asset registrations", n);
            }
        } catch (RuntimeException e) {
            log.warn("Upload sweep failed: {}", e.toString());
        }
    }

    @Scheduled(cron = "${data.maintenance.cron:0 17 * * * *}")
    public void partitions() {
        try {
            alone("data-track-partitions", tracks::maintain);
        } catch (RuntimeException e) {
            log.warn("Track partition maintenance failed: {}", e.toString());
        }
    }

    /** 多副本时只由一个实例执行（评审 R8-P10）。 */
    private void alone(String job, Runnable task) {
        com.basira.sdk.data.ClusterLock.runAlone(ds, job, task);
    }
}
