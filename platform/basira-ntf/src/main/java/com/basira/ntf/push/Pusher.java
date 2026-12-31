package com.basira.ntf.push;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 业务代码使用的推送入口：在事务提交后才推送（回滚的消息不会被推出去）。
 * 计数器（未读数、待办数）在提交前、同一个连接上计算（包含本事务的修改），提交后推送；同一事务中多次请求只算一次。
 */
@Component
public class Pusher {

    public record Push(String accountId, Map<String, Object> payload) {
    }

    private final PushBus bus;
    private final JdbcTemplate jdbc;

    public Pusher(PushBus bus, JdbcTemplate jdbc) {
        this.bus = bus;
        this.jdbc = jdbc;
    }

    private final class Batch implements TransactionSynchronization {
        final List<BusMessage.Target> pushes = new ArrayList<>();
        final Set<String> counterAccounts = new LinkedHashSet<>();
        final List<BusMessage> others = new ArrayList<>();

        @Override
        public void beforeCommit(boolean readOnly) {
            pushes.addAll(counters(counterAccounts));
        }

        @Override
        public void afterCommit() {
            Pusher.this.publish(pushes, others);
        }

        Pusher owner() {
            return Pusher.this;
        }
    }

    public void afterCommit(List<Push> pushes) {
        Batch b = batch();
        List<BusMessage.Target> targets = pushes.stream().map(p -> new BusMessage.Target(p.accountId(), p.payload())).toList();
        if (b == null) {
            publish(targets, List.of());
        } else {
            b.pushes.addAll(targets);
        }
    }

    public void countersAfterCommit(Set<String> accounts) {
        Batch b = batch();
        if (b == null) {
            publish(counters(accounts), List.of());
        } else {
            b.counterAccounts.addAll(accounts);
        }
    }

    public void topicAfterCommit(String orgId, String topic, Map<String, Object> payload) {
        BusMessage m = BusMessage.topic(orgId, topic, payload);
        Batch b = batch();
        if (b == null) {
            bus.publish(m);
        } else {
            b.others.add(m);
        }
    }

    /** 立即广播（不等事务）：强制下线等。 */
    public void broadcast(BusMessage m) {
        bus.publish(m);
    }

    /** 当前组织上下文中，这些账号的未读数和待办数。 */
    public List<BusMessage.Target> counters(Set<String> accounts) {
        if (accounts.isEmpty()) {
            return List.of();
        }
        Map<String, long[]> c = new LinkedHashMap<>();
        accounts.forEach(a -> c.put(a, new long[2]));
        String[] ids = accounts.toArray(String[]::new);
        jdbc.query("SELECT account_id, count(*) FROM ntf_recipient WHERE account_id = ANY (?) AND read_at IS NULL GROUP BY account_id",
                rs -> {
                    c.get(rs.getString(1))[0] = rs.getLong(2);
                }, (Object) ids);
        jdbc.query("SELECT account_id, count(*) FROM ntf_todo WHERE account_id = ANY (?) AND status = 'OPEN' GROUP BY account_id",
                rs -> {
                    c.get(rs.getString(1))[1] = rs.getLong(2);
                }, (Object) ids);
        List<BusMessage.Target> out = new ArrayList<>();
        c.forEach((a, v) -> out.add(new BusMessage.Target(a, counterPayload(v[0], v[1]))));
        return out;
    }

    public static Map<String, Object> counterPayload(long unread, long todos) {
        return Map.of("type", "counter", "unread", unread, "todos", todos);
    }

    private void publish(List<BusMessage.Target> pushes, List<BusMessage> others) {
        if (!pushes.isEmpty()) {
            bus.publish(BusMessage.push(List.copyOf(pushes)));
        }
        others.forEach(bus::publish);
    }

    private Batch batch() {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            return null;
        }
        // 按当前事务自己的同步器列表查找：REQUIRES_NEW 的内层事务（另一个组织）有独立的列表，不会混用外层的批次
        for (TransactionSynchronization s : TransactionSynchronizationManager.getSynchronizations()) {
            if (s instanceof Batch b && b.owner() == this) {
                return b;
            }
        }
        Batch b = new Batch();
        TransactionSynchronizationManager.registerSynchronization(b);
        return b;
    }
}
