package com.basira.source.upload;

import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * ClamAV（clamd）INSTREAM 协议：发送 {@code zINSTREAM\0}，再发送若干“4 字节长度 + 数据”块，以长度 0 结束；
 * 返回 {@code stream: OK} 或 {@code stream: <病毒名> FOUND}。
 */
public class ClamdScanner implements VirusScanner {

    private static final int CHUNK = 64 * 1024;

    private final String host;
    private final int port;

    public ClamdScanner(String host, int port) {
        this.host = host;
        this.port = port;
    }

    @Override
    public String scan(InputStream content) throws IOException {
        if (host == null || host.isBlank()) {
            throw new IOException("Virus scanner is not configured");
        }
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(host, port), 5000);
            s.setSoTimeout(10 * 60 * 1000);
            DataOutputStream out = new DataOutputStream(s.getOutputStream());
            out.write("zINSTREAM\0".getBytes(StandardCharsets.US_ASCII));
            byte[] buf = new byte[CHUNK];
            int n;
            while ((n = content.read(buf)) > 0) {
                out.writeInt(n);
                out.write(buf, 0, n);
            }
            out.writeInt(0);
            out.flush();
            String reply = new String(s.getInputStream().readAllBytes(), StandardCharsets.US_ASCII).replace("\0", "").trim();
            if (reply.endsWith("OK")) {
                return null;
            }
            if (reply.endsWith("FOUND")) {
                String r = reply.substring(reply.indexOf(':') + 1, reply.length() - "FOUND".length()).trim();
                return r.isEmpty() ? "unknown" : r;
            }
            throw new IOException("Unexpected clamd reply: " + reply);
        }
    }
}
