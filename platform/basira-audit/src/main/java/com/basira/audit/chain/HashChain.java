package com.basira.audit.chain;

import com.basira.sdk.core.crypto.Digests;

/**
 * {@code hash_n = SHA-256(chain_id ‖ seq_n ‖ hash_(n-1) ‖ 规范化 JSON(记录内容))}（2.2）。
 * 各部分之间用换行分隔，避免拼接产生歧义。哈希算法经 SDK 的加密封装调用，以后改用 SM3 时替换实现并新起一条链。
 */
public final class HashChain {

    private HashChain() {
    }

    public static String hash(int chainId, long seq, String prevHash, AuditRecord r) {
        return Digests.sha256Hex(chainId + "\n" + seq + "\n" + prevHash + "\n" + Canonical.json(r.content()));
    }
}
