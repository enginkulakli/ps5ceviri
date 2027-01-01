import { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState, type ReactNode } from "react";
import { AppState } from "react-native";

import { hasNative, nativeModule, type RemotePlayStatus } from "@/src/native/bridge";
import { applyConsoleDiscovery, applyPairingRecords, credentialSlot, confirmSessionAddress } from "@/src/native/consoleRecords";
import { useSettings } from "@/src/settings";
import { useTvServer } from "@/src/tv/TvServerProvider";

const RemotePlayContext = createContext<{
  status: RemotePlayStatus | null;
  busy: boolean;
  error: string | null;
  toggle: () => Promise<void>;
  discoverConsoles: () => Promise<string>;
  discoveryLog: string;
  discoveryError: string | null;
} | null>(null);

export function RemotePlayProvider({ children }: { children: ReactNode }) {
  const { settings, ready, update } = useSettings();
  const tv = useTvServer();
  const [status, replaceStatus] = useState<RemotePlayStatus | null>(null);
  const setStatus = useCallback((next: RemotePlayStatus) => {
    replaceStatus(prev => !prev || next.revision > prev.revision ||
      (next.revision === prev.revision && (next.overlayClients !== prev.overlayClients ||
        (next.historyRevision ?? 0) > (prev.historyRevision ?? 0))) ? next : prev);
  }, []);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [discoveryError, setDiscoveryError] = useState<string | null>(null);
  const [discoveryLog, setDiscoveryLog] = useState("");
  const discovery = useRef<Promise<string> | null>(null);
  const latest = useRef(settings);
  latest.current = settings;
  const hasSavedConsoles = settings.consoles.some(console => console.registered);
  const { mode, translationSystem, sourceLang, targetLang, engine, packageGoogle, ocrRegion, exclusions, ocrIntervalMs, clearDelayMs, minimumVisibleMs,
    sensitivity, confirmations, glossary, gameId, generalArchive, shareEngines, dailyCharacters, monthlyCharacters } = settings;
  const settingsJson = useMemo(() => JSON.stringify({
    mode, translationSystem, sourceLang, targetLang, engine, packageGoogle, region: ocrRegion, exclusions, intervalMs: ocrIntervalMs, ttlMs: clearDelayMs,
    minimumMs: minimumVisibleMs, sensitivity, confirmations, glossary, gameId, generalArchive, shareEngines, dailyCharacters, monthlyCharacters,
  }), [mode, translationSystem, sourceLang, targetLang, engine, packageGoogle, ocrRegion, exclusions, ocrIntervalMs, clearDelayMs, minimumVisibleMs, sensitivity, confirmations, glossary, gameId, generalArchive, shareEngines, dailyCharacters, monthlyCharacters]);
  const active = status?.active;

  useEffect(() => {
    if (!ready || !hasNative("setKeepScreenOn")) return;
    void nativeModule!.setKeepScreenOn(settings.keepScreenOn).catch(() => {});
    return () => { void nativeModule!.setKeepScreenOn(false).catch(() => {}); };
  }, [ready, settings.keepScreenOn]);

  useEffect(() => {
    if (ready && hasNative("setTranslationSystem")) {
      void nativeModule!.setTranslationSystem(translationSystem).catch(() => {});
    }
  }, [ready, translationSystem]);

  useEffect(() => {
    if (ready && active && hasNative("updateTranslation")) void nativeModule!.updateTranslation(settingsJson).catch((cause) => setError(cause instanceof Error ? cause.message : String(cause)));
  }, [ready, active, settingsJson]);

  useEffect(() => {
    const bridge = nativeModule;
    if (!bridge || !hasNative("getRemotePlayStatus")) return;
    let alive = true;
    let fetching = false;
    const refresh = async () => {
      if (!alive || fetching || AppState.currentState === "background") return;
      fetching = true;
      try {
        const snapshot = await bridge.getRemotePlayStatus();
        if (alive) setStatus(snapshot);
      } catch {
        // An RN bridge reload can interrupt a poll. The next poll reads the native service.
      } finally {
        fetching = false;
      }
    };
    void refresh();
    const timer = setInterval(refresh, 650);
    const subscription = AppState.addEventListener("change", (state) => {
      if (state === "active") void refresh();
    });
    return () => { alive = false; clearInterval(timer); subscription.remove(); };
  }, []);

  useEffect(() => {
    const bridge = nativeModule;
    if (!ready || !bridge || !hasNative("getConsolePairing")) return;
    let alive = true;
    const references = new Set(settings.consoles.map(credentialSlot));
    Promise.allSettled([...references].map(reference => bridge.getConsolePairing(reference))).then(results => {
      if (!alive) return;
      const pairings = results.flatMap(result => result.status === "fulfilled" ? [result.value] : []);
      update(current => {
        const next = applyPairingRecords(current, pairings);
        return next.selectedConsoleId !== current.selectedConsoleId || next.consoles.length !== current.consoles.length ||
          next.consoles.some((console, index) => console !== current.consoles[index]) ? next : null;
      });
    }).catch(() => {});
    return () => { alive = false; };
  }, [ready, settings.consoles, update]);

  const discoverConsoles = useCallback(() => {
    if (discovery.current) return discovery.current;
    const bridge = nativeModule;
    if (!bridge || !hasNative("discoverConsoles") || !hasNative("getConsolePairing")) return Promise.reject(new Error("PS5 keşfi kullanılamıyor."));
    setDiscoveryError(null);
    discovery.current = (async () => {
      const before = latest.current;
      const selected = before.consoles.find(console => console.id === before.selectedConsoleId);
      const network = await bridge.getDiscoveryNetwork();
      const { consoles: found, log, summary } = await bridge.discoverConsoles(2600, selected?.host ?? null, selected?.identity ?? null);
      setDiscoveryLog(log);
      if (!found.length) throw new Error(summary);
      const identities = [...new Set(found.flatMap(console => console.identity ? [console.identity] : []))];
      const results = await Promise.allSettled(identities.map(identity => bridge.getConsolePairing("mac-" + identity)));
      const pairings = results.flatMap(result => result.status === "fulfilled" ? [result.value] : []);
      if (!network || await bridge.getDiscoveryNetwork() !== network) {
        const reason = "Ağ değişti. PS5 keşfini yeniden başlatın.";
        setDiscoveryLog(log + "\n" + reason);
        throw new Error(reason);
      }
      update(current => current.consoles === before.consoles && current.selectedConsoleId === before.selectedConsoleId
        ? applyConsoleDiscovery(current, found, pairings) : null);
      return summary;
    })().catch(cause => {
      setDiscoveryError(cause instanceof Error ? cause.message : "PS5 ağ araması tamamlanamadı.");
      throw cause;
    }).finally(() => { discovery.current = null; });
    return discovery.current;
  }, [update]);

  useEffect(() => {
    if (!ready || !hasSavedConsoles) return;
    const search = () => void discoverConsoles().catch(() => {});
    if (AppState.currentState !== "background") search();
    const subscription = AppState.addEventListener("change", state => { if (state === "active") search(); });
    return () => subscription.remove();
  }, [ready, hasSavedConsoles, discoverConsoles]);

  const { confirmedHost: host, pairingReference, consoleIdentity } = status ?? {};
  useEffect(() => {
    if (!ready || !host || !pairingReference) return;
    update(current => confirmSessionAddress(current, pairingReference, host, consoleIdentity ?? null));
  }, [ready, host, pairingReference, consoleIdentity, update]);

  const toggle = async () => {
    if (!nativeModule || busy) return;
    setBusy(true);
    setError(null);
    try {
      if (status?.active) {
        await nativeModule.stopSession();
      } else {
        const selected = settings.consoles.find((console) => console.id === settings.selectedConsoleId)
          ?? settings.consoles.find((console) => console.registered);
        if (!selected?.registered) throw new Error("Bağlantı sekmesinde bir PS5 seçip eşleştirin.");
        await nativeModule.startSession(selected.host, { settingsJson, manualAddress: selected.manualAddress, keepWifiAwake: settings.keepWifiAwake, pairingReference: credentialSlot(selected) });
        if (!tv.state?.running && tv.busy !== "start") void tv.start();
      }
      setStatus(await nativeModule.getRemotePlayStatus());
    } catch (cause) {
      setError(cause instanceof Error ? cause.message : String(cause));
    } finally {
      setBusy(false);
    }
  };

  return <RemotePlayContext.Provider value={{ status, busy, error, toggle, discoverConsoles, discoveryError, discoveryLog }}>{children}</RemotePlayContext.Provider>;
}

export function useRemotePlay() {
  const state = useContext(RemotePlayContext);
  if (!state) throw new Error("RemotePlayProvider is required");
  return state;
}
