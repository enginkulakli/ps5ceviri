import { useEffect, useRef, useState } from "react";
import { Alert, Linking, Text, View } from "react-native";

import { Button, Card, Field, Notice, StatusBadge } from "@/src/components/ui";
import { fonts, radius, space } from "@/src/fonts";
import { hasNative, nativeModule, NATIVE_REQUIRED_MESSAGE, type TvDiscoveryState } from "@/src/native/bridge";
import { useSettings } from "@/src/settings";
import { makeStyles } from "@/src/theme";
import { useTvServer } from "@/src/tv/TvServerProvider";

const fmtTime = (ms: number) => (ms > 0 ? new Date(ms).toLocaleTimeString("tr-TR") : "—");

export function TvServerPanel({ idPrefix, showManual = true }: { idPrefix: string; showManual?: boolean }) {
  const styles = useStyles();
  const tv = useTvServer();
  const { settings, update } = useSettings();
  const revision = useRef(0);
  const [deleting, setDeleting] = useState<string | null>(null);
  const s = tv.state;
  const [manual, setManual] = useState("");
  const [explain, setExplain] = useState(false);
  const [discovery, setDiscovery] = useState<TvDiscoveryState | null>(null);
  const [pairingId, setPairingId] = useState<string | null>(null);
  const [pairingCode, setPairingCode] = useState("");
  const [pairingStatus, setPairingStatus] = useState<{ id: string; error?: string } | null>(null);
  const [pairingBusy, setPairingBusy] = useState(false);
  useEffect(() => {
    if (!s?.running || !hasNative("getTvDiscovery")) { setDiscovery(null); return; }
    let active = true;
    let pending = false;
    const refresh = async () => {
      if (!active || pending) return;
      pending = true;
      try {
        const version = revision.current;
        const found = await nativeModule!.getTvDiscovery();
        if (active && version === revision.current) setDiscovery(found);
      } catch {
        // A foreground-service restart can interrupt a poll.
      } finally { pending = false; }
    };
    void refresh();
    const timer = setInterval(refresh, 1200);
    return () => { active = false; clearInterval(timer); };
  }, [s?.running]);

  const pair = async (tvId: string) => {
    setPairingBusy(true);
    try {
      await nativeModule!.approveDiscoveredTv(tvId, pairingCode);
      setPairingStatus({ id: tvId });
      setPairingCode("");
    } catch (cause) {
      setPairingStatus({ id: tvId, error: cause instanceof Error ? cause.message : "Eşleştirme başlatılamadı." });
    } finally { setPairingBusy(false); }
  };
  const id = (x: string) => `${idPrefix}-${x}`;

  const confirmForget = (peer: TvDiscoveryState["paired"][number]) => {
    Alert.alert("Kayıtlı TV silinsin mi?",
      `TV ${peer.id.slice(0, 6).toUpperCase()} · ${peer.ip ?? "IP bilinmiyor"}\nBağlantısı kesilecek. Tekrar kullanmak için TV’yi yeniden eşleştirmeniz gerekecek.`,
      [
        { text: "Vazgeç", style: "cancel" },
        { text: "Sil", style: "destructive", onPress: async () => {
          setDeleting(peer.id);
          try {
            const removed = await nativeModule!.forgetPairedTv(peer.id);
            revision.current++;
            if (removed && removed === settings.tvIp) update({ manualTv: false, tvIp: "" });
            setDiscovery(prev => prev && ({ ...prev,
              paired: prev.paired.filter(p => p.id !== peer.id),
              waiting: prev.waiting.filter(p => p.id !== peer.id),
            }));
            if (pairingId === peer.id) { setPairingId(null); setPairingCode(""); }
            setPairingStatus(null);
            await tv.refresh();
          } catch {
            setPairingStatus({ id: peer.id, error: "TV silinemedi. Sunucu bağlantısını kontrol edin." });
          } finally { setDeleting(null); }
        } },
      ]);
  };

  const onStart = () => {
    if (tv.notifPermission === "unknown") {
      setExplain(true);
      return;
    }
    tv.start();
  };

  const rows: { k: string; label: string; value: string; badge?: "ready" | "error" | "idle" | "native" }[] = [
    { k: "running", label: "Android sunucusu", value: !tv.available ? "Yerel modül yok" : s?.running ? "Çalışıyor" : "Durdu", badge: !tv.available ? "native" : s?.running ? "ready" : "idle" },
    { k: "ip", label: "Tablet yerel IP", value: s?.localIp ?? "—" },
    { k: "port", label: `WebSocket portu ${s?.port ?? 8787}`, value: s?.running ? "Açık" : "Kapalı", badge: s?.running ? "ready" : "idle" },
    { k: "tv", label: "TV bağlı mı", value: s ? (s.clientCount > 0 ? `Evet · ${s.clientIps.join(", ")}` : "Hayır") : "—", badge: s && s.clientCount > 0 ? "ready" : "idle" },
    { k: "wifi", label: "Wi-Fi", value: s ? (s.wifiConnected ? "Bağlı" : "Bağlı değil") : "—", badge: s ? (s.wifiConnected ? "ready" : "error") : undefined },
  ];

  return (
    <Card testID={id("tv-server-panel")}>
      {!tv.available ? <Notice kind="warning" text={NATIVE_REQUIRED_MESSAGE} testID={id("native-missing")} /> : null}

      {rows.map((r) => (
        <View key={r.k} style={styles.row}>
          <Text style={styles.label}>{r.label}</Text>
          {r.badge ? (
            <StatusBadge kind={r.badge} label={r.value} testID={id(`state-${r.k}`)} />
          ) : (
            <Text testID={id(`state-${r.k}`)} style={styles.value} numberOfLines={1}>
              {r.value}
            </Text>
          )}
        </View>
      ))}

      {s?.running && s.localIp ? (
        <View style={styles.urlBox}>
          <Text style={styles.label}>TV uygulamasındaki adres</Text>
          <Text testID={id("ws-url")} style={styles.mono}>{`ws://${s.localIp}:${s.port}`}</Text>
        </View>
      ) : null}

      <View style={styles.block}>
        <Text style={styles.label}>Son gönderilen altyazı</Text>
        <Text testID={id("last-sent")} style={styles.lastSent}>
          {s?.lastSentText == null ? "—" : s.lastSentText === "" ? "(boş altyazı — TV temizlendi)" : s.lastSentText}
        </Text>
        <Text style={styles.meta}>
          {s ? `${fmtTime(s.lastSentAtMs)} · ${s.lastSentClients} TV · toplam ${s.sentCount} mesaj${s.rejectedCount ? ` · ${s.rejectedCount} reddedilen` : ""}` : ""}
        </Text>
      </View>

      <View style={styles.block}>
        <Text style={styles.label}>Son bağlantı hatası</Text>
        <Text testID={id("last-error")} style={[styles.value, s?.lastError || tv.actionError ? styles.err : null]}>
          {tv.actionError ?? s?.lastError ?? "Yok"}
        </Text>
        {s?.lastError ? <Text style={styles.meta}>{fmtTime(s.lastErrorAtMs)}</Text> : null}
      </View>

      {explain ? (
        <View testID={id("notif-explain")} style={{ gap: space.sm }}>
          <Notice kind="info" text="Sunucu arka planda çalışırken Android kalıcı bir bildirim gösterir. Bildirim izni verirseniz sunucunun durumunu ve 'Durdur' düğmesini bildirimde görürsünüz. İzin vermezseniz sunucu yine çalışır ama bildirim görünmez." />
          <View style={styles.btnRow}>
            <Button testID={id("notif-allow-start")} label="İzin ver ve başlat" style={{ flex: 1 }}
              onPress={async () => { setExplain(false); await tv.requestNotifPermission(); tv.start(); }} />
            <Button testID={id("notif-skip-start")} label="Bildirimsiz başlat" variant="secondary" style={{ flex: 1 }}
              onPress={() => { setExplain(false); tv.start(); }} />
          </View>
        </View>
      ) : null}
      {tv.notifPermission === "blocked" ? (
        <View style={{ gap: space.sm }}>
          <Notice kind="warning" text="Bildirim izni kapalı. Sunucu çalışır ancak kalıcı bildirim görünmez." />
          <Button testID={id("open-settings")} label="Ayarları aç" icon="open-outline" variant="secondary" onPress={() => Linking.openSettings()} />
        </View>
      ) : null}

      <View style={styles.btnRow}>
        {s?.running ? (
          <Button testID={id("stop-server")} label="Sunucuyu durdur" icon="stop-circle-outline" variant="danger" style={{ flex: 1 }} loading={tv.busy === "stop"} onPress={tv.stop} disabled={!tv.available} />
        ) : (
          <Button testID={id("start-server")} label="Sunucuyu başlat" icon="power-outline" style={{ flex: 1 }} loading={tv.busy === "start"} onPress={onStart} disabled={!tv.available} />
        )}
        <Button testID={id("test-tv")} label="TV bağlantısını test et" icon="pulse-outline" variant="secondary" style={{ flex: 1 }} loading={tv.busy === "test"} onPress={tv.test} disabled={!tv.available} />
      </View>

      {discovery?.error ? <Notice kind="warning" text={discovery.error} /> : null}
      {discovery?.available ? (
        <View style={styles.block}>
          <Text style={styles.label}>Otomatik TV bağlantısı</Text>
          <Text style={styles.meta}>İlk bağlantıda TV’de “Ağda Cihaz Bul” seçeneğini açın.</Text>
          {discovery.paired.map(tv => (
            <View key={tv.id} style={styles.btnRow}>
              <Button style={{ flex: 1 }} variant="secondary" disabled={!!deleting} label={`TV ${tv.id.slice(0, 6).toUpperCase()} · ${tv.ip ?? "Eşleştirildi"} · Seç`}
                onPress={() => void nativeModule!.selectPairedTv(tv.id).catch(() => setPairingStatus({ id: tv.id, error: "TV seçilemedi." }))} />
              <Button testID={id("forget-" + tv.id)} label="Sil" variant="danger" loading={deleting === tv.id}
                disabled={!!deleting || pairingBusy} onPress={() => confirmForget(tv)} />
            </View>
          ))}
          {discovery.waiting.map(tv => (
            <View key={tv.id} style={styles.block}>
              <Button label={`TV ${tv.id.slice(0, 6).toUpperCase()} · ${tv.ip}`} variant="secondary"
                onPress={() => { setPairingId(tv.id); setPairingCode(""); setPairingStatus(null); }} />
              {pairingId === tv.id ? (
                <>
                  <Field label="TV’deki eşleştirme kodu" value={pairingCode} onChangeText={value => setPairingCode(tv.numeric ? value.replace(/[^0-9]/g, "") : value)}
                    keyboardType={tv.numeric ? "number-pad" : "default"} maxLength={tv.numeric ? 6 : 48}
                    autoCapitalize="none" autoCorrect={false} secureTextEntry />
                  <Button label="TV’yi eşleştir" loading={pairingBusy} disabled={pairingBusy || (tv.numeric ? pairingCode.length !== 6 : !pairingCode)}
                    onPress={() => void pair(tv.id)} />
                </>
              ) : null}
            </View>
          ))}
          {pairingStatus?.error ? <Notice kind="error" text={pairingStatus.error} /> : null}
        </View>
      ) : null}

      {showManual ? (
        <View style={{ gap: space.sm }}>
          <Field testID={id("manual-text")} label="Manuel altyazı gönder" placeholder="TV'de görünecek Türkçe metin" value={manual} onChangeText={setManual} />
          <View style={styles.btnRow}>
            <Button testID={id("manual-send")} label="Gönder" icon="send-outline" style={{ flex: 1 }} loading={tv.busy === "send"} disabled={!tv.available || !manual.trim()} onPress={() => tv.sendManual(manual.trim())} />
            <Button testID={id("manual-clear")} label="Boş gönder" icon="eye-off-outline" variant="secondary" style={{ flex: 1 }} disabled={!tv.available} onPress={() => tv.sendManual("")} />
          </View>
        </View>
      ) : null}
    </Card>
  );
}

const useStyles = makeStyles((c) => ({
  row: { flexDirection: "row", alignItems: "center", justifyContent: "space-between", gap: space.md, minHeight: 32 },
  label: { fontFamily: fonts.textMedium, fontSize: 12, color: c.muted, textTransform: "uppercase", letterSpacing: 0.6, flexShrink: 1 },
  value: { fontFamily: fonts.textMedium, fontSize: 14, color: c.onSurface, flexShrink: 1, textAlign: "right" },
  err: { color: c.error, textAlign: "left" },
  block: { gap: 4 },
  lastSent: { fontFamily: fonts.textSemi, fontSize: 18, lineHeight: 25, color: c.onSurface },
  meta: { fontFamily: fonts.text, fontSize: 12, color: c.muted },
  urlBox: { backgroundColor: c.surfaceTertiary, borderRadius: radius.sm, padding: space.md, gap: 4 },
  mono: { fontFamily: "SpaceMono", fontSize: 15, color: c.info },
  btnRow: { flexDirection: "row", gap: space.sm },
}));
