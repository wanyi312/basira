package com.basira.ntf.web;

import com.basira.ntf.message.TemplateStore;
import com.basira.ntf.pref.PreferenceService;
import com.basira.ntf.reconcile.Reconciler;
import com.basira.sdk.audit.Audited;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.security.RequirePermission;
import com.basira.sdk.web.ApiResponse;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 通知偏好（本人）、消息模板和对账结果（系统管理员）。 */
@RestController
public class PreferenceController {

    public record Preferences(String locale, List<String> muted, Map<String, String> quietHours) {
    }

    public record TemplateUpdate(String category, String locale, String title, String summary) {
    }

    private final PreferenceService preferences;
    private final TemplateStore templates;
    private final Reconciler reconciler;

    public PreferenceController(PreferenceService preferences, TemplateStore templates, Reconciler reconciler) {
        this.preferences = preferences;
        this.templates = templates;
        this.reconciler = reconciler;
    }

    @GetMapping("/me/preferences")
    public ApiResponse<Map<String, Object>> get() {
        return ApiResponse.ok(preferences.view(MessageController.self().actorId()));
    }

    @PutMapping("/me/preferences")
    public ApiResponse<Map<String, Object>> put(@RequestBody Preferences p) {
        return ApiResponse.ok(preferences.update(MessageController.self(), p.locale(), p.muted(), p.quietHours()));
    }

    @GetMapping("/admin/templates")
    @RequirePermission("ntf.template:manage")
    public ApiResponse<List<Map<String, Object>>> templates() {
        return ApiResponse.ok(templates.list());
    }

    /** title 为空表示恢复默认模板。 */
    @PutMapping("/admin/templates")
    @RequirePermission("ntf.template:manage")
    @Audited(action = "ntf.template:manage", objectType = "template", objectId = "#t.category() + ':' + #t.locale()")
    public ApiResponse<List<Map<String, Object>>> putTemplate(@RequestBody TemplateUpdate t) {
        templates.put(t.category(), t.locale(), t.title(), t.summary(), ContextHolder.require().actorId());
        return ApiResponse.ok(templates.list());
    }

    @GetMapping("/admin/reconcile")
    @RequirePermission("ntf.reconcile:read")
    public ApiResponse<List<Map<String, Object>>> reconcile(@RequestParam(defaultValue = "50") int limit) {
        return ApiResponse.ok(reconciler.recent(limit));
    }
}
