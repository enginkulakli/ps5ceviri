type TvAddresses = {
  verifiedTvIp: string | null;
  clientIps: string[];
  candidateIp: string | null;
  lastKnownTvIp: string | null;
};

export function displayedTvAddress(manual: boolean, draft: string | null, saved: string, state?: TvAddresses | null) {
  if (manual) return { value: draft ?? saved, label: "Manuel TV IP adresi" };
  if (state?.verifiedTvIp) return { value: state.verifiedTvIp, label: "Doğrulanmış TV IP adresi" };
  if (state?.clientIps.length === 1) return { value: state.clientIps[0], label: "Mevcut bağlantı · TV IP adresi" };
  if (state?.candidateIp) return { value: state.candidateIp, label: "Ağda görülen adres · doğrulama bekleniyor" };
  const lastKnown = state?.lastKnownTvIp || saved;
  return { value: lastKnown, label: lastKnown ? "Kayıtlı TV adresi · doğrulama bekleniyor" : "TV IP adresi" };
}

export function newestSnapshot<T extends { revision: number }>(previous: T | null, next: T): T {
  return previous && previous.revision > next.revision ? previous : next;
}
