package ru.tenda.control;

import android.net.Network;
import android.os.SystemClock;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class Telnet implements Closeable {
    private final Socket socket;
    private final InputStream input;
    private final OutputStream output;
    private int state, verb;
    private final ByteArrayOutputStream pending = new ByteArrayOutputStream();
    private final Router.Log log;

    Telnet(Network network, String host, Router.Log log) throws IOException {
        this.log = log;
        socket = network.getSocketFactory().createSocket();
        try {
            socket.connect(new InetSocketAddress(host, 23), 4000);
            socket.setSoTimeout(250);
            input = socket.getInputStream();
            output = socket.getOutputStream();
            until(Pattern.compile("(?i)login:"), 15000);
            write("root");
            until(Pattern.compile("(?i)password:"), 10000);
            write("Fireitup");
            until(Pattern.compile("[#$] ?$", Pattern.MULTILINE), 10000);
        } catch (IOException e) {
            socket.close();
            throw e;
        }
        log.add("Вход по telnet выполнен.");
    }

    static String quote(String text) {
        return "'" + text.replace("'", "'\"'\"'") + "'";
    }

    void write(String text) throws IOException {
        output.write((text + "\n").getBytes(StandardCharsets.UTF_8));
        output.flush();
    }

    String execute(String command, int timeoutMs) throws IOException {
        log.add("$ " + command);
        String marker = "__TENDA_" + UUID.randomUUID().toString().replace("-", "") + ":";
        write("printf '\\n" + marker + "BEGIN\\n'; sh -c " + quote(command)
                + "; printf '\\n" + marker + "%s\\n' \"$?\"");
        String response = until(Pattern.compile(Pattern.quote(marker) + "(\\d+)\\r?\\n"), timeoutMs);
        Matcher match = Pattern.compile(Pattern.quote(marker) + "(\\d+)\\r?\\n").matcher(response);
        if (!match.find()) throw new IOException("Нет результата команды");
        Matcher begin = Pattern.compile("\\r?\\n" + Pattern.quote(marker + "BEGIN") + "\\r?\\n").matcher(response);
        if (!begin.find()) throw new IOException("Нет начала ответа команды");
        String body = response.substring(begin.end(), match.start()).replace("\r", "").trim();
        if (!body.isEmpty()) log.add(body);
        if (!"0".equals(match.group(1)))
            throw new IOException("Команда завершилась с кодом " + match.group(1));
        return body;
    }

    void awaitClose(int timeoutMs) throws IOException {
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        while (SystemClock.elapsedRealtime() < deadline) {
            try { if (input.read() < 0) return; }
            catch (SocketTimeoutException ignored) { }
        }
    }

    private String until(Pattern pattern, int timeoutMs) throws IOException {
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        while (SystemClock.elapsedRealtime() < deadline) {
            String text = new String(pending.toByteArray(), StandardCharsets.UTF_8);
            Matcher match = pattern.matcher(text);
            if (match.find()) {
                String result = text.substring(0, match.end());
                byte[] rest = text.substring(match.end()).getBytes(StandardCharsets.UTF_8);
                pending.reset();
                pending.write(rest, 0, rest.length);
                return result;
            }
            int b;
            try { b = input.read(); }
            catch (SocketTimeoutException e) { continue; }
            if (b < 0) throw new IOException("Telnet-соединение закрыто роутером");
            switch (state) {
                case 0:
                    if (b == 255) state = 1; else pending.write(b);
                    break;
                case 1:
                    if (b == 255) { pending.write(b); state = 0; }
                    else if (b >= 251 && b <= 254) { verb = b; state = 2; }
                    else state = b == 250 ? 3 : 0;
                    break;
                case 2:
                    if (verb == 253 || verb == 251) {
                        output.write(new byte[] {(byte)255, (byte)(verb == 253 ? 252 : 254), (byte)b});
                        output.flush();
                    }
                    state = 0;
                    break;
                case 3: if (b == 255) state = 4; break;
                case 4: state = b == 240 ? 0 : 3; break;
            }
            if (pending.size() > 262144) throw new IOException("Слишком большой ответ telnet");
        }
        throw new IOException("Истекло время ожидания telnet");
    }

    @Override public void close() {
        try { socket.close(); } catch (IOException ignored) { }
    }
}
