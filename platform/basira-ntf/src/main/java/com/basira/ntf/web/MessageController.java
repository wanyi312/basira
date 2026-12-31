package com.basira.ntf.web;

import com.basira.ntf.message.MessageService;
import com.basira.ntf.pref.PreferenceService;
import com.basira.ntf.push.Pusher;
import com.basira.ntf.support.Access;
import com.basira.ntf.todo.TodoService;
import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.web.ApiResponse;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 我的消息、待办、计数。代管会话看不到这些（代管人员不处理目标组织的待办）。 */
@RestController
public class MessageController {

    private final MessageService messages;
    private final TodoService todos;
    private final PreferenceService preferences;
    private final Pusher pusher;

    public MessageController(MessageService messages, TodoService todos, PreferenceService preferences, Pusher pusher) {
        this.messages = messages;
        this.todos = todos;
        this.preferences = preferences;
        this.pusher = pusher;
    }

    @GetMapping("/messages")
    public ApiResponse<List<Map<String, Object>>> list(@RequestParam(required = false) Boolean unread,
                                                       @RequestParam(required = false) String category,
                                                       @RequestParam(required = false) Instant before,
                                                       @RequestParam(defaultValue = "50") int limit) {
        BasiraContext ctx = self();
        return ApiResponse.ok(messages.list(ctx.actorId(), preferences.of(ctx.actorId()).locale(),
                Boolean.TRUE.equals(unread), category, before, limit));
    }

    @PostMapping("/messages/{id}/read")
    public ApiResponse<Void> read(@PathVariable String id) {
        messages.markRead(self().actorId(), id);
        return ApiResponse.ok(null);
    }

    @PostMapping("/messages:read-all")
    public ApiResponse<Map<String, Integer>> readAll() {
        return ApiResponse.ok(Map.of("updated", messages.markAllRead(self().actorId())));
    }

    @GetMapping("/todos")
    public ApiResponse<List<Map<String, Object>>> todos(@RequestParam(required = false) String status,
                                                        @RequestParam(defaultValue = "100") int limit) {
        return ApiResponse.ok(todos.list(self().actorId(), status, limit));
    }

    @GetMapping("/counters")
    public ApiResponse<Map<String, Object>> counters() {
        String me = self().actorId();
        return ApiResponse.ok(pusher.counters(Set.of(me)).get(0).payload());
    }

    static BasiraContext self() {
        BasiraContext ctx = Access.requireMessageRead();
        if (ctx.isDelegated()) {
            throw new com.basira.sdk.core.error.BasiraException(com.basira.sdk.core.error.SdkErrors.PERMISSION_DENIED);
        }
        return ctx;
    }
}
