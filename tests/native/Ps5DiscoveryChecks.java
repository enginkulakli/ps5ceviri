package expo.modules.ps5translator;

import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;

public final class Ps5DiscoveryChecks {
    private static void require(boolean value) {
        if (!value) throw new AssertionError();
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
