package dev.pricewatch;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Sends a request exactly as written, headers included. Java's HTTP clients won't send a custom
 * Host header (and some drop Origin), which is exactly what the access tests need to fake.
 */
public final class RawHttp {

    public record Response(int status, Map<String, String> headers) {
    }

    private RawHttp() {
    }

    public static Response send(int port, String method, String path, Map<String, String> headers) throws IOException {
        try (Socket s = new Socket("127.0.0.1", port)) {
            s.setSoTimeout(10_000);
            StringBuilder req = new StringBuilder(method + " " + path + " HTTP/1.1\r\n");
            Map<String, String> all = new LinkedHashMap<>();
            all.put("Host", "localhost:" + port);
            all.putAll(headers);
            all.put("Content-Length", "0");
            all.put("Connection", "close");
            all.forEach((k, v) -> req.append(k).append(": ").append(v).append("\r\n"));
            req.append("\r\n");
            OutputStream out = s.getOutputStream();
            out.write(req.toString().getBytes(StandardCharsets.US_ASCII));
            out.flush();
            InputStream in = s.getInputStream();
            String head = new String(in.readAllBytes(), StandardCharsets.ISO_8859_1).split("\r\n\r\n", 2)[0];
            String[] lines = head.split("\r\n");
            Map<String, String> got = new LinkedHashMap<>();
            for (int i = 1; i < lines.length; i++) {
                int c = lines[i].indexOf(':');
                if (c > 0) {
                    got.merge(lines[i].substring(0, c).trim().toLowerCase(), lines[i].substring(c + 1).trim(), (a, b) -> a + "\n" + b);
                }
            }
            return new Response(Integer.parseInt(lines[0].split(" ")[1]), got);
        }
    }
}
