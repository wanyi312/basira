package com.basira.biz.approval;

import java.util.Map;

/**
 * 审批结果回调（7.5）：在审批操作的同一个事务中、以审批所属组织的上下文执行，操作人为最后一位审批人。
 * 需要调用其他服务的动作写入 {@code biz_outbound} 异步执行，不在审批事务中同步调用。
 */
public interface ApprovalHandler {

    record Context(String approvalId, String orgId, String bizType, String bizId, int bizVersion, Map<String, Object> payload,
                   String submitterId, String actorId, String title) {
    }

    String bizType();

    /**
     * 最后一位审批人同意、审批即将通过时调用（同一事务）。抛出 {@link com.basira.sdk.core.error.BasiraException}
     * 拒绝这次同意，审批保持进行中；审批人可以退回。默认不检查。
     */
    default void beforeApprove(Context ctx) {
    }

    /**
     * 审批人看到的审批对象（审批即知悉，决策 3）：提交人、审批任务的候选人和处理人都能看，不论平时能否读取该对象。
     * 返回 null 表示该类型没有专门的视图（审批详情中只给链接）。
     */
    default Map<String, Object> view(Context ctx) {
        return null;
    }

    /**
     * 审批人同意时随同意一起提交的决定（如结论审批中逐条勾选要提升的依据，决策 2 方案 C）。校验并返回规范化后的决定，
     * 保存在审批载荷的 {@code decision} 中，{@link #onApproved} 从 {@code payload.decision} 读取；多个节点时以最后一次为准。
     * 不接受决定的审批类型收到决定时报错。默认不接受。
     */
    default Map<String, Object> decide(Context ctx, Map<String, Object> decision) {
        throw new com.basira.sdk.core.error.BasiraException(com.basira.biz.domain.BizErrors.BAD_REQUEST,
                com.basira.sdk.core.error.Msg.of("biz.field", "decision"));
    }

    void onApproved(Context ctx);

    void onRejected(Context ctx);

    default void onWithdrawn(Context ctx) {
        onRejected(ctx);
    }
}
