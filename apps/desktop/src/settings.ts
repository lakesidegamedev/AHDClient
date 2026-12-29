import { invoke } from "@tauri-apps/api/core";
import { defaultLanguage, type ClientLanguage } from "./i18n.js";

export type SurfaceStyle = "solid" | "translucent";
export type ThemeMode = "game" | "dark" | "light";
export type UiDensity = "comfortable" | "compact";
export type StartupTarget = "live" | "world" | "last";
export type ClockStyle = "chip" | "ring";
export type StatusMetricKey = "funds" | "actions" | "cash";

export interface ClientSettings {
  language: ClientLanguage;
  separateWindow: boolean;
  animations: boolean;
  shareStatistics: boolean;
  showBootLogs: boolean;
  /** Autosave a singleplayer world after every Nth turn; 0 is off. */
  autosaveEvery: number;
  /** Download and offer to install updates without asking first. */
  autoInstallUpdates: boolean;
  /** Size of the launcher and dialogs, as a percent. The game itself has its own zoom. */
  uiScale: number;
  /** Phones: skip the launcher and open the game when signed in. */
  openGameOnStart: boolean;
  /** Phones: let the top bar and bottom dock hide after inactivity on game pages. */
  autoHideBars: boolean;
  /** Seconds the bars stay visible after scroll activity before hiding again (1 to 60). */
  autoHideDelaySeconds: number;
  /** Sleek opaque layered surfaces by default, or subtle translucent tint. */
  surfaceStyle: SurfaceStyle;
  /** Follow the active game theme, or lock to dark or light client chrome. */
  themeMode: ThemeMode;
  /** Overall spacing density for client navigation, sheets, and dialogs. */
  density: UiDensity;
  /** Show seasonal top-bar accents when the server enables a season. */
  seasonalEffects: boolean;
  /** Default online target when launching straight into the game. */
  startupTarget: StartupTarget;
  /** Mobile dock: display text labels underneath icons. */
  showTabLabels: boolean;
  /** Mobile dock: display the compact status strip above the tab row. */
  showStatusStrip: boolean;
  /** Mobile top bar: render next turn timer as a pill chip or radial ring. */
  topBarClockStyle: ClockStyle;
  /** Mobile top bar: show the in-game date under the page title. */
  topBarShowDate: boolean;
  /** Mobile top bar: show the active character switcher button when available. */
  topBarShowCharacter: boolean;
  /** Mobile top bar: show the quick search button. */
  topBarShowSearch: boolean;
  /** Which status strip metrics to display, in order. */
  pinnedMetrics: StatusMetricKey[];
}

/** What Settings offers; the game accepts any whole number up to 100. */
export const AUTOSAVE_CHOICES = [1, 2, 5, 10, 0] as const;
export const UI_SCALE_CHOICES = [90, 100, 110, 125] as const;
export const STATUS_METRICS: readonly StatusMetricKey[] = ["funds", "actions", "cash"];
export const AUTO_HIDE_DELAY_MIN = 1;
export const AUTO_HIDE_DELAY_MAX = 60;

export const DEFAULT_SETTINGS: ClientSettings = {
  language: "en",
  separateWindow: false,
  animations: true,
  shareStatistics: true,
  showBootLogs: false,
  autosaveEvery: 1,
  autoInstallUpdates: false,
  uiScale: 100,
  openGameOnStart: true,
  autoHideBars: false,
  autoHideDelaySeconds: 4,
  surfaceStyle: "solid",
  themeMode: "game",
  density: "comfortable",
  seasonalEffects: true,
  startupTarget: "live",
  showTabLabels: true,
  showStatusStrip: true,
  topBarClockStyle: "chip",
  topBarShowDate: true,
  topBarShowCharacter: true,
  topBarShowSearch: true,
  pinnedMetrics: ["funds", "actions", "cash"],
};

const KEY_V2 = "ahdclient.settings.v2";
const KEY_V1 = "ahdclient.settings.v1";

/** The OS "reduce motion" choice; a player who never touched the toggle gets it. */
function prefersReducedMotion(): boolean {
  try {
    return typeof window.matchMedia === "function" && window.matchMedia("(prefers-reduced-motion: reduce)").matches;
  } catch {
    return false;
  }
}

function parseMetrics(raw: unknown): StatusMetricKey[] | null {
  if (!Array.isArray(raw)) return null;
  const out: StatusMetricKey[] = [];
  for (const item of raw) {
    // Early 2.15.0 builds called the personal cash figure "income".
    const key = item === "income" ? "cash" : item;
    if ((key === "funds" || key === "actions" || key === "cash") && !out.includes(key)) out.push(key);
  }
  return out;
}

function hydrate(parsed: Record<string, unknown>, base: ClientSettings): ClientSettings {
  const result: ClientSettings = { ...base, pinnedMetrics: [...base.pinnedMetrics] };
  for (const key of Object.keys(result) as (keyof ClientSettings)[]) {
    const value = parsed[key];
    if (key === "language") {
      if (value === "de" || value === "es" || value === "fr" || value === "pt" || value === "it" || value === "en") {
        result.language = value;
      }
    } else if (key === "autosaveEvery") {
      if (typeof value === "number" && Number.isInteger(value) && value >= 0 && value <= 100) {
        result.autosaveEvery = value;
      }
    } else if (key === "uiScale") {
      if (UI_SCALE_CHOICES.some((n) => n === value)) result.uiScale = value as number;
    } else if (key === "autoHideDelaySeconds") {
      if (
        typeof value === "number" &&
        Number.isFinite(value) &&
        value >= AUTO_HIDE_DELAY_MIN &&
        value <= AUTO_HIDE_DELAY_MAX &&
        Number.isInteger(value)
      ) {
        result.autoHideDelaySeconds = value;
      }
    } else if (key === "surfaceStyle") {
      if (value === "solid" || value === "translucent") result.surfaceStyle = value;
    } else if (key === "themeMode") {
      if (value === "game" || value === "dark" || value === "light") result.themeMode = value;
    } else if (key === "density") {
      if (value === "comfortable" || value === "compact") result.density = value;
    } else if (key === "startupTarget") {
      if (value === "live" || value === "world" || value === "last") result.startupTarget = value;
    } else if (key === "topBarClockStyle") {
      if (value === "chip" || value === "ring") result.topBarClockStyle = value;
    } else if (key === "pinnedMetrics") {
      const next = parseMetrics(value);
      if (next && next.length > 0) result.pinnedMetrics = next;
    } else if (typeof value === "boolean") {
      result[key] = value as never;
    }
  }
  return result;
}

export function readSettings(): ClientSettings {
  const base: ClientSettings = {
    ...DEFAULT_SETTINGS,
    language: defaultLanguage(),
    animations: !prefersReducedMotion(),
    pinnedMetrics: [...DEFAULT_SETTINGS.pinnedMetrics],
  };
  try {
    const rawV2 = localStorage.getItem(KEY_V2);
    if (rawV2) {
      const parsed: unknown = JSON.parse(rawV2);
      if (parsed && typeof parsed === "object") return hydrate(parsed as Record<string, unknown>, base);
    }
    const rawV1 = localStorage.getItem(KEY_V1);
    if (rawV1) {
      const parsed: unknown = JSON.parse(rawV1);
      if (parsed && typeof parsed === "object") {
        return hydrate(parsed as Record<string, unknown>, base);
      }
    }
    return base;
  } catch {
    return base;
  }
}

export function writeSettings(settings: ClientSettings): void {
  try {
    localStorage.setItem(KEY_V2, JSON.stringify(settings));
  } catch {
    /* Keep current-session settings when storage is unavailable. */
  }
}

/** Reset only visual appearance and navigation customization, keeping gameplay/privacy prefs. */
export function resetAppearanceSettings(current: ClientSettings): ClientSettings {
  return {
    ...current,
    animations: !prefersReducedMotion(),
    uiScale: DEFAULT_SETTINGS.uiScale,
    autoHideBars: DEFAULT_SETTINGS.autoHideBars,
    autoHideDelaySeconds: DEFAULT_SETTINGS.autoHideDelaySeconds,
    surfaceStyle: DEFAULT_SETTINGS.surfaceStyle,
    themeMode: DEFAULT_SETTINGS.themeMode,
    density: DEFAULT_SETTINGS.density,
    seasonalEffects: DEFAULT_SETTINGS.seasonalEffects,
    showTabLabels: DEFAULT_SETTINGS.showTabLabels,
    showStatusStrip: DEFAULT_SETTINGS.showStatusStrip,
    topBarClockStyle: DEFAULT_SETTINGS.topBarClockStyle,
    topBarShowDate: DEFAULT_SETTINGS.topBarShowDate,
    topBarShowCharacter: DEFAULT_SETTINGS.topBarShowCharacter,
    topBarShowSearch: DEFAULT_SETTINGS.topBarShowSearch,
    pinnedMetrics: [...DEFAULT_SETTINGS.pinnedMetrics],
  };
}

/** Tell the native shell, which reads this before any page script runs. */
export async function syncOpenGameOnStart(enabled: boolean): Promise<void> {
  try {
    await invoke("set_open_game_on_start", { enabled });
  } catch {
    /* Desktop has no such command, and a failed write keeps the old value. */
  }
}

/** Share the client language with the game origins via the ahd-locale cookie. */
export async function syncGameLocale(language: ClientLanguage): Promise<void> {
  try {
    await invoke("sync_game_locale", { language });
  } catch {
    /* Browser and test environments have no Tauri runtime. */
  }
}

/** Push native chrome preferences to the iOS / Android dock bridge. */
export function syncNativeSettings(settings: ClientSettings): void {
  try {
    type DockBridge = { postMessage?: (body: string) => void };
    const app = window as Window & {
      ahdDock?: DockBridge;
      webkit?: { messageHandlers?: { ahdDock?: DockBridge } };
    };
    const bridge = app.ahdDock ?? app.webkit?.messageHandlers?.ahdDock;
    if (!bridge?.postMessage) return;
    bridge.postMessage(`auto-hide:${settings.autoHideBars ? 1 : 0}:${settings.autoHideDelaySeconds}`);
    bridge.postMessage(
      `settings-v2:${JSON.stringify({
        surfaceStyle: settings.surfaceStyle,
        themeMode: settings.themeMode,
        density: settings.density,
        seasonalEffects: settings.seasonalEffects,
        showTabLabels: settings.showTabLabels,
        showStatusStrip: settings.showStatusStrip,
        topBarClockStyle: settings.topBarClockStyle,
        topBarShowDate: settings.topBarShowDate,
        topBarShowCharacter: settings.topBarShowCharacter,
        topBarShowSearch: settings.topBarShowSearch,
        pinnedMetrics: settings.pinnedMetrics,
      })}`,
    );
  } catch {
    /* Ignore when running without a native bridge. */
  }
}

export function applySettings(settings: ClientSettings): void {
  document.documentElement.lang = settings.language;
  document.documentElement.dataset.animations = settings.animations ? "on" : "off";
  document.documentElement.dataset.surface = settings.surfaceStyle;
  document.documentElement.dataset.themeMode = settings.themeMode;
  document.documentElement.dataset.density = settings.density;
  document.documentElement.style.setProperty("--ui-scale", String(settings.uiScale / 100));
  if (settings.uiScale === 100) delete document.documentElement.dataset.uiScale;
  else document.documentElement.dataset.uiScale = String(settings.uiScale);
  window.dispatchEvent(new CustomEvent("ahdclient:settings"));
}

/** What a reset puts back: everything the page keeps, in the player's own language. */
export function defaultSettingsFor(language: ClientLanguage): ClientSettings {
  return {
    ...DEFAULT_SETTINGS,
    language,
    animations: !prefersReducedMotion(),
    pinnedMetrics: [...DEFAULT_SETTINGS.pinnedMetrics],
  };
}
