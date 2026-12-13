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
        String[] lines = message.replace("\0", "").split("\\r?\\n");
        if (lines.length == 0) return null;
        String[] status = lines[0].split(" ", 3);
        if (status.length < 2 || !status[0].equals("HTTP/1.1")) return null;
        boolean standby = status[1].equals("620");
        if (!standby && !status[1].equals("200")) return null;
        Map<String, String> headers = new HashMap<>();
        for (int n = 1; n < lines.length; n++) {
            int colon = lines[n].indexOf(':');
            if (colon > 0) headers.put(lines[n].substring(0, colon).trim().toLowerCase(Locale.ROOT),
                    lines[n].substring(colon + 1).trim());
        }
        String type = headers.get("host-type");
        if (type == null ? !"00030010".equals(headers.get("device-discovery-protocol-version")) : !"PS5".equalsIgnoreCase(type))
            return null;
        String name = headers.getOrDefault("host-name", "PS5");
        return new Announcement(name.isEmpty() ? "PS5" : name.substring(0, Math.min(name.length(), 100)), headers.get("host-id"), standby);
    }

    public static void scan(Inet4Address local, int prefix, String target, int timeout,
                            BindNetwork network, Receiver receiver) throws IOException {
        Set<InetAddress> destinations = new LinkedHashSet<>();
        if (target != null) destinations.add(InetAddress.getByName(target));
        if (prefix >= 0 && prefix < 31) destinations.add(broadcast(local, prefix));
        destinations.add(InetAddress.getByName("255.255.255.255"));
        try (DatagramSocket socket = openLocalSocket(local)) {
            network.bind(socket);
            socket.setBroadcast(true);
            exchange(timeout, new Transport() {
                public long now() { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime()); }
                public void send() throws IOException {
                    IOException error = null;
                    int sent = 0;
                    for (InetAddress dest : destinations) {
                        try {
                            socket.send(new DatagramPacket(QUERY, QUERY.length, dest, 9302));
                            sent++;
                        } catch (IOException failure) { error = failure; }
                    }
                    if (sent == 0 && error != null) throw error;
                }
                private final byte[] data = new byte[4096];
                public void listen(int remaining) throws IOException {
                    socket.setSoTimeout(remaining);
                    DatagramPacket reply = new DatagramPacket(data, data.length);
                    try { socket.receive(reply); } catch (SocketTimeoutException expired) { return; }
                    receiver.receive(reply.getAddress().getHostAddress(),
                            new String(data, 0, reply.getLength(), StandardCharsets.UTF_8));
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
