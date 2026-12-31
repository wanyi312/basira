package com.basira.source;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiConsumer;

/**
 * 测试用的最小 WebSocket 服务端（RFC 6455，只支持文本帧、不分片）：模拟 aisstream。
 * {@code onMessage} 收到客户端的每条文本消息时调用，可以通过 {@link Conn#send} 推送消息或 {@link Conn#close} 断开。
 */
final class WsStub implements AutoCloseable {

    final class Conn {
        final Socket socket;
        final OutputStream out;
        final List<String> received = new CopyOnWriteArrayList<>();

        Conn(Socket socket) throws IOException {
            this.socket = socket;
            this.out = socket.getOutputStream();
        }

        synchronized void send(String text) {
            try {
                byte[] b = text.getBytes(StandardCharsets.UTF_8);
                out.write(0x81);
                if (b.length < 126) {
                    out.write(b.length);
                } else {
                    out.write(126);
                    out.write(b.length >> 8);
                    out.write(b.length & 0xff);
                }
                out.write(b);
                out.flush();
            } catch (IOException e) {
                // 连接已断开
            }
        }

        /** 发送关闭帧后断开（code 1000 为正常关闭）。 */
        synchronized void close(int code) {
            try {
                out.write(0x88);
                out.write(2);
                out.write(code >> 8);
                out.write(code & 0xff);
                out.flush();
                socket.close();
            } catch (IOException e) {
                // 已断开
            }
        }

        /** 不发关闭帧直接断开（网络故障）。 */
        void drop() {
            try {
                socket.close();
            } catch (IOException ignored) {
                // 已断开
            }
        }
    }

    final ServerSocket server;
    final List<Conn> connections = new CopyOnWriteArrayList<>();
    final List<String> paths = new CopyOnWriteArrayList<>();
    volatile BiConsumer<Conn, String> onMessage = (c, m) -> { };
    volatile int rejectStatus;

    WsStub() throws IOException {
        server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread t = new Thread(this::acceptLoop, "ws-stub");
        t.setDaemon(true);
        t.start();
    }

    String uri(String path) {
        return "ws://localhost:" + server.getLocalPort() + path;
    }

    private void acceptLoop() {
        while (!server.isClosed()) {
            try {
                Socket s = server.accept();
                Thread t = new Thread(() -> handle(s), "ws-stub-conn");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                return;
            }
        }
    }

    private void handle(Socket s) {
        try {
            InputStream in = s.getInputStream();
            String request = readHeaders(in);
            String[] lines = request.split("\r\n");
            paths.add(lines[0].split(" ")[1]);
            String key = null;
            for (String l : lines) {
                if (l.toLowerCase(Locale.ROOT).startsWith("sec-websocket-key:")) {
                    key = l.substring(l.indexOf(':') + 1).strip();
                }
            }
            OutputStream out = s.getOutputStream();
            if (rejectStatus != 0 || key == null) {
                out.write(("HTTP/1.1 " + (rejectStatus == 0 ? 400 : rejectStatus) + " No\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                        .getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
                s.close();
                return;
            }
            String accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
                    .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.ISO_8859_1)));
            out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: "
                    + accept + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            Conn c = new Conn(s);
            connections.add(c);
            while (true) {
                int b0 = in.read();
                if (b0 < 0) {
                    return;
                }
                int b1 = in.read();
                long len = b1 & 0x7f;
                if (len == 126) {
                    len = (in.read() << 8) | in.read();
                } else if (len == 127) {
                    len = 0;
                    for (int i = 0; i < 8; i++) {
                        len = (len << 8) | in.read();
                    }
                }
                byte[] mask = (b1 & 0x80) != 0 ? in.readNBytes(4) : null;
                byte[] payload = in.readNBytes((int) len);
                if (mask != null) {
                    for (int i = 0; i < payload.length; i++) {
                        payload[i] ^= mask[i % 4];
                    }
                }
                int op = b0 & 0x0f;
                if (op == 0x8) {
                    c.close(1000);
                    return;
                }
                if (op == 0x1) {
                    String text = new String(payload, StandardCharsets.UTF_8);
                    c.received.add(text);
                    onMessage.accept(c, text);
                }
            }
        } catch (Exception e) {
            // 连接断开
        }
    }

    private static String readHeaders(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int state = 0;
        while (state < 4) {
            int c = in.read();
            if (c < 0) {
                break;
            }
            b.write(c);
            state = (c == '\r' && (state == 0 || state == 2)) || (c == '\n' && (state == 1 || state == 3)) ? state + 1 : 0;
        }
        return b.toString(StandardCharsets.ISO_8859_1);
    }

    @Override
    public void close() throws IOException {
        for (Conn c : connections) {
            c.drop();
        }
        server.close();
    }
}
