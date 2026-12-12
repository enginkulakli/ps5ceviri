import test from "node:test";
import assert from "node:assert/strict";
import { displayedTvAddress, newestSnapshot } from "../../frontend/src/tv/tvConnection.ts";

test("Show the connected peer, LAN candidate or saved address without treating them as verified", () => {
  const saved = "192.168.1.8";
  const moved = "192.168.1.4";
  const state = { clientIps: [], verifiedTvIp: null, candidateIp: null, lastKnownTvIp: null };
  const show = (values, manual = false, draft = null) => displayedTvAddress(manual, draft, saved, { ...state, ...values });
  assert.deepEqual(show({}), { value: saved, label: "Kayıtlı TV adresi · doğrulama bekleniyor" });
  assert.equal(show({ lastKnownTvIp: moved }).value, moved);
  assert.equal(show({ candidateIp: moved }).value, moved);
  assert.match(show({ candidateIp: moved }).label, /bekleniyor/);
  assert.equal(show({ clientIps: [saved], candidateIp: moved }).value, saved);
  assert.equal(show({ verifiedTvIp: moved, clientIps: [saved] }).value, moved);
  assert.equal(show({ verifiedTvIp: moved }, true, "192.").value, "192.");
  assert.equal(show({ verifiedTvIp: moved }, true).value, saved);
});

test("Late snapshots cannot overwrite a DHCP change or restore an expired LAN", () => {
  const a = { revision: 1, allowedIp: "192.168.1.8" };
  const b = { revision: 2, allowedIp: "192.168.1.4" };
  const reset = { revision: 3, allowedIp: null };
  for (const delivery of [[a, b, reset], [reset, a, b], [b, a, reset]]) {
    assert.deepEqual(delivery.reduce(newestSnapshot, null), reset);
  }
});
