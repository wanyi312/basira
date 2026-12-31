package com.basira.gateway.security;

import java.math.BigInteger;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;

/** 判断 IP 是否属于给定的网段（IPv4、IPv6，如 10.0.0.0/8、::1/128；不带前缀长度时视为单个地址）。 */
public final class Cidrs {

    private record Block(BigInteger network, BigInteger mask, int bytes) {
    }

    private final List<Block> blocks;

    public Cidrs(List<String> cidrs) {
        this.blocks = cidrs.stream().map(Cidrs::parse).toList();
    }

    public boolean isEmpty() {
        return blocks.isEmpty();
    }

    public boolean contains(String ip) {
        if (ip == null) {
            return false;
        }
        byte[] addr;
        try {
            // 只接受字面地址，不做 DNS 解析
            if (!ip.matches("[0-9a-fA-F:.]+")) {
                return false;
            }
            addr = InetAddress.getByName(ip).getAddress();
        } catch (UnknownHostException e) {
            return false;
        }
        BigInteger value = new BigInteger(1, addr);
        for (Block b : blocks) {
            if (b.bytes() == addr.length && value.and(b.mask()).equals(b.network())) {
                return true;
            }
        }
        return false;
    }

    private static Block parse(String cidr) {
        String[] parts = cidr.trim().split("/");
        try {
            byte[] addr = InetAddress.getByName(parts[0]).getAddress();
            int bits = addr.length * 8;
            int prefix = parts.length > 1 ? Integer.parseInt(parts[1]) : bits;
            if (prefix < 0 || prefix > bits) {
                throw new IllegalArgumentException("Bad prefix in " + cidr);
            }
            BigInteger all = BigInteger.ONE.shiftLeft(bits).subtract(BigInteger.ONE);
            BigInteger mask = all.shiftRight(prefix).xor(all);
            return new Block(new BigInteger(1, addr).and(mask), mask, addr.length);
        } catch (UnknownHostException | NumberFormatException e) {
            throw new IllegalArgumentException("Bad CIDR: " + cidr, e);
        }
    }
}
