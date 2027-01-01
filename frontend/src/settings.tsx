import React, { createContext, useCallback, useContext, useEffect, useState } from "react";

import { OcrRegion } from "@/src/native/bridge";
import { DEFAULT_SUBTITLE_REGION } from "@/src/native/regionGeometry";
import type { ConsoleRecord } from "@/src/native/consoleRecords";
import { storage } from "@/src/utils/storage";

export type Console = ConsoleRecord;

export type TranslationMode = "subtitle" | "fullscreen" | "phone";
export type TranslationSystem = "classic" | "smart";
export type TranslationEngine = "offline" | "google_cloud" | "package" | "ai";
export type GlossaryEntry = { source: string; target: string };

export type Settings = {
  sourceLang: string;
  targetLang: string;
  engine: TranslationEngine;
  packageGoogle: boolean;
  mode: TranslationMode;
  translationSystem: TranslationSystem;
  ocrRegion: OcrRegion;
  exclusions: OcrRegion[];
  confirmations: number;
  minimumVisibleMs: number;
  ocrIntervalMs: number;
  sensitivity: number;
  repeatWindowMs: number;
  clearDelayMs: number;
  autoConnect: boolean;
  foregroundService: boolean;
  keepWifiAwake: boolean;
  keepScreenOn: boolean;
  glossary: GlossaryEntry[];
  gameId: string;
  generalArchive: boolean;
  shareEngines: boolean;
  dailyCharacters: number;
  monthlyCharacters: number;
  tvPort: number;
  tvIp: string;
  manualTv: boolean;
  consoles: Console[];
  selectedConsoleId: string | null;
};

export const DEFAULT_SETTINGS: Settings = {
  sourceLang: "en",
  targetLang: "tr",
  engine: "offline",
  packageGoogle: true,
  mode: "subtitle",
  translationSystem: "classic",
  ocrRegion: DEFAULT_SUBTITLE_REGION,
  exclusions: [],
  confirmations: 2,
  minimumVisibleMs: 700,
  ocrIntervalMs: 300,
  sensitivity: 0.5,
  repeatWindowMs: 4000,
  clearDelayMs: 2000,
  autoConnect: true,
  foregroundService: true,
  keepWifiAwake: true,
  keepScreenOn: false,
  glossary: [],
  gameId: "general",
  generalArchive: true,
  shareEngines: false,
  dailyCharacters: 10000,
  monthlyCharacters: 100000,
  tvPort: 8787,
  tvIp: "",
  manualTv: false,
  consoles: [],
  selectedConsoleId: null,
};

const KEY = "app_settings_v1";
export const PSN_ACCOUNT_KEY = "psn_account_id";

// Functional patches keep asynchronous discovery from overwriting other settings.
type SettingsPatch = Partial<Settings> | ((current: Settings) => Partial<Settings> | null);
type Ctx = { settings: Settings; ready: boolean; update: (patch: SettingsPatch) => void };
const SettingsContext = createContext<Ctx | null>(null);

export function SettingsProvider({ children }: { children: React.ReactNode }) {
  const [settings, setSettings] = useState<Settings>(DEFAULT_SETTINGS);
  const [ready, setReady] = useState(false);

  useEffect(() => {
    (async () => {
      const raw = await storage.getItem(KEY, null);
      if (typeof raw === "string") {
        try {
          const saved = JSON.parse(raw);
          const migratedDelay = saved.selectedConsoleId === undefined && saved.clearDelayMs === 1200
            ? DEFAULT_SETTINGS.clearDelayMs : saved.clearDelayMs ?? DEFAULT_SETTINGS.clearDelayMs;
          const glossary = Array.isArray(saved.glossary)
            ? saved.glossary.flatMap((entry: unknown): GlossaryEntry[] => {
              if (typeof entry === "string" && entry.trim()) return [{ source: entry.trim(), target: entry.trim() }];
              const term = entry as Partial<GlossaryEntry> | null;
              return typeof term?.source === "string" && typeof term?.target === "string"
                ? [{ source: term.source, target: term.target }] : [];
            }).slice(0, 80) : [];
          const engine = saved.engine === "package" || saved.engine === "google_cloud" || saved.engine === "ai" ? saved.engine : "offline";
          const mode: TranslationMode = saved.mode === "fullscreen" || saved.mode === "phone" ? saved.mode : "subtitle";
          const translationSystem: TranslationSystem = saved.translationSystem === "smart" ? "smart" : "classic";
          setSettings({ ...DEFAULT_SETTINGS, ...saved, engine, mode, translationSystem, glossary, clearDelayMs: migratedDelay });
        } catch {}
      }
      setReady(true);
    })();
  }, []);

  const update = useCallback((patch: SettingsPatch) => {
    setSettings((prev) => {
      const values = typeof patch === "function" ? patch(prev) : patch;
      if (values === null) return prev;
      const next = { ...prev, ...values };
      storage.setItem(KEY, JSON.stringify(next));
      return next;
    });
  }, []);

  return <SettingsContext.Provider value={{ settings, ready, update }}>{children}</SettingsContext.Provider>;
}

export function useSettings() {
  const ctx = useContext(SettingsContext);
  if (!ctx) throw new Error("useSettings must be used inside SettingsProvider");
  return ctx;
}
