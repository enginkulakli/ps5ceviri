package expo.modules.ps5translator;

import java.io.IOException;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** PS5 DDP transport, independent of Android's network selection. */
public final class ConsoleDdp {
    private ConsoleDdp() {}
    static final byte[] QUERY = "SRCH * HTTP/1.1\ndevice-discovery-protocol-version:00030010\n\0".getBytes(StandardCharsets.US_ASCII);
    public interface BindNetwork { void bind(DatagramSocket socket) throws IOException; }
    public interface Receiver { void receive(String address, String message); }

    static InetAddress broadcast(Inet4Address local, int prefix) throws UnknownHostException {
        byte[] address = local.getAddress();
        for (int bit = prefix; bit < 32; bit++) address[bit / 8] |= 1 << (7 - bit % 8);
        return InetAddress.getByAddress(address);
    }

    static final class Announcement {
        final String name, identity;
        final boolean standby;
        Announcement(String name, String identity, boolean standby) {
            this.name = name;
            this.identity = identity;
            this.standby = standby;
        }
    }

    static Announcement parse(String message) {
        return parse(message, null);
    }

    private static Announcement reject(Log log, String reason) {
        if (log != null) log.reject(reason);
        return null;
    }

    private static Announcement parse(String message, Log log) {
        String[] lines = message.replace("\0", "").split("\\r?\\n");
        if (lines.length == 0) return reject(log, "Boş paket");
        String[] status = lines[0].trim().split("[ \\t]+", 3);
        if (status.length < 2 || !status[0].equals("HTTP/1.1")) return reject(log, "DDP durum satırı geçersiz");
        boolean standby = status[1].equals("620");
        if (!standby && !status[1].equals("200")) return reject(log, "Durum 200 veya 620 değil");
        Map<String, String> headers = new HashMap<>();
        for (int n = 1; n < lines.length; n++) {
            int colon = lines[n].indexOf(':');
            if (colon > 0) headers.put(lines[n].substring(0, colon).trim().toLowerCase(Locale.ROOT),
                    lines[n].substring(colon + 1).trim());
        }
        String type = headers.get("host-type");
        String version = headers.get("device-discovery-protocol-version");
        if (version != null ? !"00030010".equals(version) : !"PS5".equalsIgnoreCase(type))
            return reject(log, "PS5 protokolü veya cihaz türü eşleşmedi");
        String name = headers.getOrDefault("host-name", "PS5");
        return new Announcement(name.isEmpty() ? "PS5" : name.substring(0, Math.min(name.length(), 100)), headers.get("host-id"), standby);
    }

    public static void scan(Inet4Address local, int prefix, String target, int timeout,
                            BindNetwork network, Receiver receiver) throws IOException {
        scan(local, prefix, target, timeout, network, receiver, new Log(), null);
    }

    static final class Log {
        int sourcePort, directed, broadcasts, unicast, received, timeouts, failedSends;
        final Set<String> responders = new LinkedHashSet<>();
        final Map<String, Integer> rejected = new LinkedHashMap<>();
        final Set<String> errors = new LinkedHashSet<>();
        final Set<String> broadcastAddresses = new LinkedHashSet<>();
        void reject(String reason) { rejected.merge(reason, 1, Integer::sum); }
        String describe() {
            return "Broadcast: " + broadcastAddresses + "\nUDP kaynak: " + (sourcePort == 0 ? "—" : sourcePort) +
                " → hedef: 9302 · SRCH 00030010" +
                "\nGönderilen: " + (directed + broadcasts + unicast) + " (kayıtlı IP: " + directed +
                ", broadcast: " + broadcasts + ", yerel unicast: " + unicast + ")" +
                "\nAlınan: " + received + " · Yanıt veren IP: " + responders +
                "\nReddedilen yanıtlar: " + rejected + "\nAlım bekleme zaman aşımı: " + timeouts +
                "\nGönderim hataları: " + failedSends + " " + errors;
        }
    }

    private static long number(InetAddress address) {
        byte[] b = address.getAddress();
        return ((b[0] & 255L) << 24) | ((b[1] & 255L) << 16) | ((b[2] & 255L) << 8) | (b[3] & 255L);
    }

    private static InetAddress address(long n) throws UnknownHostException {
        return InetAddress.getByAddress(new byte[]{(byte)(n >>> 24), (byte)(n >>> 16), (byte)(n >>> 8), (byte)n});
    }

    static void scan(Inet4Address local, int prefix, String target, int timeout,
                     BindNetwork network, Receiver receiver, Log log, String expectedId) throws IOException {
        if (prefix < 0 || prefix > 32) throw new SocketException("Geçersiz IPv4 öneki");
        long own = number(local);
        long hostBits = (1L << (32 - prefix)) - 1;
        long first = own & ~hostBits, last = first + hostBits;
        Set<InetAddress> destinations = new LinkedHashSet<>();
        if (prefix < 31) destinations.add(broadcast(local, prefix));
        destinations.add(address(0xffffffffL));
        for (InetAddress ip : destinations) log.broadcastAddresses.add(ip.getHostAddress());
        InetAddress previous = target == null ? null : InetAddress.getByName(target);
        if (previous != null && previous instanceof Inet4Address && number(previous) >= first && number(previous) <= last)
            destinations.add(previous);
        // Limit the sweep to one local /24, inside the actual link prefix.
        boolean sweep = local.isSiteLocalAddress() || local.isLinkLocalAddress() || local.isLoopbackAddress();
        long begin = Math.max(first + (prefix < 31 ? 1 : 0), own & ~255L);
        long end = Math.min(last - (prefix < 31 ? 1 : 0), own | 255L);
        try (DatagramSocket socket = openLocalSocket(local)) {
            log.sourcePort = socket.getLocalPort();
            network.bind(socket);
            socket.setBroadcast(true);
            exchange(timeout, new Transport() {
                final long start = now();
                long nextBatch = start + Math.min(350, timeout / 3);
                long cursor = begin;
                boolean answered;
                public long now() { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime()); }
                private boolean transmit(InetAddress dest) {
                    try {
                        socket.send(new DatagramPacket(QUERY, QUERY.length, dest, 9302));
                        return true;
                    } catch (IOException failure) {
                        log.failedSends++;
                        if (log.errors.size() < 4) log.errors.add(failure.getClass().getSimpleName() + ": " + failure.getMessage());
                        return false;
                    }
                }
                public void send() {
                    for (InetAddress dest : destinations) {
                        if (!transmit(dest)) continue;
                        if (log.broadcastAddresses.contains(dest.getHostAddress())) log.broadcasts++;
                        else log.directed++;
                    }
                }
                private final byte[] data = new byte[4096];
                public void listen(int remaining) throws IOException {
                    long wake = Math.min(start + timeout, now() + remaining);
                    if (sweep && !answered && cursor <= end) {
                        if (now() >= nextBatch) {
                            for (int n = 0; n < 8 && cursor <= end && now() < start + timeout; n++) {
                                long host = cursor++;
                                if (host == own) continue;
                                InetAddress ip = address(host);
                                if (!destinations.contains(ip) && transmit(ip)) log.unicast++;
                            }
                            nextBatch = now() + 15;
                        }
                        if (cursor <= end) wake = Math.min(wake, nextBatch);
                    }
                    socket.setSoTimeout((int)Math.max(1L, wake - now()));
                    DatagramPacket reply = new DatagramPacket(data, data.length);
                    try { socket.receive(reply); } catch (SocketTimeoutException expired) { log.timeouts++; return; }
                    log.received++;
                    InetAddress peer = reply.getAddress();
                    if (log.responders.size() < 256) log.responders.add(peer.getHostAddress());
                    if (!(peer instanceof Inet4Address) || number(peer) < first || number(peer) > last) {
                        log.reject("Yanıt yerel alt ağ dışında");
                        return;
                    }
                    String message = new String(data, 0, reply.getLength(), StandardCharsets.UTF_8);
                    Announcement found = parse(message, log);
                    if (found == null) return;
                    // Other PS5s may answer while the selected console has moved.
                    if (expectedId != null ? expectedId.equalsIgnoreCase(found.identity) : target == null) answered = true;
                    receiver.receive(peer.getHostAddress(), message);
                }
            });
        }
    }

    private static DatagramSocket openLocalSocket(Inet4Address local) throws SocketException {
        // Android closes the underlying descriptor when bind fails. A different
        // source port needs a new socket, even when isClosed() still reports false.
        for (int port = 9303; port <= 9319; port++) {
            try {
                return new DatagramSocket(new InetSocketAddress(local, port));
            } catch (BindException unavailable) {
                // Chiaki tries the next source port before asking the OS for one.
            }
        }
        return new DatagramSocket(new InetSocketAddress(local, 0));
    }

    interface Transport {
        long now();
        void send() throws IOException;
        void listen(int remaining) throws IOException;
    }

    static void exchange(int timeout, Transport transport) throws IOException {
        long start = transport.now();
        int[] schedule = {0, 300, 750};
        int attempt = 0;
        while (true) {
            long elapsed = transport.now() - start;
            if (elapsed >= timeout) return;
            if (attempt < schedule.length && elapsed >= schedule[attempt]) {
                transport.send();
                attempt++;
            }
            long next = attempt < schedule.length ? Math.min(timeout, schedule[attempt]) : timeout;
            transport.listen((int) Math.max(1, next - elapsed));
        }
    }
}
