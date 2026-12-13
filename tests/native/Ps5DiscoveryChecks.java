package expo.modules.ps5translator;

import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;

public final class Ps5DiscoveryChecks {
    private static void require(boolean value) {
        if (!value) throw new AssertionError();
    }

    private static void checkSocketLifecycle(Inet4Address local) throws Exception {
        java.util.List<DatagramSocket> occupied = new java.util.ArrayList<>();
        try {
            for (int port = 9303; port <= 9319; port++) {
                occupied.add(new DatagramSocket(port, local));
                final int expected = port + 1;
                ConsoleDdp.scan(local, 32, local.getHostAddress(), 10, socket -> {
                    require(socket.isBound() && !socket.isClosed());
                    int actual = socket.getLocalPort();
                    require(expected == 9320 ? actual > 0 && (actual < 9303 || actual > 9319) : actual == expected);
                }, (address, message) -> {});
            }
        } finally {
            for (DatagramSocket socket : occupied) socket.close();
        }

        CountDownLatch firstBound = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        FutureTask<Void> first = new FutureTask<>(() -> {
            ConsoleDdp.scan(local, 32, local.getHostAddress(), 20, socket -> {
                require(socket.getLocalPort() == 9303);
                firstBound.countDown();
                try { require(release.await(3, TimeUnit.SECONDS)); }
                catch (InterruptedException e) { throw new java.io.IOException(e); }
            }, (address, message) -> {});
            return null;
        });
        new Thread(first).start();
        try {
            require(firstBound.await(3, TimeUnit.SECONDS));
            ConsoleDdp.scan(local, 32, local.getHostAddress(), 20, s -> require(s.getLocalPort() == 9304), (a,m) -> {});
        } finally { release.countDown(); }
        first.get(3, TimeUnit.SECONDS);

        // A network binding error is different from an unavailable source port.
        DatagramSocket[] failed = new DatagramSocket[1];
        try {
            ConsoleDdp.scan(local, 32, local.getHostAddress(), 20, s -> {
                failed[0] = s;
                throw new BindException("network disappeared");
            }, (a,m) -> {});
            throw new AssertionError("network binding failure was hidden");
        } catch (BindException expected) { require(failed[0].isClosed()); }
        for (int i = 0; i < 3; i++) {
            ConsoleDdp.scan(local, 32, local.getHostAddress(), 20, s -> require(s.getLocalPort() == 9303), (a,m) -> {});
        }
        System.out.println("DDP: occupied source ports, ephemeral fallback, overlapping scans, timeout and recovery passed");
    }

    private static void checkMovedConsole() throws Exception {
        Inet4Address tablet = (Inet4Address) InetAddress.getByName("127.0.0.10");
        InetAddress moved = InetAddress.getByName("127.0.0.13");
        ConsoleDdp.Log log = new ConsoleDdp.Log();
        String[] discovered = {null};
        try (DatagramSocket server = new DatagramSocket(9302, moved)) {
            server.setSoTimeout(3000);
            FutureTask<Void> console = new FutureTask<>(() -> {
                DatagramPacket packet = new DatagramPacket(new byte[256], 256);
                server.receive(packet); // only unicast to the new address reaches this socket
                require(packet.getAddress().equals(tablet));
                require(java.util.Arrays.equals(ConsoleDdp.QUERY,
                    java.util.Arrays.copyOf(packet.getData(), packet.getLength())));
                for (String msg : new String[]{"untrusted-payload",
                        "HTTP/1.1 200 OK\ndevice-discovery-protocol-version:00030010\nhost-type:other\nhost-name:private-name"}) {
                    byte[] bytes = msg.getBytes(StandardCharsets.US_ASCII);
                    server.send(new DatagramPacket(bytes, bytes.length, packet.getSocketAddress()));
                }
                return null;
            });
            new Thread(console).start();
            ConsoleDdp.scan(tablet, 28, "127.0.0.8", 1400, socket -> {},
                (ip, msg) -> discovered[0] = ip, log, null);
            console.get(3, TimeUnit.SECONDS);
        }
        require(moved.getHostAddress().equals(discovered[0]));
        require(log.unicast == 12 && log.directed > 0 && log.broadcasts > 0);
        require(log.broadcastAddresses.contains("127.0.0.15") && log.received == 2);
        require(log.responders.contains("127.0.0.13") && log.rejected.size() == 1);
        require(!log.describe().contains("private-name") && !log.describe().contains("untrusted-payload"));
        ConsoleDdp.Log empty = new ConsoleDdp.Log();
        ConsoleDdp.scan(tablet, 32, null, 80, socket -> {}, (ip, msg) -> {
            throw new AssertionError("Unexpected peer");
        }, empty, null);
        require(empty.received == 0 && empty.timeouts > 0 && empty.unicast == 0);
        System.out.println("DDP: moved .8 to .13, bounded unicast, broadcast sends, rejected datagram, empty scan and log privacy passed");
    }

    public static void main(String[] args) throws Exception {
        String ready = "HTTP/1.1 200 OK\nhost-type:PS5\nhost-id:aabbccddeeff\nhost-name:Living room";
        require(!ConsoleDdp.parse(ready).standby);
        require(ConsoleDdp.parse(ready.replace("200 OK", "620 Server Standby")).standby);
        require(ConsoleDdp.parse(ready.replace("host-type:PS5", "device-discovery-protocol-version:00030010")).identity.equals("aabbccddeeff"));
        require(ConsoleDdp.parse(ready.replace("PS5", "PS4")) == null);
        require(ConsoleDdp.parse(ready.replace("200", "500")) == null);
        System.out.println("DDP: ready, standby, version fallback, wrong type and invalid status passed");
        Inet4Address local = (Inet4Address) InetAddress.getByName("10.32.9.3");
        require(ConsoleDdp.broadcast(local, 20).getHostAddress().equals("10.32.15.255"));
        require(ConsoleDdp.broadcast(local, 27).getHostAddress().equals("10.32.9.31"));
        System.out.println("DDP: /20 and /27 broadcast passed");
        java.util.List<Long> sends = new java.util.ArrayList<>();
        ConsoleDdp.exchange(1200, new ConsoleDdp.Transport() {
            long time;
            public long now() { return time; }
            public void send() { sends.add(time); }
            public void listen(int remaining) { time += remaining; }
        });
        require(sends.equals(java.util.List.of(0L, 300L, 750L)));
        require(new String(ConsoleDdp.QUERY, StandardCharsets.US_ASCII).equals(
                "SRCH * HTTP/1.1\ndevice-discovery-protocol-version:00030010\n\0"));
        System.out.println("DDP: packet loss, retry deadlines and wire bytes passed");
        if (args.length > 0 && args[0].equals("--offline")) return;
        Inet4Address loopback = (Inet4Address) InetAddress.getByName("127.0.0.1");
        if (args.length > 0 && args[0].equals("--occupied-port")) {
            try (DatagramSocket held = new DatagramSocket(9303, loopback)) {
                ConsoleDdp.scan(loopback, 32, "127.0.0.1", 100, socket -> {}, (a,m) -> {});
            }
            System.out.println("Occupied-port scan completed");
            return;
        }
        checkSocketLifecycle(loopback);
        checkMovedConsole();
        try (DatagramSocket server = new DatagramSocket(new InetSocketAddress(loopback, 9302))) {
            server.setSoTimeout(2000);
            FutureTask<Void> responder = new FutureTask<>(() -> {
                DatagramPacket packet = new DatagramPacket(new byte[256], 256);
                server.receive(packet); // drop the first request
                server.receive(packet);
                String query = new String(packet.getData(), 0, packet.getLength(), StandardCharsets.US_ASCII);
                require(query.equals("SRCH * HTTP/1.1\ndevice-discovery-protocol-version:00030010\n\0"));
                require(packet.getPort() >= 9303 && packet.getPort() <= 9319);
                byte[] answer = "HTTP/1.1 620 Server Standby\nhost-type:PS5\n".getBytes(StandardCharsets.US_ASCII);
                server.send(new DatagramPacket(answer, answer.length, packet.getAddress(), packet.getPort()));
                return null;
            });
            new Thread(responder).start();
            boolean[] received = {false};
            ConsoleDdp.scan(loopback, 32, loopback.getHostAddress(), 650, socket -> {},
                (ip, msg) -> received[0] |= ip.equals("127.0.0.1") && msg.contains("620"));
            responder.get(2, TimeUnit.SECONDS);
            require(received[0]);
        }
        System.out.println("DDP: real UDP loss/retry/response passed");
    }
}
