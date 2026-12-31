package com.basira.biz.web;

import com.basira.biz.client.UserForwarder;
import com.basira.biz.config.BizProperties;
import com.basira.biz.report.ReportService;
import com.basira.sdk.security.RequirePermission;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

/**
 * 问答、报告起草：以用户本人的令牌转发给模型引擎（SSE，第 8 章 / 模型引擎第 5 章）。模型引擎再以同一令牌检索数据/知识服务，
 * 只能看到本组织和公共的数据。报告起草的资料由本服务按报告中引用的对象确定。
 */
@RestController
public class CopilotController {

    static final Duration STREAM_TIMEOUT = Duration.ofSeconds(120);
    static final Duration READ_TIMEOUT = Duration.ofSeconds(10);

    private final UserForwarder forwarder;
    private final ReportService reports;
    private final BizProperties props;
    private final ObjectMapper json;

    public CopilotController(UserForwarder forwarder, ReportService reports, BizProperties props, ObjectMapper json) {
        this.forwarder = forwarder;
        this.reports = reports;
        this.props = props;
        this.json = json;
    }

    @RequirePermission("biz.workbench:read")
    @PostMapping("/copilot")
    public ResponseEntity<StreamingResponseBody> ask(@RequestBody Map<String, Object> body) throws JsonProcessingException {
        return forwarder.stream(props.getModelUri(), "/v1/copilot", json.writeValueAsBytes(body), STREAM_TIMEOUT);
    }

    @RequirePermission("biz.workbench:read")
    @GetMapping("/copilot/sessions")
    public ResponseEntity<byte[]> sessions() {
        return forwarder.forward(props.getModelUri(), "GET", "/v1/copilot/sessions", null, READ_TIMEOUT);
    }

    @RequirePermission("biz.workbench:read")
    @GetMapping("/copilot/sessions/{id}")
    public ResponseEntity<byte[]> session(@PathVariable String id) {
        if (!id.matches("[A-Za-z0-9_-]{1,40}")) {
            throw com.basira.biz.support.Json.bad("id");
        }
        return forwarder.forward(props.getModelUri(), "GET", "/v1/copilot/sessions/" + id, null, READ_TIMEOUT);
    }

    /**
     * 起草报告的一个章节：{@code section_key}、{@code instructions}（可选）、{@code language}、{@code objects}（可选，
     * 不填时用该章节引用的对象，章节没有引用时用整份报告引用的对象）。只有草稿状态的报告可以起草。
     */
    @RequirePermission(ReportService.EDIT)
    @PostMapping("/reports/{id}/draft")
    public ResponseEntity<StreamingResponseBody> draft(@PathVariable String id, @RequestBody Map<String, Object> body)
            throws JsonProcessingException {
        Map<String, Object> request = reports.draftRequest(id, body);
        return forwarder.stream(props.getModelUri(), "/v1/draft", json.writeValueAsBytes(request), STREAM_TIMEOUT);
    }
}
