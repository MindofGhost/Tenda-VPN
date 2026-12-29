package ru.tenda.control;

import android.net.Network;
import android.os.Build;
import android.os.SystemClock;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

final class YoutubeCheck {
    private static final String HOST = "www.youtube.com";
    private static final String[][] RESOLVERS = {
            {"1.1.1.1", "one.one.one.one"},
            {"8.8.8.8", "dns.google"},
            {"9.9.9.9", "dns.quad9.net"}
    };
    private static final ExecutorService DOT = Executors.newFixedThreadPool(3);
    private static final ExecutorService SYSTEM_DNS = Executors.newSingleThreadExecutor();
    private static final ScheduledExecutorService TIMEOUTS = Executors.newSingleThreadScheduledExecutor();

    static boolean check(Network network, long deadline, Router.Log log) {
        try {
            List<InetAddress> addresses = resolve(network, deadline, log);
            int count = Math.min(2, addresses.size());
            for (int i = 0; i < count; i++) {
                long attemptEnd = Math.min(deadline, SystemClock.elapsedRealtime()
                        + Math.max(1, remaining(deadline) / (count - i)));
                try (Tls tls = new Tls(network, addresses.get(i), HOST, 443, attemptEnd)) {
                    tls.socket.getOutputStream().write(("GET /generate_204 HTTP/1.1\r\nHost: " + HOST
                            + "\r\nConnection: close\r\nCache-Control: no-cache\r\n"
                            + "User-Agent: Tenda-VPN\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    ByteArrayOutputStream line = new ByteArrayOutputStream();
                    InputStream in = tls.socket.getInputStream();
                    while (line.size() < 1024) {
                        tls.socket.setSoTimeout(remaining(attemptEnd));
                        int b = in.read();
                        if (b < 0 || b == '\n') break;
                        line.write(b);
                    }
                    String status = line.toString("US-ASCII").trim();
                    if (status.matches("HTTP/1\\.[01] 204(?: .*)?")) return true;
                    if (log != null) log.add("HTTPS: " + (status.isEmpty() ? "соединение закрыто без ответа" : status));
                } catch (IOException e) {
                    if (Thread.currentThread().isInterrupted()) return false;
                    if (log != null) log.add("HTTPS: " + e.getMessage());
                }
            }
        } catch (IOException e) {
            if (log != null && !Thread.currentThread().isInterrupted()) log.add("Проверка YouTube: " + e.getMessage());
        }
        return false;
    }

    private static List<InetAddress> resolve(Network network, long deadline, Router.Log log) throws IOException {
        // Оставляем время для системного DNS и самого HTTPS-запроса.
        long dotEnd = Math.min(deadline, SystemClock.elapsedRealtime() + 1000);
        CompletionService<Resolution> completed = new ExecutorCompletionService<>(DOT);
        List<Future<Resolution>> tasks = new ArrayList<>();
        for (String[] resolver : RESOLVERS) {
            tasks.add(completed.submit(() -> new Resolution(resolver[1], query(network, resolver, dotEnd))));
        }
        try {
            for (int i = 0; i < tasks.size(); i++) {
                Future<Resolution> task = completed.poll(remaining(dotEnd), TimeUnit.MILLISECONDS);
                if (task == null) break;
                try {
                    Resolution result = task.get();
                    if (log != null) log.add("DNS: DoT " + result.source);
                    return result.addresses;
                } catch (ExecutionException ignored) { }
            }
        } catch (SocketTimeoutException ignored) {
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Проверка прервана", e);
        } finally { for (Future<?> task : tasks) task.cancel(true); }

        remaining(deadline);
        if (log != null) log.add("DoT не ответил: используем системный DNS Wi-Fi.");
        Future<InetAddress[]> system = SYSTEM_DNS.submit(() -> network.getAllByName(HOST));
        try {
            InetAddress[] answer = system.get(Math.min(500, remaining(deadline)), TimeUnit.MILLISECONDS);
            List<InetAddress> addresses = new ArrayList<>();
            for (InetAddress address : answer) if (address instanceof Inet4Address) addresses.add(address);
            if (addresses.isEmpty()) throw new IOException("DNS не вернул IPv4-адрес YouTube");
            return addresses;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Проверка прервана", e);
        } catch (java.util.concurrent.TimeoutException | ExecutionException e) {
            throw new IOException("Системный DNS Wi-Fi не ответил", e);
        } finally { system.cancel(true); }
    }

    private static List<InetAddress> query(Network network, String[] resolver, long deadline) throws IOException {
        int id = ThreadLocalRandom.current().nextInt(65536);
        ByteArrayOutputStream query = new ByteArrayOutputStream();
        query.write(new byte[]{(byte)(id >> 8), (byte)id, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0});
        for (String label : HOST.split("\\.")) {
            byte[] bytes = label.getBytes(StandardCharsets.US_ASCII);
            query.write(bytes.length); query.write(bytes);
        }
        query.write(new byte[]{0, 0, 1, 0, 1}); // A, IN: роутер работает по IPv4.
        byte[] message = query.toByteArray();
        try (Tls tls = new Tls(network, InetAddress.getByName(resolver[0]), resolver[1], 853, deadline)) {
            OutputStream out = tls.socket.getOutputStream();
            out.write(message.length >> 8); out.write(message.length); out.write(message); out.flush();
            byte[] length = read(tls.socket, 2, deadline);
            int size = ((length[0] & 255) << 8) | (length[1] & 255);
            if (size < 12) throw new IOException("Короткий ответ DNS");
            Dns answer = new Dns(read(tls.socket, size, deadline));
            int answerId = answer.word(), flags = answer.word(), questions = answer.word(), records = answer.word();
            answer.skip(4);
            if (answerId != id || (flags & 0xFA0F) != 0x8000 || questions != 1)
                throw new IOException("Некорректный ответ DNS");
            if (!HOST.equalsIgnoreCase(answer.name()) || answer.word() != 1 || answer.word() != 1)
                throw new IOException("DNS ответил на другой запрос");
            List<InetAddress> addresses = new ArrayList<>();
            for (int i = 0; i < records; i++) {
                answer.name();
                int type = answer.word(), recordClass = answer.word();
                answer.skip(4);
                int count = answer.word();
                int start = answer.position;
                answer.skip(count);
                if (type == 1 && recordClass == 1 && count == 4) {
                    InetAddress address = InetAddress.getByAddress(Arrays.copyOfRange(answer.data, start, start + 4));
                    if (!addresses.contains(address)) addresses.add(address);
                }
            }
            if (addresses.isEmpty()) throw new IOException("DoT не вернул IPv4-адрес YouTube");
            return addresses;
        }
    }

    private static int remaining(long deadline) throws IOException {
        long left = deadline - SystemClock.elapsedRealtime();
        if (left <= 0 || Thread.currentThread().isInterrupted()) throw new SocketTimeoutException("Истекло время проверки");
        return (int)Math.min(Integer.MAX_VALUE, left);
    }

    private static byte[] read(SSLSocket socket, int count, long deadline) throws IOException {
        byte[] bytes = new byte[count];
        int position = 0;
        while (position < count) {
            socket.setSoTimeout(remaining(deadline));
            int n = socket.getInputStream().read(bytes, position, count - position);
            if (n < 0) throw new IOException("DNS закрыл соединение");
            position += n;
        }
        return bytes;
    }

    private static final class Tls implements Closeable {
        private final Socket transport;
        private final ScheduledFuture<?> timeout;
        final SSLSocket socket;
        Tls(Network network, InetAddress address, String host, int port, long deadline) throws IOException {
            int wait = remaining(deadline);
            transport = network.getSocketFactory().createSocket();
            timeout = TIMEOUTS.schedule(() -> closeSocket(transport), wait, TimeUnit.MILLISECONDS);
            SSLSocket secure = null;
            try {
                transport.connect(new InetSocketAddress(address, port), remaining(deadline));
                secure = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault())
                        .createSocket(transport, host, port, true);
                if (Build.VERSION.SDK_INT >= 24) {
                    SSLParameters parameters = secure.getSSLParameters();
                    parameters.setEndpointIdentificationAlgorithm("HTTPS");
                    parameters.setServerNames(Collections.singletonList(new SNIHostName(host)));
                    secure.setSSLParameters(parameters);
                }
                secure.setSoTimeout(remaining(deadline));
                secure.startHandshake();
                if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, secure.getSession()))
                    throw new SSLPeerUnverifiedException("Имя TLS-сертификата не совпадает с " + host);
                socket = secure;
            } catch (IOException | RuntimeException e) {
                timeout.cancel(false); closeSocket(transport); closeSocket(secure);
                throw e;
            }
        }
        @Override public void close() {
            timeout.cancel(false); closeSocket(transport); closeSocket(socket);
        }
    }

    private static void closeSocket(Socket socket) {
        if (socket != null) try { socket.close(); } catch (IOException ignored) { }
    }

    private static final class Resolution {
        final String source;
        final List<InetAddress> addresses;
        Resolution(String source, List<InetAddress> addresses) { this.source = source; this.addresses = addresses; }
    }

    private static final class Dns {
        final byte[] data;
        int position;
        Dns(byte[] data) { this.data = data; }
        void skip(int count) throws IOException {
            if (count < 0 || position > data.length - count) throw new IOException("Обрезанный ответ DNS");
            position += count;
        }
        int word() throws IOException {
            int start = position; skip(2);
            return ((data[start] & 255) << 8) | (data[start + 1] & 255);
        }
        String name() throws IOException {
            StringBuilder name = new StringBuilder();
            int cursor = position;
            boolean jumped = false;
            for (int hops = 0; hops < 128; hops++) {
                if (cursor >= data.length) break;
                int size = data[cursor++] & 255;
                if (size == 0) { if (!jumped) position = cursor; return name.toString(); }
                if ((size & 192) == 192) {
                    if (cursor >= data.length) break;
                    if (!jumped) position = cursor + 1;
                    cursor = ((size & 63) << 8) | (data[cursor] & 255); jumped = true;
                } else {
                    if (size > 63 || cursor > data.length - size || name.length() + size > 253) break;
                    if (name.length() > 0) name.append('.');
                    name.append(new String(data, cursor, size, StandardCharsets.US_ASCII)); cursor += size;
                }
            }
            throw new IOException("Некорректное имя в ответе DNS");
        }
    }
}
