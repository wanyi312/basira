package com.basira.model.web;

import com.basira.model.admin.AdminService;
import com.basira.model.domain.ModelErrors;
import com.basira.model.job.JobService;
import com.basira.sdk.context.Orgs;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import com.basira.model.pipeline.PipelineStore;
import com.basira.model.quota.QuotaService;
import com.basira.model.support.OrgScope;
import com.basira.sdk.audit.Audited;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.security.RequirePermission;
import com.basira.sdk.web.ApiResponse;
import java.util.List;
import java.util.Map;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 管理台（系统管理员，平台组织）。配置修改都记审计。 */
@RestController
public class AdminController {

    private final AdminService admin;
    private final PipelineStore pipelines;
    private final QuotaService quotas;
    private final OrgScope orgScope;
    private final TransactionTemplate tx;
    private final JobService jobs;

    public AdminController(AdminService admin, PipelineStore pipelines, QuotaService quotas, OrgScope orgScope,
                           TransactionTemplate tx, JobService jobs) {
        this.jobs = jobs;
        this.admin = admin;
        this.pipelines = pipelines;
        this.quotas = quotas;
        this.orgScope = orgScope;
        // 配额属于各组织：在目标组织的上下文中另开新事务（外层审计事务的连接属于平台组织）
        this.tx = new TransactionTemplate(tx.getTransactionManager());
        this.tx.setPropagationBehavior(TransactionTemplate.PROPAGATION_REQUIRES_NEW);
    }

    @RequirePermission("me.config:manage")
    @GetMapping("/admin/providers")
    public ApiResponse<List<Map<String, Object>>> providers() {
        return ApiResponse.ok(admin.providers());
    }

    @RequirePermission("me.config:manage")
    @PostMapping("/admin/providers")
    @Audited(action = "me.provider:create", objectType = "provider", objectId = "#result.data['id']", sensitive = true)
    public ApiResponse<Map<String, Object>> createProvider(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(admin.createProvider(body));
    }

    @RequirePermission("me.config:manage")
    @PutMapping("/admin/providers/{id}")
    @Audited(action = "me.provider:update", objectType = "provider", objectId = "#id", sensitive = true)
    public ApiResponse<Map<String, Object>> updateProvider(@PathVariable String id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(admin.updateProvider(id, body));
    }

    @RequirePermission("me.config:manage")
    @GetMapping("/admin/capabilities")
    public ApiResponse<List<Map<String, Object>>> capabilities() {
        return ApiResponse.ok(admin.capabilities());
    }

    @RequirePermission("me.external:allow")
    @PutMapping("/admin/capabilities/{capability}")
    @Audited(action = "me.external:allow", objectType = "capability", objectId = "#capability", sensitive = true)
    public ApiResponse<Map<String, Object>> setExternal(@PathVariable String capability, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(admin.setExternalPublic(capability, body));
    }

    @RequirePermission("me.config:manage")
    @GetMapping("/admin/prompts")
    public ApiResponse<List<Map<String, Object>>> prompts() {
        return ApiResponse.ok(admin.prompts());
    }

    @RequirePermission("me.config:manage")
    @PostMapping("/admin/prompts")
    @Audited(action = "me.prompt:create", objectType = "prompt", objectId = "#result.data['id']")
    public ApiResponse<Map<String, Object>> createPrompt(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(admin.createPrompt(body));
    }

    @RequirePermission("me.config:manage")
    @PostMapping("/admin/prompts/{id}/publish")
    @Audited(action = "me.prompt:publish", objectType = "prompt", objectId = "#id")
    public ApiResponse<Map<String, Object>> publishPrompt(@PathVariable String id) {
        return ApiResponse.ok(admin.publishPrompt(id));
    }

    @RequirePermission("me.config:manage")
    @PostMapping("/admin/prompts/{id}/retire")
    @Audited(action = "me.prompt:retire", objectType = "prompt", objectId = "#id")
    public ApiResponse<Map<String, Object>> retirePrompt(@PathVariable String id) {
        return ApiResponse.ok(admin.retirePrompt(id));
    }

    @RequirePermission("me.config:manage")
    @GetMapping("/admin/pipelines")
    public ApiResponse<List<Map<String, Object>>> pipelines() {
        return ApiResponse.ok(pipelines.list());
    }

    @RequirePermission("me.config:manage")
    @PostMapping("/admin/pipelines")
    @Audited(action = "me.pipeline:create", objectType = "pipeline", objectId = "#result.data['id']")
    public ApiResponse<Map<String, Object>> createPipeline(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(pipelines.create(body, ContextHolder.require().actorId()));
    }

    @RequirePermission("me.config:manage")
    @PostMapping("/admin/pipelines/{id}/publish")
    @Audited(action = "me.pipeline:publish", objectType = "pipeline", objectId = "#id")
    public ApiResponse<Map<String, Object>> publishPipeline(@PathVariable String id) {
        return ApiResponse.ok(pipelines.publish(id));
    }

    @RequirePermission("me.config:manage")
    @PostMapping("/admin/pipelines/{id}/retire")
    @Audited(action = "me.pipeline:retire", objectType = "pipeline", objectId = "#id")
    public ApiResponse<Map<String, Object>> retirePipeline(@PathVariable String id) {
        return ApiResponse.ok(pipelines.retire(id));
    }

    /**
     * 重新处理公共素材（公共信源采集的新闻等入库时自动处理一次；处理逻辑改进后由平台管理员重跑）。
     * 请求：{@code asset_ids}（最多 500 个），或 {@code since}（ISO 时间，此后入库的）加 {@code source_type}（默认 news）、
     * {@code limit}（默认 200，最多 500）。每项在公共组织的上下文中单独建作业，不能处理的列入 skipped。
     */
    @RequirePermission("me.config:manage")
    @PostMapping("/admin/public-assets:reprocess")
    @Audited(action = "me.job:reprocess", objectType = "org", objectId = "'PUBLIC'")
    public ApiResponse<Map<String, Object>> reprocessPublic(@RequestBody Map<String, Object> body) {
        String actor = ContextHolder.require().actorId();
        List<String> ids;
        if (body.get("asset_ids") instanceof List<?> l) {
            if (l.isEmpty() || l.size() > MAX_PUBLIC_REPROCESS) {
                throw bad("asset_ids");
            }
            ids = l.stream().map(String::valueOf).distinct().toList();
        } else {
            java.time.Instant since;
            try {
                since = java.time.Instant.parse(String.valueOf(body.get("since")));
            } catch (RuntimeException e) {
                throw bad("since");
            }
            String type = body.get("source_type") instanceof String t ? t : "news";
            if (!java.util.Set.of("news", "osint", "search").contains(type)) {
                throw bad("source_type");
            }
            int limit = body.get("limit") instanceof Number n ? n.intValue() : 200;
            if (limit < 1 || limit > MAX_PUBLIC_REPROCESS) {
                throw bad("limit");
            }
            ids = orgScope.call(Orgs.PUBLIC, () -> tx.execute(s -> jobs.publicAssets(type, since, limit)));
        }
        List<String> created = new java.util.ArrayList<>();
        List<Map<String, Object>> skipped = new java.util.ArrayList<>();
        for (String id : ids) {
            try {
                created.add(orgScope.call(Orgs.PUBLIC, () -> tx.execute(s -> jobs.reprocessPublic(id, actor))));
            } catch (BasiraException e) {
                skipped.add(Map.of("asset_id", id, "code", e.errorCode().code()));
            }
        }
        return ApiResponse.ok(Map.of("jobs", created, "skipped", skipped));
    }

    private static final int MAX_PUBLIC_REPROCESS = 500;

    private static BasiraException bad(String field) {
        return new BasiraException(ModelErrors.BAD_REQUEST, Msg.of("me.field", field));
    }

    /** 配额属于各组织（行级安全），在目标组织的上下文中读写。 */
    @RequirePermission("me.quota:manage")
    @GetMapping("/admin/quotas")
    public ApiResponse<List<Map<String, Object>>> quotas(@RequestParam("org_id") String orgId) {
        return ApiResponse.ok(orgScope.call(orgId, () -> tx.execute(s -> quotas.list())));
    }

    @RequirePermission("me.quota:manage")
    @PutMapping("/admin/quotas/{orgId}/{capability}")
    @Audited(action = "me.quota:update", objectType = "org", objectId = "#orgId", sensitive = true)
    public ApiResponse<Map<String, Object>> putQuota(@PathVariable String orgId, @PathVariable String capability,
                                                     @RequestBody Map<String, Object> body) {
        String actor = ContextHolder.require().actorId();
        return ApiResponse.ok(orgScope.call(orgId, () -> tx.execute(s -> quotas.put(orgId, capability, body, actor))));
    }

    @RequirePermission("me.config:manage")
    @GetMapping("/admin/usage")
    public ApiResponse<List<Map<String, Object>>> usage(@RequestParam(required = false) String from,
                                                        @RequestParam(required = false) String to) {
        return ApiResponse.ok(admin.usage(from, to));
    }

    /** 容量：各提供方的并发与限流状态、各能力因繁忙排队的步骤（4.5）。 */
    @RequirePermission("me.config:manage")
    @GetMapping("/admin/capacity")
    public ApiResponse<Map<String, Object>> capacity() {
        return ApiResponse.ok(admin.capacity());
    }

    /** 凭据列表（名称、指纹、来源、引用的提供方），不含凭据本身。 */
    @RequirePermission("me.config:manage")
    @GetMapping("/admin/credentials")
    public ApiResponse<List<Map<String, Object>>> credentials() {
        return ApiResponse.ok(admin.credentials());
    }

    /** 录入或替换（轮换）凭据：{@code {secret}}。只能写入，不能读出；审计只记名称。 */
    @RequirePermission("me.config:manage")
    @PutMapping("/admin/credentials/{name}")
    @Audited(action = "me.credential:put", objectType = "credential", objectId = "#name", sensitive = true)
    public ApiResponse<Map<String, Object>> putCredential(@PathVariable String name, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(admin.putCredential(name, body));
    }

    /** 删除管理台录入的凭据（仍有启用的提供方引用时不能删除）。 */
    @RequirePermission("me.config:manage")
    @DeleteMapping("/admin/credentials/{name}")
    @Audited(action = "me.credential:delete", objectType = "credential", objectId = "#name", sensitive = true)
    public ApiResponse<Map<String, Object>> deleteCredential(@PathVariable String name) {
        return ApiResponse.ok(admin.deleteCredential(name));
    }

    @RequirePermission("me.config:manage")
    @GetMapping("/admin/health")
    public ApiResponse<Map<String, Object>> health() {
        return ApiResponse.ok(admin.health());
    }
}
