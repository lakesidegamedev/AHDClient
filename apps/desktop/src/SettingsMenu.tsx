import { useEffect, useRef, useState } from "react";
import desktopPackage from "../package.json";
import { GameVersionSetting } from "./GameVersionBar.js";
import { PushControl } from "./PushControl.js";
import { AutostartControl, StorageControls } from "./DesktopControls.js";
import { defaultLanguage, LanguageProvider, useT, type TranslationKey } from "./i18n.js";
import { invoke } from "@tauri-apps/api/core";
import {
  AUTOSAVE_CHOICES,
  AUTO_HIDE_DELAY_MAX,
  AUTO_HIDE_DELAY_MIN,
  STATUS_METRICS,
  UI_SCALE_CHOICES,
  defaultSettingsFor,
  resetAppearanceSettings,
  syncNativeSettings,
} from "./settings.js";
import type { ClientSettings, ClockStyle, StatusMetricKey, SurfaceStyle, ThemeMode, UiDensity } from "./settings.js";
import { TrayControl } from "./TrayControl.js";
import { TurnReminderControl } from "./TurnReminderControl.js";
import { UpdateControl } from "./UpdateControl.js";
import { useDialog } from "./useDialog.js";
import "./settings.css";

interface Props {
  /** Android or iOS: no local game, no separate window, no desktop updater. */
  mobile?: boolean;
  open: boolean;
  settings: ClientSettings;
  onChange: (settings: ClientSettings) => void;
  onClose: () => void;
  onReportIssue: () => void;
  onOpenDiagnostics: () => void;
}

function Section({ id, title, description, children }: { id: string; title: string; description?: string; children: React.ReactNode }) {
  return (
    <section className="client-settings-section" aria-labelledby={id}>
      <div className="client-settings-section-heading"><h3 id={id}>{title}</h3>{description && <p>{description}</p>}</div>
      <div className="client-settings-options">{children}</div>
    </section>
  );
}

function Toggle({ title, detail, checked, onChange }: { title: string; detail: string; checked: boolean; onChange: (checked: boolean) => void }) {
  return (
    <label className="client-settings-row">
      <span><strong>{title}</strong><small>{detail}</small></span>
      <input type="checkbox" role="switch" checked={checked} onChange={(event) => onChange(event.target.checked)} />
    </label>
  );
}

const METRIC_LABELS: Record<StatusMetricKey, TranslationKey> = {
  turn: "settings.metricTurn",
  funds: "settings.metricFunds",
  actions: "settings.metricActions",
  income: "settings.metricIncome",
};

/**
 * One sleek Settings dialog for every platform (2.15.0 Settings v2).
 */
export function SettingsMenu(props: Props): JSX.Element | null {
  return props.open ? <LanguageProvider language={props.settings.language}><SettingsDialog {...props} /></LanguageProvider> : null;
}

function SettingsDialog({ mobile = false, settings, onChange, onClose, onReportIssue, onOpenDiagnostics }: Props): JSX.Element {
  const dialogRef = useRef<HTMLElement>(null);
  useDialog(dialogRef, onClose);
  const t = useT();
  const set = (patch: Partial<ClientSettings>) => onChange({ ...settings, ...patch });
  const [confirmReset, setConfirmReset] = useState(false);
  const [resetError, setResetError] = useState(false);
  const [delayDraft, setDelayDraft] = useState(() => String(settings.autoHideDelaySeconds));

  useEffect(() => {
    setDelayDraft(String(settings.autoHideDelaySeconds));
  }, [settings.autoHideDelaySeconds]);

  useEffect(() => {
    if (!mobile) return;
    syncNativeSettings(settings);
  }, [mobile, settings]);

  // Bumped by a reset so rows that read the system (tray, start on sign-in) read it again.
  const [generation, setGeneration] = useState(0);

  async function reset() {
    setResetError(false);
    setConfirmReset(false);
    if (!mobile) {
      try { await invoke("reset_native_settings"); } catch { setResetError(true); }
    }
    onChange(defaultSettingsFor(defaultLanguage()));
    setGeneration((n) => n + 1);
  }

  function resetAppearance() {
    onChange(resetAppearanceSettings(settings));
  }

  function toggleMetric(metric: StatusMetricKey) {
    const has = settings.pinnedMetrics.includes(metric);
    if (has && settings.pinnedMetrics.length <= 1) return;
    const next = has
      ? settings.pinnedMetrics.filter((item) => item !== metric)
      : [...settings.pinnedMetrics, metric];
    set({ pinnedMetrics: next });
  }

  return (
    <div className={mobile ? "client-settings-backdrop client-settings-mobile" : "client-settings-backdrop"} role="presentation" onMouseDown={onClose}>
      <section ref={dialogRef} className="client-settings-dialog" role="dialog" aria-modal="true" aria-labelledby="client-settings-title" onMouseDown={(event) => event.stopPropagation()}>
        <header>
          <div>
            {!mobile && <span className="client-settings-kicker">AHDClient {desktopPackage.version}</span>}
            <h2 id="client-settings-title">{t("settings.title")}</h2>
          </div>
          <button className="client-settings-close" type="button" aria-label={t("settings.close")} onClick={onClose}>×</button>
        </header>
        <div className="client-settings-body">
          <Section id="client-settings-appearance" title={t("settings.appearance")} description={t("settings.appearanceDetail")}>
            <label className="client-settings-row">
              <span><strong>{t("settings.surface")}</strong><small>{t("settings.surfaceDetail")}</small></span>
              <select
                aria-label={t("settings.surface")}
                value={settings.surfaceStyle}
                onChange={(event) => set({ surfaceStyle: (event.target.value === "translucent" ? "translucent" : "solid") as SurfaceStyle })}
              >
                <option value="solid">{t("settings.surfaceSolid")}</option>
                <option value="translucent">{t("settings.surfaceTranslucent")}</option>
              </select>
            </label>
            <label className="client-settings-row">
              <span><strong>{t("settings.theme")}</strong><small>{t("settings.themeDetail")}</small></span>
              <select
                aria-label={t("settings.theme")}
                value={settings.themeMode}
                onChange={(event) => {
                  const v = event.target.value;
                  set({ themeMode: (v === "dark" || v === "light" ? v : "game") as ThemeMode });
                }}
              >
                <option value="game">{t("settings.themeGame")}</option>
                <option value="dark">{t("settings.themeDark")}</option>
                <option value="light">{t("settings.themeLight")}</option>
              </select>
            </label>
            <label className="client-settings-row">
              <span><strong>{t("settings.density")}</strong><small>{t("settings.densityDetail")}</small></span>
              <select
                aria-label={t("settings.density")}
                value={settings.density}
                onChange={(event) => set({ density: (event.target.value === "compact" ? "compact" : "comfortable") as UiDensity })}
              >
                <option value="comfortable">{t("settings.densityComfortable")}</option>
                <option value="compact">{t("settings.densityCompact")}</option>
              </select>
            </label>
            {!mobile && (
              <label className="client-settings-row">
                <span><strong>{t("settings.scale")}</strong><small>{t("settings.scaleDetail")}</small></span>
                <select aria-label={t("settings.scale")} value={settings.uiScale} onChange={(event) => set({ uiScale: Number(event.target.value) })}>
                  {UI_SCALE_CHOICES.map((n) => <option key={n} value={n}>{n} %</option>)}
                </select>
              </label>
            )}
            <Toggle
              title={t("settings.animation")}
              detail={t("settings.animationDetail")}
              checked={settings.animations}
              onChange={(animations) => set({ animations })}
            />
            <Toggle
              title={t("settings.seasonal")}
              detail={t("settings.seasonalDetail")}
              checked={settings.seasonalEffects}
              onChange={(seasonalEffects) => set({ seasonalEffects })}
            />
          </Section>

          <Section id="client-settings-general" title={t("settings.general")}>
            <label className="client-settings-row">
              <span><strong>{t("settings.language")}</strong><small>{t("settings.languageDetail")}</small></span>
              <select aria-label={t("settings.language")} value={settings.language} onChange={(event) => {
                const next = event.target.value;
                set({ language: next === "de" || next === "es" || next === "fr" || next === "pt" || next === "it" ? next : "en" });
              }}>
                <option value="en">English</option>
                <option value="de">Deutsch</option>
                <option value="es">Español</option>
                <option value="fr">Français</option>
                <option value="pt">Português</option>
                <option value="it">Italiano</option>
              </select>
            </label>
            {mobile && (
              <Toggle
                title={t("settings.openGame")}
                detail={t("settings.openGameDetail")}
                checked={settings.openGameOnStart}
                onChange={(openGameOnStart) => set({ openGameOnStart })}
              />
            )}
            {!mobile && (
              <Toggle
                title={t("settings.separateWindow")}
                detail={t("settings.separateWindowDetail")}
                checked={settings.separateWindow}
                onChange={(separateWindow) => set({ separateWindow })}
              />
            )}
            {!mobile && <AutostartControl key={`autostart-${generation}`} />}
          </Section>

          {mobile && (
            <Section id="client-settings-navigation" title={t("settings.navigation")} description={t("settings.navigationDetail")}>
              <Toggle
                title={t("settings.tabLabels")}
                detail={t("settings.tabLabelsDetail")}
                checked={settings.showTabLabels}
                onChange={(showTabLabels) => set({ showTabLabels })}
              />
              <Toggle
                title={t("settings.statusStrip")}
                detail={t("settings.statusStripDetail")}
                checked={settings.showStatusStrip}
                onChange={(showStatusStrip) => set({ showStatusStrip })}
              />
              {settings.showStatusStrip && (
                <div className="client-settings-row">
                  <span><strong>{t("settings.metrics")}</strong><small>{t("settings.metricsDetail")}</small></span>
                  <div className="client-auto-hide-presets" role="group" aria-label={t("settings.metrics")}>
                    {STATUS_METRICS.map((metric) => {
                      const active = settings.pinnedMetrics.includes(metric);
                      return (
                        <button
                          key={metric}
                          type="button"
                          className={active ? "client-auto-hide-chip is-active" : "client-auto-hide-chip"}
                          onClick={() => toggleMetric(metric)}
                        >
                          {t(METRIC_LABELS[metric])}
                        </button>
                      );
                    })}
                  </div>
                </div>
              )}
              <label className="client-settings-row">
                <span><strong>{t("settings.clock")}</strong><small>{t("settings.clockDetail")}</small></span>
                <select
                  aria-label={t("settings.clock")}
                  value={settings.topBarClockStyle}
                  onChange={(event) => set({ topBarClockStyle: (event.target.value === "ring" ? "ring" : "chip") as ClockStyle })}
                >
                  <option value="chip">{t("settings.clockChip")}</option>
                  <option value="ring">{t("settings.clockRing")}</option>
                </select>
              </label>
              <Toggle
                title={t("settings.showDate")}
                detail={t("settings.showDateDetail")}
                checked={settings.topBarShowDate}
                onChange={(topBarShowDate) => set({ topBarShowDate })}
              />
              <Toggle
                title={t("settings.showCharacter")}
                detail={t("settings.showCharacterDetail")}
                checked={settings.topBarShowCharacter}
                onChange={(topBarShowCharacter) => set({ topBarShowCharacter })}
              />
              <Toggle
                title={t("settings.showSearch")}
                detail={t("settings.showSearchDetail")}
                checked={settings.topBarShowSearch}
                onChange={(topBarShowSearch) => set({ topBarShowSearch })}
              />
              <Toggle
                title={t("settings.autoHide")}
                detail={t("settings.autoHideDetail")}
                checked={settings.autoHideBars}
                onChange={(autoHideBars) => set({ autoHideBars })}
              />
              {settings.autoHideBars && (
                <div className="client-settings-row client-auto-hide-row">
                  <span>
                    <strong>{t("settings.autoHideDelay")}</strong>
                    <small>{t("settings.autoHideDelayDetail")} ({delayDraft}s)</small>
                  </span>
                  <div className="client-auto-hide-controls">
                    <input
                      type="range"
                      min={AUTO_HIDE_DELAY_MIN}
                      max={AUTO_HIDE_DELAY_MAX}
                      step={1}
                      aria-label={t("settings.autoHideDelay")}
                      value={settings.autoHideDelaySeconds}
                      onChange={(event) => {
                        const next = Number(event.target.value);
                        setDelayDraft(String(next));
                        set({ autoHideDelaySeconds: next });
                      }}
                    />
                    <div className="client-auto-hide-presets" role="group" aria-label={t("settings.autoHideDelay")}>
                      {[2, 4, 8, 15].map((preset) => (
                        <button
                          key={preset}
                          type="button"
                          className={settings.autoHideDelaySeconds === preset ? "client-auto-hide-chip is-active" : "client-auto-hide-chip"}
                          onClick={() => {
                            setDelayDraft(String(preset));
                            set({ autoHideDelaySeconds: preset });
                          }}
                        >
                          {preset}s
                        </button>
                      ))}
                    </div>
                  </div>
                </div>
              )}
            </Section>
          )}

          <Section id="client-settings-notifications" title={t("settings.notifications")}>
            <PushControl mobile={mobile} onOpenedPage={onClose} />
            {!mobile && <TrayControl key={`tray-${generation}`} />}
            {!mobile && <TurnReminderControl key={`reminder-${generation}`} />}
          </Section>

          {!mobile && (
            <Section id="client-settings-game" title={t("settings.singleplayer")}>
              <label className="client-settings-row">
                <span>
                  <strong>{t("settings.autosave")}</strong>
                  <small>{t("settings.autosaveDetail")}</small>
                </span>
                <select
                  aria-label={t("settings.autosave")}
                  value={AUTOSAVE_CHOICES.some((n) => n === settings.autosaveEvery) ? settings.autosaveEvery : 1}
                  onChange={(event) => set({ autosaveEvery: Number(event.target.value) })}
                >
                  {AUTOSAVE_CHOICES.map((n) => (
                    <option key={n} value={n}>
                      {n === 0 ? t("common.off") : n === 1 ? t("settings.autosaveEvery1") : t("settings.autosaveEveryN", { n })}
                    </option>
                  ))}
                </select>
              </label>
              <GameVersionSetting />
              <Toggle
                title={t("settings.statistics")}
                detail={t("settings.statisticsDetail")}
                checked={settings.shareStatistics}
                onChange={(shareStatistics) => set({ shareStatistics })}
              />
            </Section>
          )}

          {!mobile && (
            <Section id="client-settings-storage" title={t("settings.storage")}>
              <StorageControls />
            </Section>
          )}

          {!mobile && (
            <Section id="client-settings-updates" title={t("settings.updates")}>
              <UpdateControl />
              <Toggle
                title={t("settings.autoInstall")}
                detail={t("settings.autoInstallDetail")}
                checked={settings.autoInstallUpdates}
                onChange={(autoInstallUpdates) => set({ autoInstallUpdates })}
              />
            </Section>
          )}

          <Section id="client-settings-support" title={t("settings.support")}>
            <div className="client-support-control">
              <div><strong>{t("settings.problem")}</strong><small>{t("settings.problemDetail")}</small></div>
              <button type="button" className="secondary" onClick={onReportIssue}>{t("settings.reportProblem")}</button>
            </div>
          </Section>

          <details className="client-settings-advanced">
            <summary>{t("settings.advanced")}</summary>
            <div className="client-settings-options">
              {!mobile && (
                <Toggle
                  title={t("settings.bootLogs")}
                  detail={t("settings.bootLogsDetail")}
                  checked={settings.showBootLogs}
                  onChange={(showBootLogs) => set({ showBootLogs })}
                />
              )}
            </div>
            <div className="client-support-control">
              <div><strong>{t("settings.diagnostics")}</strong><small>{t("settings.diagnosticsDetail")}</small></div>
              <button type="button" className="secondary" onClick={onOpenDiagnostics}>{t("settings.open")}</button>
            </div>
            <div className="client-support-control">
              <div>
                <strong>{t("settings.resetLook")}</strong>
                <small>{t("settings.resetLookDetail")}</small>
              </div>
              <button type="button" className="secondary" onClick={resetAppearance}>{t("settings.resetLookButton")}</button>
            </div>
            <div className="client-support-control">
              <div>
                <strong>{t("settings.reset")}</strong>
                <small role={resetError ? "alert" : undefined}>{resetError ? t("settings.resetError") : confirmReset ? t("settings.resetConfirm") : t("settings.resetDetail")}</small>
              </div>
              {confirmReset ? (
                <span className="client-settings-confirm-actions">
                  <button type="button" onClick={() => void reset()}>{t("settings.resetYes")}</button>
                  <button type="button" className="secondary" onClick={() => setConfirmReset(false)}>{t("common.cancel")}</button>
                </span>
              ) : (
                <button type="button" className="secondary" onClick={() => setConfirmReset(true)}>{t("settings.resetButton")}</button>
              )}
            </div>
          </details>
        </div>
        <footer><span>{mobile ? `AHDClient ${desktopPackage.version}` : t("settings.escHint")}</span><button type="button" onClick={onClose}>{t("common.done")}</button></footer>
      </section>
    </div>
  );
}
