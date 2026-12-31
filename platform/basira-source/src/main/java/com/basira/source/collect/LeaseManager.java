package com.basira.source.collect;

import java.time.Duration;

/**
 * 信源租约：每个信源同一时刻只由一个实例采集。持有者每 10 秒续约，租约 30 秒；持有者故障后 30 秒内由其他实例接管。
 */
public interface LeaseManager {

    /** 取得或续约。@return 本实例是否持有租约 */
    boolean acquire(String sourceId, String worker, Duration ttl);

    void release(String sourceId, String worker);
}
