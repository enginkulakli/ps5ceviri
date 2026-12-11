import test from "node:test";
import assert from "node:assert/strict";
import { displayedTvAddress, newestSnapshot } from "../../frontend/src/tv/tvConnection.ts";

test("Only the effective native address appears in automatic mode", () => {
  const saved = "192.168.1.8";
  assert.equal(displayedTvAddress(false, null, saved), "");
  assert.equal(displayedTvAddress(false, "192.", saved, "192.168.1.4"), "192.168.1.4");
  assert.equal(displayedTvAddress(true, "192.", saved, "192.168.1.4"), "192.");
  assert.equal(displayedTvAddress(true, null, saved), saved);
});

test("Late snapshots cannot overwrite a DHCP change or restore an expired LAN", () => {
  const a = { revision: 1, allowedIp: "192.168.1.8" };
  const b = { revision: 2, allowedIp: "192.168.1.4" };
  const reset = { revision: 3, allowedIp: null };
  for (const delivery of [[a, b, reset], [reset, a, b], [b, a, reset]]) {
    assert.deepEqual(delivery.reduce(newestSnapshot, null), reset);
  }
});
