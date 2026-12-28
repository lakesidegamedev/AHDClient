import { useEffect, useRef, useState } from "react";
import desktopPackage from "../package.json";
import { GameVersionSetting } from "./GameVersionBar.js";
import { PushControl } from "./PushControl.js";
import { AutostartControl, StorageControls } from "./DesktopControls.js";
import { defaultLanguage, LanguageProvider, useT } from "./i18n.js";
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
import type { ClientFlags } from "./clientFlags.js";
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
  clientFlags?: ClientFlags | undefined;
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

const METRIC_LABELS: Record<StatusMetricKey, string> = {
  turn: "Turn",
  funds: "Funds",
  actions: "Actions",
  income: "Income",
};

/**
 * One sleek Settings dialog for every platform (2.15.0 Settings v2).
 */
export function SettingsMenu(props: Props): JSX.Element | null {
  return props.open ? <LanguageProvider language={props.settings.language}><SettingsDialog {...props} /></LanguageProvider> : null;
}

function SettingsDialog({ mobile = false, settings, clientFlags, onChange, onClose, onReportIssue, onOpenDiagnostics }: Props): JSX.Element {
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
          <Section id="client-settings-appearance" title="Appearance" description="Sleek tonal surfaces that follow the active game theme by default.">
            <label className="client-settings-row">
              <span><strong>Surface finish</strong><small>Solid keeps chrome razor-sharp; translucent softly tints behind bars.</small></span>
              <select
                aria-label="Surface finish"
                value={settings.surfaceStyle}
                onChange={(event) => set({ surfaceStyle: (event.target.value === "translucent" ? "translucent" : "solid") as SurfaceStyle })}
              >
                <option value="solid">Sleek solid</option>
                <option value="translucent">Subtle translucent</option>
              </select>
            </label>
            <label className="client-settings-row">
              <span><strong>Theme source</strong><small>Follow the active game palette or lock client chrome light or dark.</small></span>
              <select
                aria-label="Theme source"
                value={settings.themeMode}
                onChange={(event) => {
                  const v = event.target.value;
                  set({ themeMode: (v === "dark" || v === "light" ? v : "game") as ThemeMode });
                }}
              >
                <option value="game">Follow game theme</option>
                <option value="dark">Obsidian dark</option>
                <option value="light">Crisp light</option>
              </select>
            </label>
            <label className="client-settings-row">
              <span><strong>Density</strong><small>Tighten spacing for dense dashboards and smaller screens.</small></span>
              <select
                aria-label="Density"
                value={settings.density}
                onChange={(event) => set({ density: (event.target.value === "compact" ? "compact" : "comfortable") as UiDensity })}
              >
                <option value="comfortable">Comfortable</option>
                <option value="compact">Compact</option>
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
              title="Seasonal effects"
              detail="Show winter bulbs and snow on the top bar when a seasonal event is active."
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
            <Section id="client-settings-navigation" title="Navigation & Dock" description="Customize native bar density, widgets, and auto-hide timing.">
              <Toggle
                title="Show tab labels"
                detail="Keep concise text labels under bottom dock icons."
                checked={settings.showTabLabels}
                onChange={(showTabLabels) => set({ showTabLabels })}
              />
              <Toggle
                title="Show status strip"
                detail="Display turn timer, funds, and actions above the bottom bar."
                checked={settings.showStatusStrip}
                onChange={(showStatusStrip) => set({ showStatusStrip })}
              />
              {settings.showStatusStrip && (
                <div className="client-settings-row">
                  <span><strong>Pinned metrics</strong><small>Choose at least one metric to keep visible.</small></span>
                  <div className="client-auto-hide-presets" role="group" aria-label="Pinned metrics">
                    {STATUS_METRICS.map((metric) => {
                      const active = settings.pinnedMetrics.includes(metric);
                      return (
                        <button
                          key={metric}
                          type="button"
                          className={active ? "client-auto-hide-chip is-active" : "client-auto-hide-chip"}
                          onClick={() => toggleMetric(metric)}
                        >
                          {METRIC_LABELS[metric]}
                        </button>
                      );
                    })}
                  </div>
                </div>
              )}
              <label className="client-settings-row">
                <span><strong>Top bar clock style</strong><small>Compact pill chip or radial countdown ring.</small></span>
                <select
                  aria-label="Top bar clock style"
                  value={settings.topBarClockStyle}
                  onChange={(event) => set({ topBarClockStyle: (event.target.value === "ring" ? "ring" : "chip") as ClockStyle })}
                >
                  <option value="chip">Pill chip</option>
                  <option value="ring">Radial ring</option>
                </select>
              </label>
              <Toggle
                title="Show in-game date"
                detail="Display the current turn week and year beneath the title."
                checked={settings.topBarShowDate}
                onChange={(topBarShowDate) => set({ topBarShowDate })}
              />
              <Toggle
                title="Show character switcher"
                detail="Show the quick profile switch pill when you hold multiple characters."
                checked={settings.topBarShowCharacter}
                onChange={(topBarShowCharacter) => set({ topBarShowCharacter })}
              />
              <Toggle
                title="Show search button"
                detail="Keep the quick search icon in the native top bar."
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
            {clientFlags && (
              <div className="client-support-control">
                <div>
                  <strong>Server feature flags</strong>
                  <small>
                    World Divided: {clientFlags.features.world.enabled ? "Enabled" : "Off"} · Sandbox: {clientFlags.features.sandbox.enabled ? "Enabled" : "Off"}
                  </small>
                </div>
              </div>
            )}
            <div className="client-support-control">
              <div><strong>{t("settings.diagnostics")}</strong><small>{t("settings.diagnosticsDetail")}</small></div>
              <button type="button" className="secondary" onClick={onOpenDiagnostics}>{t("settings.open")}</button>
            </div>
            <div className="client-support-control">
              <div>
                <strong>Reset layout &amp; appearance</strong>
                <small>Restore default surfaces, theme, density, and bar options without changing gameplay or privacy.</small>
              </div>
              <button type="button" className="secondary" onClick={resetAppearance}>Reset look</button>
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
