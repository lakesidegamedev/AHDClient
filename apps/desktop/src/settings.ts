import { invoke } from "@tauri-apps/api/core";
import { defaultLanguage, type ClientLanguage } from "./i18n.js";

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
}

/** What Settings offers; the game accepts any whole number up to 100. */
export const AUTOSAVE_CHOICES = [1, 2, 5, 10, 0] as const;
export const UI_SCALE_CHOICES = [90, 100, 110, 125] as const;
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
};
const KEY = "ahdclient.settings.v1";
/** The OS "reduce motion" choice; a player who never touched the toggle gets it. */
function prefersReducedMotion(): boolean {
  try {
    return typeof window.matchMedia === "function" && window.matchMedia("(prefers-reduced-motion: reduce)").matches;
  } catch {
    return false;
  }
}
export function readSettings(): ClientSettings {
  try {
    const parsed: unknown = JSON.parse(localStorage.getItem(KEY) ?? "null");
    const result = { ...DEFAULT_SETTINGS, language: defaultLanguage(), animations: !prefersReducedMotion() };
    if (!parsed || typeof parsed !== "object") return result;
    for (const key of Object.keys(result) as (keyof ClientSettings)[]) {
      const value = (parsed as Record<string, unknown>)[key];
      if (key === "language" && (value === "de" || value === "es" || value === "fr" || value === "pt" || value === "it" || value === "en")) result.language = value;
      else if (key === "autosaveEvery") {
        if (typeof value === "number" && Number.isInteger(value) && value >= 0 && value <= 100)
          result.autosaveEvery = value;
      } else if (key === "uiScale") {
        if (UI_SCALE_CHOICES.some((n) => n === value)) result.uiScale = value as number;
      } else if (key === "autoHideDelaySeconds") {
        if (
          typeof value === "number" &&
          Number.isFinite(value) &&
          value >= AUTO_HIDE_DELAY_MIN &&
          value <= AUTO_HIDE_DELAY_MAX
        ) {
          result.autoHideDelaySeconds = Math.round(value);
        }
      } else if (typeof value === "boolean") result[key] = value as never;
    }
    return result;
  } catch {
    return { ...DEFAULT_SETTINGS };
  }
}
export function writeSettings(settings: ClientSettings): void {
  try {
    localStorage.setItem(KEY, JSON.stringify(settings));
  } catch {
    /* Keep current-session settings when storage is unavailable. */
  }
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
export function applySettings(settings: ClientSettings): void {
  document.documentElement.lang = settings.language;
  document.documentElement.dataset.animations = settings.animations
    ? "on"
    : "off";
  document.documentElement.style.setProperty("--ui-scale", String(settings.uiScale / 100));
  if (settings.uiScale === 100) delete document.documentElement.dataset.uiScale;
  else document.documentElement.dataset.uiScale = String(settings.uiScale);
  window.dispatchEvent(new CustomEvent("ahdclient:settings"));
}
/** What a reset puts back: everything the page keeps, in the player's own language. */
export function defaultSettingsFor(language: ClientLanguage): ClientSettings {
  return { ...DEFAULT_SETTINGS, language, animations: !prefersReducedMotion() };
}
