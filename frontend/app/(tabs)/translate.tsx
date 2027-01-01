import { Ionicons } from "@react-native-vector-icons/ionicons";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { useEffect, useState } from "react";
import { requireOptionalNativeModule } from "expo";
import { hasNative, nativeModule } from "@/src/native/bridge";
import { useSettings } from "@/src/settings";
import { ActivityIndicator, Alert, RefreshControl, Text, useWindowDimensions, View } from "react-native";
import { KeyboardAwareScrollView } from "react-native-keyboard-controller";
import { useSafeAreaInsets } from "react-native-safe-area-context";

import { clearHistory, fetchHistory } from "@/src/api";
import { ScreenHeader } from "@/src/components/ScreenHeader";
import { Button, Card, Chip, Field, Notice, SectionTitle, StatusBadge } from "@/src/components/ui";
import { fonts, radius, space } from "@/src/fonts";
import { usesNativeTabs } from "@/src/navigation";
import { useRemotePlay } from "@/src/native/RemotePlayProvider";
import { usePipeline } from "@/src/pipeline/PipelineProvider";
import { makeStyles, useTheme } from "@/src/theme";

export default function TranslateScreen() {
  const styles = useStyles();
  const { settings, ready, update } = useSettings();
  const [version, setVersion] = useState("v4.3.0 (35)");
  useEffect(() => {
    if (!hasNative("getInstalledVersionLabel")) return;
    let mounted = true;
    void nativeModule!.getInstalledVersionLabel().then(label => {
      if (mounted) setVersion(label);
    }).catch(() => {});
    return () => { mounted = false; };
  }, []);
  const { colors } = useTheme();
  const insets = useSafeAreaInsets();
  const bottomChrome = usesNativeTabs ? insets.bottom : 0;
  const { width } = useWindowDimensions();
  const wide = width >= 900;
  const { state, ingest, clear } = usePipeline();
  const { status: live } = useRemotePlay();
  const [input, setInput] = useState("");
  const [captureOn, setCaptureOn] = useState(false);
  const [ocrError, setOcrError] = useState("");
  const [backgroundStatus, setBackgroundStatus] = useState("idle");
  const nativeCapture = requireOptionalNativeModule<{
    hasOverlayPermission(): Promise<boolean>;
    requestOverlayPermission(): Promise<void>;
    startScreenCapture(): Promise<void>;
    startBackgroundTranslation(options: string): Promise<void>;
    stopBackgroundTranslation(): Promise<void>;
    getBackgroundTranslationStatus(): Promise<{status: string; enabled: boolean; english: string; turkish: string}>;
    stopScreenCapture(): Promise<void>;
    recognizeLatestScreen(): Promise<Array<{ text: string; left: number; top: number; right: number; bottom: number }>>;
  }>("Ps5Translator");

  useEffect(() => {
    if (!captureOn || !nativeCapture) return;
    const timer = setInterval(async () => {
      try {
        const result = await nativeCapture.getBackgroundTranslationStatus();
        setBackgroundStatus(result.status);
        if (!result.enabled) setCaptureOn(false);
      } catch (e) { setOcrError(String(e)); }
    }, 2500);
    return () => clearInterval(timer);
  }, [captureOn]);

  const qc = useQueryClient();

  const { data: gta, isError: gtaError } = useQuery({
    queryKey: ["gta-session"],
    enabled: hasNative("getGtaSession"),
    queryFn: async () => JSON.parse(await nativeModule!.getGtaSession()) as {
      baseHits: number; learnedHits: number; online: number; added: number; failures: number;
      ram: number; http: number; plates: number; events: number; tracing: number; retries: number; rejected: number;
    },
    refetchInterval: 1000,
  });
  const history = useQuery({ queryKey: ["history"], queryFn: fetchHistory });
  const clearMut = useMutation({ mutationFn: clearHistory, onSuccess: () => qc.invalidateQueries({ queryKey: ["history"] }) });

  useEffect(() => {
    if (live?.historyRevision) void qc.invalidateQueries({ queryKey: ["history"] });
  }, [qc, live?.historyRevision]);

  const badge =
    state.engineState === "translating" ? "busy" : state.engineState === "error" ? "error" : state.engineState === "ok" ? "ready" : "idle";

  const current = (
    <View style={wide ? { flex: 1 } : undefined}>
      <View style={[styles.rowBetween, { marginTop: space.lg, marginBottom: space.sm }]}>
        <Text style={styles.sectionTitle}>Çeviri modu</Text>
        <Text testID="translation-version" style={styles.version}>{version}</Text>
      </View>
      <Card>
        {ready ? <View style={[styles.btnRow, { flexWrap: "wrap" }]}>
          <Chip testID="translation-mode-subtitle" label="Altyazı" selected={settings.mode === "subtitle"} onPress={() => update({ mode: "subtitle" })} />
          <Chip testID="translation-mode-phone" label="Telefon" selected={settings.mode === "phone"} onPress={() => update({ mode: "phone" })} />
          <Chip testID="translation-mode-fullscreen" label="Tam Ekran" selected={settings.mode === "fullscreen"} onPress={() => update({ mode: "fullscreen" })} />
        </View> : <ActivityIndicator color={colors.brandPrimary} />}
        <Text style={styles.meta} testID="translation-mode-detail">
          {settings.mode === "phone"
            ? "Telefon mesajları doğrudan taranır. İşiniz bitince Altyazı veya Tam Ekran’ı seçin."
            : (settings.mode === "fullscreen" ? "Tam ekran taranır." : "Seçili altyazı alanı taranır.") +
              " GTA telefonu otomatik algılanır."}
        </Text>
      </Card>

      <Card testID="gta-session">
        <Text style={styles.label}>GTA · Son PS5 oturumu</Text>
        <View style={{ flexDirection: "row", flexWrap: "wrap", rowGap: space.sm }}>
          {([["Hazır GTA", gta?.baseHits], ["Öğrenilen", gta?.learnedHits], ["RAM", gta?.ram],
            ["API isteği", gta?.http], ["Online", gta?.online], ["Yeni kayıt", gta?.added]] as const).map(([label, value]) =>
            <View key={label} style={{ width: "33.33%" }}>
              <Text style={styles.version}>{gtaError || value == null ? "—" : value.toLocaleString("tr-TR")}</Text>
              <Text style={styles.meta}>{label}</Text>
            </View>
          )}
        </View>
        <Text style={styles.meta}>Elenen plaka {gta?.plates ?? 0} · Tekrar {gta?.retries ?? 0} · Şüpheli kayıt {gta?.rejected ?? 0}</Text>
        {!!gta?.failures && <Text style={styles.meta}>{gta.failures} çeviri kaydedilemedi.</Text>}
        {hasNative("setGtaTrace") && <View style={styles.rowBetween}>
          <Chip testID="gta-trace" label={gta?.tracing ? "Tanılamayı durdur" : "Tanılamayı başlat"}
            selected={!!gta?.tracing} onPress={async () => {
              try {
                await nativeModule!.setGtaTrace(!gta?.tracing);
                await qc.invalidateQueries({ queryKey: ["gta-session"] });
              } catch { Alert.alert("Tanılama değiştirilemedi."); }
            }} />
          <Chip testID="gta-export" label="Dışa aktar" selected={false} onPress={async () => {
            try { await nativeModule!.exportGtaTrace(); }
            catch { Alert.alert("Tanılama dosyası yazılamadı."); }
          }} />
        </View>}
        <Text style={styles.meta}>Tanılama {gta?.events ?? 0} / 1.600 olay · {gta?.tracing ? "Kayıt açık" : "Kayıt durdu"}. Oturum değişmeden dışa aktar. Metin, görüntü ve anahtar kaydedilmez.</Text>
      </Card>
      <SectionTitle title="Canlı altyazı" />
      <Card testID="current-subtitle-card">
        <View style={styles.rowBetween}>
          <Text style={styles.label}>Algılanan İngilizce</Text>
          <StatusBadge kind={badge} testID="engine-state-badge" />
        </View>
        <Text testID="detected-english-text" style={styles.en}>
          {(live?.active ? live.english : state.english) || "Henüz metin yok"}
        </Text>
        <View style={styles.divider} />
        <Text style={styles.label}>Türkçe çeviri</Text>
        <Text testID="turkish-translation-text" style={styles.tr}>
          {live?.active ? live.turkish || "—" : state.engineState === "translating" && !state.turkish ? "Çevriliyor…" : state.turkish || "—"}
        </Text>
        {state.error ? <Notice kind="error" text={state.error} testID="translation-error" /> : null}
        <Text testID="pipeline-last-event" style={styles.meta}>
          {state.lastEvent}
          {state.lastLatencyMs != null ? ` · ${state.lastLatencyMs} ms${state.lastCached ? " (önbellek)" : ""}` : ""}
        </Text>
        <Button testID="clear-translation-button" label="Çeviriyi temizle" icon="close-circle-outline" variant="secondary" onPress={clear} disabled={live?.active} />
      </Card>

      <SectionTitle title="Manuel test mesajı" />
      <Card testID="tv-payload-card">
        <Text testID="tv-payload-text" style={styles.mono}>
          {state.lastPayload ?? '{"text":""}'}
        </Text>
        {state.payloadStatus === "sent" ? <Notice kind="success" text="TV'ye gönderildi." testID="tv-payload-sent" /> : null}
        {state.payloadStatus === "duplicate" ? <Notice kind="info" text="Aynı altyazı zaten TV'de; tekrar gönderilmedi." testID="tv-payload-duplicate" /> : null}
        {state.payloadStatus === "no_clients" ? <Notice kind="warning" text="Bağlı TV yok; TV bağlandığında bu altyazı otomatik gönderilecek." testID="tv-payload-no-clients" /> : null}
        {state.payloadStatus === "not_running" ? <Notice kind="warning" text="TV sunucusu kapalı. Durum sekmesinden başlatın." testID="tv-payload-not-running" /> : null}
        {state.payloadStatus === "no_native" ? (
          <Notice kind="warning" text="Gönderilmedi: TV sunucusu yalnızca Android APK'da çalışır (Expo Go / web önizlemede yok)." testID="tv-payload-not-sent" />
        ) : null}
      </Card>

      <SectionTitle title="Tablet ekranını çevir" subtitle="Android ekran paylaşımı izni gerekir" />
      <Card>
        <Button label="Ekran üstü gösterim izni ver" icon="layers-outline"
          disabled={!nativeCapture}
          onPress={async () => {
            if (!(await nativeCapture?.hasOverlayPermission())) await nativeCapture?.requestOverlayPermission();
          }} />
        <View style={styles.btnRow}>
          <Button label="Ekran okumayı başlat" icon="scan-outline"
            disabled={!nativeCapture || captureOn || live?.active}
            onPress={async () => {
              try {
                if (!(await nativeCapture?.hasOverlayPermission())) {
                  setOcrError("Önce ekran üstü gösterim iznini verin.");
                  return;
                }
                const { engine, packageGoogle, glossary, dailyCharacters, monthlyCharacters, translationSystem } = settings;
                if (engine === "google_cloud" || (engine === "package" && packageGoogle)) {
                  const confirmed = await new Promise<boolean>(resolve => Alert.alert(
                    "Google Cloud ile ekran çevirisi",
                    engine === "package" ? "Arşivde bulunmayan metinler Google Cloud’a gönderilir ve API kullanımı ücretli olabilir." : "Ekranda okunan metinler Google Cloud’a gönderilir ve API kullanımı ücretli olabilir.",
                    [{ text: "İptal", onPress: () => resolve(false) }, { text: "Başlat", onPress: () => resolve(true) }],
                    { cancelable: false },
                  ));
                  if (!confirmed) return;
                }
                await nativeCapture?.startBackgroundTranslation(JSON.stringify({
                  engine, packageGoogle, glossary, dailyCharacters, monthlyCharacters, translationSystem,
                }));
                await nativeCapture?.startScreenCapture();
                setOcrError("");
                setCaptureOn(true);
              } catch (e) {
                await nativeCapture?.stopBackgroundTranslation().catch(() => {});
                setOcrError(String(e));
              }
            }} style={{ flex: 1 }} />
          <Button label="Durdur" icon="stop-circle-outline" variant="secondary"
            disabled={!captureOn}
            onPress={async () => {
              setCaptureOn(false);
              await nativeCapture?.stopBackgroundTranslation();
              await nativeCapture?.stopScreenCapture();
            }} style={{ flex: 1 }} />
        </View>
        <Text style={styles.meta}>{captureOn ? `Arka plan çevirisi: ${backgroundStatus}` : "Ekran OCR taraması kapalı"}</Text>
        {!nativeCapture ? <Notice kind="warning" text="Bu özellik için native Android APK gerekir." /> : null}
        {ocrError ? <Notice kind="error" text={ocrError} /> : null}
      </Card>

      <SectionTitle title="Metinle çeviriyi test et" />
      <Card>
        <Field
          testID="manual-ocr-input"
          label="OCR metni (İngilizce)"
          placeholder="Örn: Kratos, we must reach the summit before nightfall."
          value={input}
          onChangeText={setInput}
          multiline
          style={{ minHeight: 72, paddingTop: space.md, textAlignVertical: "top" }}
        />
        <View style={styles.btnRow}>
          <Button testID="manual-ocr-submit-button" label="Hatta gönder" icon="send-outline" onPress={() => ingest(input)} disabled={!input.trim() || live?.active} style={{ flex: 1 }} />
          <Button testID="manual-ocr-empty-button" label="Altyazı kayboldu" icon="eye-off-outline" variant="secondary" onPress={() => ingest("")} disabled={live?.active} style={{ flex: 1 }} />
        </View>
        <Text testID="pipeline-stats" style={styles.meta}>
          Alınan {state.stats.received} · Çevrilen {state.stats.translated} · Tekrar atlanan {state.stats.skippedSame} · Filtrelenen {state.stats.ignored}
        </Text>
      </Card>
    </View>
  );

  const historyView = (
    <View style={wide ? { flex: 1 } : undefined}>
      <View style={[styles.rowBetween, { marginTop: space.xl, marginBottom: space.md }]}>
        <Text style={styles.sectionTitle}>Son altyazılar</Text>
        <Button testID="clear-history-button" label="Geçmişi temizle" variant="danger" icon="trash-outline" onPress={() => clearMut.mutate()} loading={clearMut.isPending} style={{ minHeight: 44 }} />
      </View>
      {clearMut.isError ? <Notice kind="error" text="Geçmiş temizlenemedi." /> : null}
      {history.isLoading ? (
        <ActivityIndicator color={colors.brandPrimary} />
      ) : history.isError ? (
        <Notice kind="error" text={`Geçmiş yüklenemedi: ${(history.error as Error).message}`} testID="history-error" />
      ) : !history.data?.length ? (
        <Card testID="history-empty">
          <Ionicons name="chatbubble-ellipses-outline" size={28} color={colors.muted} />
          <Text style={styles.meta}>Henüz çeviri yok. Oyun içi metin bekleniyor.</Text>
        </Card>
      ) : (
        <View style={{ gap: space.sm }} testID="history-list">
          {history.data.map((h) => (
            <View key={h.id} style={styles.histItem} testID={`history-item-${h.id}`}>
              <Text style={styles.histEn}>{h.source_text}</Text>
              <Text style={styles.histTr}>{h.translated_text}</Text>
              <Text style={styles.meta}>
                {new Date(h.created_at).toLocaleTimeString("tr-TR")}{h.latency_ms != null ? ` · ${h.latency_ms} ms` : ""}{h.cached ? " · önbellek" : ""}
              </Text>
            </View>
          ))}
        </View>
      )}
    </View>
  );

  return (
    <View style={styles.root} testID="translate-screen">
      <ScreenHeader title="Çeviri" subtitle="EN → TR" />
      <KeyboardAwareScrollView
        bottomOffset={24}
        keyboardShouldPersistTaps="handled"
        contentContainerStyle={[styles.content, { paddingBottom: bottomChrome + space.xl }]}
        refreshControl={<RefreshControl refreshing={history.isRefetching} onRefresh={() => { void history.refetch(); }} tintColor={colors.brandPrimary} />}
      >
        {wide ? (
          <View style={{ flexDirection: "row", gap: space.xl }}>
            {current}
            {historyView}
          </View>
        ) : (
          <>
            {current}
            {historyView}
          </>
        )}
      </KeyboardAwareScrollView>
    </View>
  );
}

const useStyles = makeStyles((c) => ({
  root: { flex: 1, backgroundColor: c.surface },
  content: { paddingHorizontal: space.lg, maxWidth: 1300, width: "100%", alignSelf: "center" },
  rowBetween: { flexDirection: "row", justifyContent: "space-between", alignItems: "center", gap: space.md },
  label: { fontFamily: fonts.textMedium, fontSize: 12, color: c.muted, textTransform: "uppercase", letterSpacing: 0.6 },
  en: { fontFamily: fonts.text, fontSize: 16, lineHeight: 23, color: c.onSurfaceSecondary },
  tr: { fontFamily: fonts.textSemi, fontSize: 24, lineHeight: 32, color: c.onSurface },
  divider: { height: 1, backgroundColor: c.divider },
  version: { fontFamily: fonts.textSemi, fontSize: 15, color: c.brandPrimary },
  meta: { fontFamily: fonts.text, fontSize: 12, color: c.muted },
  mono: { fontFamily: "SpaceMono", fontSize: 13, color: c.info },
  btnRow: { flexDirection: "row", gap: space.sm },
  sectionTitle: { fontFamily: fonts.display, fontSize: 22, color: c.onSurface, letterSpacing: 0.5, textTransform: "uppercase" },
  histItem: { backgroundColor: c.surfaceSecondary, borderRadius: radius.md, borderWidth: 1, borderColor: c.border, padding: space.md, gap: 4 },
  histEn: { fontFamily: fonts.text, fontSize: 13, color: c.muted },
  histTr: { fontFamily: fonts.textSemi, fontSize: 16, color: c.onSurface },
}));