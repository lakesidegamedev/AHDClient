/** @vitest-environment jsdom */
import { afterEach, describe, expect, it, vi } from "vitest";
import {
  DEFAULT_SETTINGS,
  applySettings,
  readSettings,
  resetAppearanceSettings,
  writeSettings,
} from "./settings.js";

afterEach(() => {
  localStorage.clear();
  vi.unstubAllGlobals();
});

describe("client preferences", () => {
  it("defaults to same-window gameplay and sleek solid surfaces", () => {
    expect(readSettings()).toEqual(DEFAULT_SETTINGS);
    expect(readSettings().separateWindow).toBe(false);
    expect(readSettings().surfaceStyle).toBe("solid");
    expect(readSettings().themeMode).toBe("game");
    expect(readSettings().density).toBe("comfortable");
    expect(readSettings().seasonalEffects).toBe(true);
  });

  it("persists an explicit statistics opt-out across reloads", () => {
    writeSettings({ ...DEFAULT_SETTINGS, shareStatistics: false });
    expect(readSettings().shareStatistics).toBe(false);
  });

  it("migrates v1 preferences losslessly into v2", () => {
    localStorage.setItem(
      "ahdclient.settings.v1",
      JSON.stringify({ animations: false, autosaveEvery: 5, autoHideBars: true, autoHideDelaySeconds: 12 }),
    );
    const migrated = readSettings();
    expect(migrated.animations).toBe(false);
    expect(migrated.autosaveEvery).toBe(5);
    expect(migrated.autoHideBars).toBe(true);
    expect(migrated.autoHideDelaySeconds).toBe(12);
    expect(migrated.surfaceStyle).toBe("solid");
    expect(migrated.themeMode).toBe("game");
  });

  it("does not accept string booleans or unknown persisted fields", () => {
    localStorage.setItem("ahdclient.settings.v2", '{"separateWindow":"false","accountToken":"secret","animations":false}');
    expect(readSettings()).toEqual({ ...DEFAULT_SETTINGS, animations: false });
  });

  it("defaults to an autosave every turn and only accepts a whole number from 0 to 100", () => {
    expect(readSettings().autosaveEvery).toBe(1);
    for (const [stored, expected] of [[0, 0], [5, 5], [101, 1], [-1, 1], [2.5, 1]] as const) {
      localStorage.setItem("ahdclient.settings.v2", JSON.stringify({ autosaveEvery: stored }));
      expect(readSettings().autosaveEvery).toBe(expected);
    }
    localStorage.setItem("ahdclient.settings.v2", '{"autosaveEvery":"5"}');
    expect(readSettings().autosaveEvery).toBe(1);
  });

  it("validates v2 appearance, navigation, and metrics fields", () => {
    localStorage.setItem(
      "ahdclient.settings.v2",
      JSON.stringify({
        surfaceStyle: "translucent",
        themeMode: "light",
        density: "compact",
        seasonalEffects: false,
        startupTarget: "world",
        topBarClockStyle: "ring",
        showTabLabels: false,
        showStatusStrip: false,
        pinnedMetrics: ["turn", "actions", "bad-metric", "income", "cash"],
      }),
    );
    const loaded = readSettings();
    expect(loaded.surfaceStyle).toBe("translucent");
    expect(loaded.themeMode).toBe("light");
    expect(loaded.density).toBe("compact");
    expect(loaded.seasonalEffects).toBe(false);
    expect(loaded.startupTarget).toBe("world");
    expect(loaded.topBarClockStyle).toBe("ring");
    expect(loaded.showTabLabels).toBe(false);
    expect(loaded.showStatusStrip).toBe(false);
    expect(loaded.pinnedMetrics).toEqual(["actions", "cash"]);
  });

  it("rejects invalid v2 enum values", () => {
    localStorage.setItem(
      "ahdclient.settings.v2",
      JSON.stringify({ surfaceStyle: "glass", themeMode: "neon", density: "huge", startupTarget: "evil" }),
    );
    const loaded = readSettings();
    expect(loaded.surfaceStyle).toBe("solid");
    expect(loaded.themeMode).toBe("game");
    expect(loaded.density).toBe("comfortable");
    expect(loaded.startupTarget).toBe("live");
  });

  it("resets appearance without losing gameplay or privacy settings", () => {
    const custom = {
      ...DEFAULT_SETTINGS,
      autosaveEvery: 10,
      shareStatistics: false,
      startupTarget: "world" as const,
      surfaceStyle: "translucent" as const,
      density: "compact" as const,
      seasonalEffects: false,
      topBarClockStyle: "ring" as const,
    };
    const next = resetAppearanceSettings(custom);
    expect(next.autosaveEvery).toBe(10);
    expect(next.shareStatistics).toBe(false);
    expect(next.startupTarget).toBe("world");
    expect(next.surfaceStyle).toBe("solid");
    expect(next.density).toBe("comfortable");
    expect(next.seasonalEffects).toBe(true);
    expect(next.topBarClockStyle).toBe("chip");
  });

  it("opens into the game by default and only accepts a real boolean", () => {
    expect(readSettings().openGameOnStart).toBe(true);
    localStorage.setItem("ahdclient.settings.v2", '{"openGameOnStart":false}');
    expect(readSettings().openGameOnStart).toBe(false);
    localStorage.setItem("ahdclient.settings.v2", '{"openGameOnStart":"no"}');
    expect(readSettings().openGameOnStart).toBe(true);
  });

  it("keeps auto-hide bars off by default and validates the delay range", () => {
    expect(readSettings().autoHideBars).toBe(false);
    expect(readSettings().autoHideDelaySeconds).toBe(4);
    localStorage.setItem("ahdclient.settings.v2", '{"autoHideBars":true,"autoHideDelaySeconds":12}');
    expect(readSettings().autoHideBars).toBe(true);
    expect(readSettings().autoHideDelaySeconds).toBe(12);
    for (const [stored, expected] of [[0, 4], [1, 1], [60, 60], [61, 4], [3.6, 4], ["10", 4]] as const) {
      localStorage.setItem("ahdclient.settings.v2", JSON.stringify({ autoHideDelaySeconds: stored }));
      expect(readSettings().autoHideDelaySeconds).toBe(expected);
    }
    localStorage.setItem("ahdclient.settings.v2", '{"autoHideBars":"yes"}');
    expect(readSettings().autoHideBars).toBe(false);
  });

  it("turns animations off when the OS asks for reduced motion, unless the player chose", () => {
    vi.stubGlobal("matchMedia", () => ({ matches: true }));
    expect(readSettings().animations).toBe(false);
    localStorage.setItem("ahdclient.settings.v2", '{"animations":true}');
    expect(readSettings().animations).toBe(true);
  });

  it("accepts only the offered interface sizes", () => {
    expect(DEFAULT_SETTINGS.uiScale).toBe(100);
    localStorage.setItem("ahdclient.settings.v2", '{"uiScale":125}');
    expect(readSettings().uiScale).toBe(125);
    localStorage.setItem("ahdclient.settings.v2", '{"uiScale":300}');
    expect(readSettings().uiScale).toBe(100);
  });

  it("applies appearance and interface size attributes to the document", () => {
    applySettings({ ...DEFAULT_SETTINGS, uiScale: 110, surfaceStyle: "translucent", themeMode: "dark", density: "compact" });
    expect(document.documentElement.dataset.uiScale).toBe("110");
    expect(document.documentElement.dataset.surface).toBe("translucent");
    expect(document.documentElement.dataset.themeMode).toBe("dark");
    expect(document.documentElement.dataset.density).toBe("compact");
    expect(document.documentElement.style.getPropertyValue("--ui-scale")).toBe("1.1");
    applySettings(DEFAULT_SETTINGS);
    expect(document.documentElement.dataset.uiScale).toBeUndefined();
    expect(document.documentElement.dataset.surface).toBe("solid");
    expect(document.documentElement.dataset.themeMode).toBe("game");
    expect(document.documentElement.dataset.density).toBe("comfortable");
  });
});
