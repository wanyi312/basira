package com.basira.ntf.web;

import com.basira.ntf.delivery.DeliveryService;
import com.basira.sdk.web.ApiResponse;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class DeliveryController {

    private final DeliveryService deliveries;

    public DeliveryController(DeliveryService deliveries) {
        this.deliveries = deliveries;
    }

    /** 回执统计：报告作者，或有 ntf.delivery:read-stats 的人。 */
    @GetMapping("/deliveries")
    public ApiResponse<Map<String, Object>> stats(@RequestParam("report_id") String reportId) {
        return ApiResponse.ok(deliveries.stats(MessageController.self(), reportId));
    }

    /** 本人对某份报告的交付记录（用于回执）；没有交付给本人时 data 为空。 */
    @GetMapping("/deliveries/mine")
    public ApiResponse<Map<String, Object>> mine(@RequestParam("report_id") String reportId) {
        return ApiResponse.ok(deliveries.mine(MessageController.self().actorId(), reportId));
    }

    @PostMapping("/deliveries/{id}/read")
    public ApiResponse<Map<String, Object>> read(@PathVariable String id) {
        return ApiResponse.ok(deliveries.markRead(MessageController.self().actorId(), id));
    }

    @PostMapping("/deliveries/{id}/ack")
    public ApiResponse<Map<String, Object>> ack(@PathVariable String id) {
        return ApiResponse.ok(deliveries.acknowledge(MessageController.self().actorId(), id));
    }
}
