package expo.modules.ps5translator;

public final class TvDiscoveryChecks {
    private static void require(boolean value) {
        if (!value) throw new AssertionError();
    }

    public static void main(String[] args) throws Exception {
        TvPeerAccess policy = new TvPeerAccess();
        String old = "192.168.1.8", moved = "192.168.1.4";
        for (int order = 0; order < 30; order++) {
            long epoch = policy.resetLan();
            policy.configure("tv", false, old);
            require(!policy.admit(old, 0));
            require(policy.verified(epoch, "tv", old, 5));
            if (order % 2 == 0) policy.verified(epoch, "other", moved, 6);
            require(policy.verified(epoch, "tv", moved, 10));
            if (order % 2 != 0) policy.verified(epoch, "other", old, 11);
            require(!policy.admit(old, 12) && policy.admit(moved, 12));
            require(!policy.admit(moved, 13));
            policy.resetLan();
            require(!policy.verified(epoch, "tv", old, 14) && !policy.admit(moved, 15));
            policy.configure("tv", true, old);
            require(policy.admit(old, 16) && !policy.admit(moved, 16));
        }
        long rev = policy.resetLan();
        policy.configure("tv", false, null);
        require(policy.verified(rev, "tv", old, 5));
        require(policy.verified(rev, "tv", moved, 6));
        require(policy.verified(rev, "other", old, 7));
        require(moved.equals(policy.forget("tv", old)));
        require(!policy.admit(moved, 8));
        policy.configure("other", false, null);
        require(policy.admit(old, 8));
        require(policy.forget("tv", old) == null);
        require(old.equals(policy.effectiveAddress()));
        System.out.println("TV policy: 30 orderings passed; moved ID, removal and recycled IP passed");
    }
}

