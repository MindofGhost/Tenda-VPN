package ru.tenda.control;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.RouteInfo;
import android.net.wifi.WifiManager;
import android.os.SystemClock;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpCookie;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class Router {
    interface Log { void add(String line); }
    private static final int CHECK_TIMEOUT_MS = 3000;
    // Зависший DNS YouTube не задерживает проверку локального роутера.
    private static final ExecutorService ROUTER_CHECK = Executors.newSingleThreadExecutor();
    private static final ExecutorService YOUTUBE_CHECK = Executors.newSingleThreadExecutor();

    static final String DEFAULT_COMMAND = "./youtubeUnblock --no-ipv6  --sni-domains=all --udp-stun-filter "
            + "--exclude-domains=.ru --fake-sni-type=random --fbegin "
            + "--sni-domains=youtube.com,ytimg.com,ggpht.com,googleusercontent.com,"
            + "gstatic.com,l.google.com --faking-strategy=md5sum "
            + "--sni-detection=brute --fend --daemonize --silent";
    private static final String KILL_TELNET = "kill `ps | grep telnetd | grep -v grep | awk '{print $1}'`";
    private static final String REMOVE_RULES =
            "while iptables -t mangle -D POSTROUTING -j YOUTUBEUNBLOCK 2>/dev/null; do :; done; "
            + "if iptables -t mangle -L YOUTUBEUNBLOCK -n >/dev/null 2>&1; then "
            + "iptables -t mangle -F YOUTUBEUNBLOCK && iptables -t mangle -X YOUTUBEUNBLOCK || exit 1; fi; "
            + "while iptables -D OUTPUT -m mark --mark 32768/32768 -j ACCEPT 2>/dev/null; do :; done";
    private static final String YOUTUBE_PIDS = "ps | grep youtube | grep -v grep | awk '{print $1}'";
    private static final String REMOVE_PROCESS = "pids=$(" + YOUTUBE_PIDS + "); "
            + "if [ -n \"$pids\" ]; then kill $pids 2>/dev/null || true; sleep 1; "
            + "pids=$(" + YOUTUBE_PIDS + "); if [ -n \"$pids\" ]; then kill -9 $pids; fi; fi; "
            + "rm -f /tmp/youtubeUnblock";

    static final class Wifi {
        final Network network;
        final String gateway, local;
        Wifi(Network network, String gateway, String local) {
            this.network = network; this.gateway = gateway; this.local = local;
        }
    }

    static final class Status {
        final Wifi wifi;
        final boolean online;
        Status(Wifi wifi, boolean online) { this.wifi = wifi; this.online = online; }
    }

    private static <T> T await(Future<T> task, long deadline) throws IOException {
        try {
            return task.get(Math.max(0, deadline - SystemClock.elapsedRealtime()), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new SocketTimeoutException("Проверка не завершилась за 3 секунды");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Проверка прервана", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException) throw (IOException) cause;
            throw new IOException(cause);
        }
    }

    static Status status(Context context) throws IOException {
        long deadline = SystemClock.elapsedRealtime() + CHECK_TIMEOUT_MS;
        Wifi wifi = wifi(context);
        Future<Void> router = ROUTER_CHECK.submit(() -> { readTenda(wifi); return null; });
        Future<Boolean> youtube = YOUTUBE_CHECK.submit(() -> YoutubeCheck.check(wifi.network, deadline, null));
        try {
            await(router, deadline);
            boolean online;
            try { online = await(youtube, deadline); }
            catch (IOException e) { online = false; }
            return new Status(wifi, online);
        } finally { router.cancel(true); youtube.cancel(true); }
    }

    static Wifi wifi(Context context) throws IOException {
        WifiManager wm = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wm == null || !wm.isWifiEnabled()) throw new IOException("Включите Wi-Fi");
        ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        for (Network n : cm.getAllNetworks()) {
            NetworkCapabilities caps = cm.getNetworkCapabilities(n);
            if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue;
            LinkProperties props = cm.getLinkProperties(n);
            if (props == null) continue;
            String gateway = null, local = null;
            for (RouteInfo route : props.getRoutes()) {
                if (route.isDefaultRoute() && route.getGateway() instanceof Inet4Address
                        && !route.getGateway().isAnyLocalAddress()) gateway = route.getGateway().getHostAddress();
            }
            for (LinkAddress address : props.getLinkAddresses()) {
                if (address.getAddress() instanceof Inet4Address && !address.getAddress().isLoopbackAddress())
                    local = address.getAddress().getHostAddress();
            }
            if (gateway != null && local != null) return new Wifi(n, gateway, local);
        }
        throw new IOException("Подключитесь к Wi-Fi роутера Tenda");
    }

    private static HttpURLConnection connection(Wifi wifi, String url, int timeout) throws IOException {
        HttpURLConnection c = (HttpURLConnection) wifi.network.openConnection(new URL(url));
        c.setConnectTimeout(timeout);
        c.setReadTimeout(timeout);
        c.setUseCaches(false);
        c.setRequestProperty("Connection", "close");
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Android; Tenda)");
        return c;
    }

    static void requireTenda(Wifi wifi) throws IOException {
        long deadline = SystemClock.elapsedRealtime() + CHECK_TIMEOUT_MS;
        Future<Void> task = ROUTER_CHECK.submit(() -> { readTenda(wifi); return null; });
        try { await(task, deadline); }
        finally { task.cancel(true); }
    }

    private static void readTenda(Wifi wifi) throws IOException {
        HttpURLConnection c = connection(wifi, "http://" + wifi.gateway + "/", CHECK_TIMEOUT_MS);
        try {
            if (c.getResponseCode() != 200) throw new IOException("Веб-интерфейс роутера недоступен");
            Pattern titlePattern = Pattern.compile("<title\\b[^>]*>\\s*(.*?)\\s*</title>",
                    Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                byte[] buffer = new byte[4096]; int count;
                while (bytes.size() < 262144 && (count = in.read(buffer)) != -1) {
                    if (Thread.currentThread().isInterrupted()) throw new IOException("Проверка прервана");
                    bytes.write(buffer, 0, count);
                    Matcher title = titlePattern.matcher(new String(bytes.toByteArray(), StandardCharsets.UTF_8));
                    if (title.find()) {
                        if ("Tenda Web Master".equals(title.group(1).trim())) return;
                        break;
                    }
                }
            }
            throw new IOException("На gateway " + wifi.gateway + " не найден Tenda Web Master");
        } finally { c.disconnect(); }
    }

    private static boolean youtube(Wifi wifi, Log log) {
        long deadline = SystemClock.elapsedRealtime() + CHECK_TIMEOUT_MS;
        Future<Boolean> task = YOUTUBE_CHECK.submit(() -> YoutubeCheck.check(wifi.network, deadline, log));
        try { return await(task, deadline); }
        catch (IOException e) { return false; }
        finally { task.cancel(true); }
    }

    private static String login(Wifi wifi, String hash, Log log) throws IOException {
        IOException error = new IOException("Не удалось войти в веб-интерфейс");
        for (int attempt = 1; attempt <= 3; attempt++) {
            HttpURLConnection c = connection(wifi, "http://" + wifi.gateway + "/login/Auth", 10000);
            try {
                c.setInstanceFollowRedirects(false);
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
                try (OutputStream out = c.getOutputStream()) {
                    out.write(("username=admin&password=" + hash).getBytes(StandardCharsets.UTF_8));
                }
                int status = c.getResponseCode();
                List<String> cookies = new ArrayList<>();
                for (Map.Entry<String, List<String>> h : c.getHeaderFields().entrySet()) {
                    if ("Set-Cookie".equalsIgnoreCase(h.getKey())) {
                        for (String value : h.getValue()) for (HttpCookie cookie : HttpCookie.parse(value))
                            if (!cookie.getValue().isEmpty() && cookie.getMaxAge() != 0)
                                cookies.add(cookie.getName() + "=" + cookie.getValue());
                    }
                }
                if (status >= 200 && status < 400 && !cookies.isEmpty()) {
                    log.add("Вход в веб-интерфейс выполнен.");
                    return android.text.TextUtils.join("; ", cookies);
                }
                error = new IOException("Не получена сессия: проверьте веб-пароль");
            } catch (IOException e) { error = e; }
            finally { c.disconnect(); }
            log.add("Попытка входа " + attempt + "/3 не удалась.");
            if (attempt < 3) SystemClock.sleep(2000);
        }
        throw error;
    }

    private static boolean portOpen(Wifi wifi) {
        try (Socket socket = wifi.network.getSocketFactory().createSocket()) {
            socket.connect(new InetSocketAddress(wifi.gateway, 23), 1000);
            return true;
        } catch (IOException e) { return false; }
    }

    private static void enableTelnet(Wifi wifi, String cookie, Log log) throws IOException {
        HttpURLConnection c = connection(wifi, "http://" + wifi.gateway + "/goform/telnet", 10000);
        c.setRequestProperty("Cookie", cookie);
        try { c.getResponseCode(); }
        catch (IOException ignored) { /* Tenda может ответить без HTTP-заголовков. */ }
        finally { c.disconnect(); }
        long deadline = SystemClock.elapsedRealtime() + 5000;
        do {
            if (portOpen(wifi)) { log.add("Telnet включён."); return; }
            SystemClock.sleep(300);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new IOException("Роутер не открыл порт telnet");
    }

    private static void closeTelnet(Wifi wifi, Telnet client, Log log) throws IOException {
        // Повторный вход нужен и при сбое между включением telnetd и первым логином.
        for (int attempt = 0; attempt < 3; attempt++) {
            if (client == null && !portOpen(wifi)) { log.add("Порт telnet закрыт."); return; }
            try {
                if (client == null) client = new Telnet(wifi.network, wifi.gateway, log);
                client.write(KILL_TELNET);
                // Tenda может отбросить команду, если сразу закрыть сокет.
                client.awaitClose(1500);
            } catch (IOException e) { log.add("Повторяем закрытие telnet…"); }
            finally { if (client != null) client.close(); client = null; }
            SystemClock.sleep(700);
        }
        if (portOpen(wifi)) throw new IOException("Не удалось закрыть telnet на роутере!");
        log.add("Порт telnet закрыт.");
    }

    static void run(Wifi wifi, String hash, File binary, String command, boolean start, Log log) throws IOException {
        String cookie = login(wifi, hash, log);
        Telnet client = null;
        BinaryServer server = null;
        IOException failure = null;
        boolean telnetRequested = false, changed = false;
        try {
            // Ставим флаг до запроса: даже некорректный ответ мог запустить telnetd.
            telnetRequested = true;
            enableTelnet(wifi, cookie, log);
            client = new Telnet(wifi.network, wifi.gateway, log);
            client.write("trap " + Telnet.quote(KILL_TELNET + " 2>/dev/null") + " EXIT HUP INT TERM");
            changed = true;
            client.execute(REMOVE_RULES, 15000);
            client.execute(REMOVE_PROCESS, 10000);
            if (start) {
                server = new BinaryServer(wifi.local, binary, log);
                client.execute("wget -O /tmp/youtubeUnblock http://" + wifi.local + ":8000/youtubeUnblock", 120000);
                client.execute("test -s /tmp/youtubeUnblock && chmod +x /tmp/youtubeUnblock", 10000);
                client.execute("iptables -t mangle -N YOUTUBEUNBLOCK", 10000);
                client.execute("iptables -t mangle -A YOUTUBEUNBLOCK -p tcp --dport 443 -j NFQUEUE --queue-num 537 --queue-bypass", 10000);
                client.execute("iptables -t mangle -A YOUTUBEUNBLOCK -p udp -j NFQUEUE --queue-num 537 --queue-bypass", 10000);
                client.execute("iptables -t mangle -A POSTROUTING -j YOUTUBEUNBLOCK", 10000);
                client.execute("iptables -I OUTPUT -m mark --mark 32768/32768 -j ACCEPT", 10000);
                client.execute("cd /tmp && " + command, 30000);
                client.execute("sleep 1; ps | grep youtube | grep -v grep", 10000);
                client.execute("iptables -t mangle -L YOUTUBEUNBLOCK -n | grep NFQUEUE", 10000);
                log.add("Процесс запущен, правила firewall установлены.");
                boolean reachable = false;
                for (int attempt = 1; attempt <= 2; attempt++) {
                    log.add("Проверка YouTube " + attempt + "/2…");
                    boolean ok = youtube(wifi, log);
                    reachable |= ok;
                    log.add("Проверка " + attempt + "/2: " + (ok ? "HTTP 204, доступен" : "ответ HTTP 204 не получен"));
                }
                if (!reachable) throw new IOException("YouTube generate_204 не ответил при обеих проверках после запуска");
            } else {
                client.execute("test -z \"$(" + YOUTUBE_PIDS + ")\" && test ! -e /tmp/youtubeUnblock", 10000);
                client.execute("iptables -L OUTPUT -n", 10000);
                log.add("Процесс остановлен, правила удалены, файл удалён.");
            }
        } catch (IOException e) {
            failure = e;
            if (changed) {
                log.add("Ошибка. Откатываем правила и удаляем файл…");
                try {
                    // При обрыве/таймауте не используем рассинхронизированную сессию.
                    if (client != null) client.close();
                    client = null;
                    SystemClock.sleep(700);
                    enableTelnet(wifi, cookie, log);
                    client = new Telnet(wifi.network, wifi.gateway, log);
                    client.execute(REMOVE_RULES, 15000);
                    client.execute(REMOVE_PROCESS, 10000);
                } catch (IOException rollback) { log.add("Откат не завершён: " + rollback.getMessage()); }
            }
        } finally {
            if (server != null) server.close();
            if (telnetRequested) {
                try { closeTelnet(wifi, client, log); }
                catch (IOException cleanup) {
                    log.add(cleanup.getMessage());
                    if (failure == null) failure = cleanup;
                }
            }
        }
        if (failure != null) throw failure;
    }

    private static final class BinaryServer implements Closeable {
        private final ServerSocket server;
        private volatile Socket current;
        BinaryServer(String address, File file, Log log) throws IOException {
            server = new ServerSocket();
            server.setReuseAddress(true);
            try { server.bind(new InetSocketAddress(InetAddress.getByName(address), 8000)); }
            catch (IOException e) { server.close(); throw e; }
            Thread thread = new Thread(() -> {
                while (!server.isClosed()) {
                    try (Socket socket = server.accept()) {
                        current = socket;
                        socket.setSoTimeout(10000);
                        InputStream in = socket.getInputStream();
                        ByteArrayOutputStream header = new ByteArrayOutputStream();
                        int b;
                        while (header.size() < 8192 && (b = in.read()) != -1) {
                            header.write(b);
                            if (b == 10 && header.toString("US-ASCII").endsWith("\r\n\r\n")) break;
                        }
                        OutputStream out = socket.getOutputStream();
                        if (!header.toString("US-ASCII").startsWith("GET /youtubeUnblock HTTP/1.")) {
                            out.write("HTTP/1.0 404 Not Found\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                            continue;
                        }
                        out.write(("HTTP/1.0 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: "
                                + file.length() + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                        try (InputStream source = new FileInputStream(file)) {
                            byte[] buffer = new byte[16384]; int count;
                            while ((count = source.read(buffer)) != -1) out.write(buffer, 0, count);
                        }
                        out.flush();
                        log.add("Бинарь передан роутеру.");
                    } catch (IOException e) {
                        if (!server.isClosed()) log.add("HTTP: " + e.getMessage());
                    } finally { current = null; }
                }
            }, "binary-http");
            thread.setDaemon(true);
            thread.start();
            log.add("HTTP-сервер: " + address + ":8000");
        }
        @Override public void close() {
            try { server.close(); } catch (IOException ignored) { }
            Socket socket = current;
            if (socket != null) try { socket.close(); } catch (IOException ignored) { }
        }
    }
}
