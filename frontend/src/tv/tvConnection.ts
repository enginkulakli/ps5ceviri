export function displayedTvAddress(manual: boolean, draft: string | null, saved: string, verified?: string | null) {
  return manual ? draft ?? saved : verified ?? "";
}

export function newestSnapshot<T extends { revision: number }>(previous: T | null, next: T): T {
  return previous && previous.revision > next.revision ? previous : next;
}
