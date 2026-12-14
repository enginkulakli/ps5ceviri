package expo.modules.ps5translator;

import java.util.HashMap;
import java.util.Map;

/** A discovery proof authorizes one incoming subtitle socket on this LAN. */
final class TvPeerAccess {
    private final Map<String, String> addresses = new HashMap<>();
    private final Map<String, Long> deadlines = new HashMap<>();
    private long epoch;
    private String selected;
    private String manualAddress;
    private boolean manual;

    synchronized long resetLan() {
        addresses.clear();
        deadlines.clear();
        return ++epoch;
    }

    synchronized long epoch() { return epoch; }

    synchronized boolean verified(long generation, String id, String address, long now) {
        if (generation != epoch) return false;
        addresses.entrySet().removeIf(peer -> !id.equals(peer.getKey()) && address.equals(peer.getValue()));
        addresses.put(id, address);
        deadlines.put(id, now + 20_000);
        return true;
    }

    synchronized void configure(String id, boolean manual, String manualAddress) {
        selected = id;
        this.manual = manual;
        this.manualAddress = manualAddress;
    }

    // Resolve ownership before discarding the live proof. A recycled DHCP
    // address now verified for another TV must not revoke that TV.
    synchronized String forget(String id, String savedAddress) {
        String address = addresses.remove(id);
        deadlines.remove(id);
        if (id.equals(selected)) selected = null;
        if (address == null) address = savedAddress;
        if (address == null || addresses.containsValue(address)) return null;
        if (address.equals(manualAddress)) manualAddress = null;
        return address;
    }

    synchronized String selectedVerifiedAddress() { return addresses.get(selected); }

    synchronized String effectiveAddress() { return manual ? manualAddress : addresses.get(selected); }

    synchronized boolean admit(String address, long now) {
        if (!address.equals(effectiveAddress())) return false;
        if (manual) return true;
        Long until = deadlines.remove(selected);
        return until != null && now <= until;
    }
}
