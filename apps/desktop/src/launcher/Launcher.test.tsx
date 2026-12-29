/** @vitest-environment jsdom */
import { readFileSync } from "node:fs";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { cleanup, render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { Launcher } from "./Launcher.js";
import type { WorldMeta } from "../worlds.js";
import { resolveCapabilities } from "../capabilities.js";

vi.mock("./CommandGlobe.js", () => ({
  CommandGlobe: () => null,
  themeForEra: () => ({ phosphor: "#0f0" }),
}));

const world: WorldMeta = {
  slot: "cold-war-1953",
  name: "Cold War, 1953",
  preset: "1953-default",
  createdAt: "2026-09-05T00:00:00Z",
  lastPlayedAt: "2026-09-05T01:00:00Z",
  turn: 12,
  character: "Senator Example",
};

function renderLauncher(overrides: Partial<Parameters<typeof Launcher>[0]> = {}) {
  const props = {
    onNewWorld: vi.fn(),
    onContinue: vi.fn(),
    onLoad: vi.fn(),
    onPlayOnline: vi.fn(),
    error: null,
    onClearError: vi.fn(),
    latestWorld: null,
    runningSlot: null,
    continueBusy: false,
    sandboxGate: null,
    ...overrides,
  };
  render(<Launcher {...props} />);
  return props;
}

describe("Launcher", () => {
  beforeEach(() => localStorage.clear());
  afterEach(cleanup);

  it("keeps singleplayer actions together until New Game opens era selection", async () => {
    const props = renderLauncher();
    expect(screen.getByRole("button", { name: "New Game" })).toBeTruthy();
    expect(screen.getByRole("button", { name: "Load Game" })).toBeTruthy();
    expect(screen.queryByRole("list", { name: "Starting era timeline" })).toBeNull();
    await userEvent.click(screen.getByRole("button", { name: "New Game" }));
    expect(screen.getAllByText("Cold War dawn")).toHaveLength(2);
    await userEvent.click(screen.getByRole("button", { name: /1979/ }));
    expect(screen.getAllByText("Late Cold War")).toHaveLength(2);
    await userEvent.click(screen.getByRole("button", { name: /1953/ }));
    await userEvent.click(screen.getByRole("button", { name: /Start new game/ }));
    expect(props.onNewWorld).toHaveBeenCalledWith("1953");
  });

  it("quick start skips setup for the chosen era", async () => {
    const onQuickStart = vi.fn();
    const props = renderLauncher({ onQuickStart });
    expect(screen.queryByRole("button", { name: "Quick start" })).toBeNull();
    await userEvent.click(screen.getByRole("button", { name: "New Game" }));
    await userEvent.click(screen.getByRole("button", { name: /1979/ }));
    await userEvent.click(screen.getByRole("button", { name: "Quick start" }));
    expect(onQuickStart).toHaveBeenCalledWith("1979");
    expect(props.onNewWorld).not.toHaveBeenCalled();
  });

  it("starts a new world in the selected era", async () => {
    const props = renderLauncher();
    await userEvent.click(screen.getByRole("button", { name: "New Game" }));
    await userEvent.click(screen.getByRole("button", { name: /1979/ }));
    await userEvent.click(screen.getByRole("button", { name: /Start new game/ }));
    expect(props.onNewWorld).toHaveBeenCalledWith("1979");
  });

  it("presents every era as one chronological timeline", async () => {
    renderLauncher();
    await userEvent.click(screen.getByRole("button", { name: "New Game" }));
    const timeline = screen.getByRole("list", { name: "Starting era timeline" });
    expect(timeline.querySelectorAll('[role="listitem"]')).toHaveLength(8);
    expect(timeline.querySelector('button[aria-current="true"]')?.textContent).toContain("1953");
  });

  it("gives the selected era preview the full panel width", () => {
    const css = readFileSync("src/launcher/launcher.css", "utf8");
    expect(css).toMatch(/\.launcher-era-carousel\s*\{[^}]*grid-template-columns:\s*minmax\(0,\s*1fr\)/s);
    expect(css).toMatch(/\.launcher-era-timeline button small\s*\{[^}]*white-space:\s*normal/s);
    expect(css).not.toMatch(/\.launcher-era-timeline button small\s*\{[^}]*text-overflow:\s*ellipsis/s);
    expect(css).toMatch(/\.launcher-era-photo\s*\{[^}]*object-fit:\s*contain/s);
  });

  it("renders the launcher in German when the locale setting selects it", () => {
    renderLauncher({ language: "de" });
    expect(screen.getByRole("button", { name: /Einzelspieler/ })).toBeTruthy();
    expect(screen.getByRole("button", { name: "Mehrspieler" })).toBeTruthy();
    expect(screen.getByRole("button", { name: "Neues Spiel" })).toBeTruthy();
  });

  it("keeps era photography hidden until New Game and delegates source opening", async () => {
    localStorage.removeItem("ahdclient.launcher.era");
    const onPhotoSource = vi.fn();
    renderLauncher({ onPhotoSource });
    expect(screen.queryByAltText(/Eisenhower's 1953/)).toBeNull();
    await userEvent.click(screen.getByRole("button", { name: "New Game" }));
    await userEvent.click(screen.getByRole("button", { name: /1953/ }));
    expect(screen.getByAltText(/Eisenhower's 1953/)).toBeTruthy();
    await userEvent.click(screen.getByRole("button", { name: "Photo source" }));
    expect(onPhotoSource).toHaveBeenCalledWith("1953");
  });

  it("continues the most recent world by slot", async () => {
    const props = renderLauncher({ latestWorld: world });
    await userEvent.click(screen.getByRole("button", { name: /Continue/ }));
    expect(props.onContinue).toHaveBeenCalledWith("cold-war-1953");
    expect(screen.getByText(/turn 12/)).toBeTruthy();
  });

  it("puts Continue first and primary when a world exists, like the phone title screen", () => {
    renderLauncher({ latestWorld: world });
    const buttons = screen.getAllByRole("button");
    const labels = [...document.querySelectorAll(".launcher-actions button")].map((button) => button.textContent ?? "");
    const continueIndex = labels.findIndex((label) => label.includes("Continue"));
    const newGameIndex = labels.findIndex((label) => label.includes("New Game"));
    expect(continueIndex).toBeGreaterThanOrEqual(0);
    expect(newGameIndex).toBeGreaterThan(continueIndex);
    expect(buttons.some((button) => /Continue/.test(button.textContent ?? "") && button.classList.contains("launcher-btn-primary"))).toBe(true);
  });

  it("says Resume when that world's server is already running", () => {
    renderLauncher({ latestWorld: world, runningSlot: world.slot });
    expect(screen.getByRole("button", { name: /Resume/ })).toBeTruthy();
  });

  it("hands multiplayer to the guarded online window", async () => {
    const props = renderLauncher();
    await userEvent.click(screen.getByRole("button", { name: "Multiplayer" }));
    await userEvent.click(screen.getByRole("button", { name: /Enter multiplayer/ }));
    expect(props.onPlayOnline).toHaveBeenCalledWith("live");
  });

  it("offers the sandbox server when enabled by server flag", async () => {
    const props = renderLauncher({ sandboxAvailable: true });
    await userEvent.click(screen.getByRole("button", { name: "Sandbox" }));
    await userEvent.click(screen.getByRole("button", { name: /Enter sandbox/ }));
    expect(props.onPlayOnline).toHaveBeenCalledWith("sandbox");
  });

  it("offers World Divided when enabled by server flag and hides it when off", async () => {
    const props = renderLauncher({ worldAvailable: true });
    await userEvent.click(screen.getByRole("button", { name: "World Divided" }));
    await userEvent.click(screen.getByRole("button", { name: /Enter World Divided/ }));
    expect(props.onPlayOnline).toHaveBeenCalledWith("world");
    cleanup();
    renderLauncher({ worldAvailable: false });
    expect(screen.queryByRole("button", { name: "World Divided" })).toBeNull();
  });
  it("keeps every client control in the top bar on desktop", () => {
    renderLauncher({
      accountControl: <button>Account</button>,
      briefingControl: <button>Briefing</button>,
      settingsControl: <button>Settings</button>,
      askControl: <button>Ask</button>,
    });
    const bar = screen.getByRole("navigation", { name: "Client" });
    expect([...bar.querySelectorAll("button")].map((b) => b.textContent)).toEqual([
      "Account",
      "Briefing",
      "Settings",
      "Ask",
    ]);
    expect(document.querySelector(".launcher-quick")).toBeNull();
  });

  it("tells phone players what the bottom bar does, and keeps the desktop line", () => {
    renderLauncher({ mobile: true });
    expect(
      screen.getByText(
        "Your session stays in the app. The bar at the bottom moves between your company, state, nation and actions, and More holds Briefing, Inbox and Ask.",
      ),
    ).toBeTruthy();
    expect(document.body.textContent).not.toContain("Use the tabs at the bottom");
    cleanup();
    localStorage.setItem("ahdclient.launcher.mode", "mp");
    renderLauncher();
    expect(screen.getByText("Your account and session stay together in the app.")).toBeTruthy();
    expect(document.body.textContent).not.toContain("bar at the bottom");
  });

  it("leaves Briefing and Ask to the native tab bar once it is attached", () => {
    (window as { __ahdclientNativeTabs?: boolean }).__ahdclientNativeTabs = true;
    try {
      renderLauncher({
        mobile: true,
        accountControl: <button>Account</button>,
        briefingControl: <button>Briefing</button>,
        settingsControl: <button>Settings</button>,
        askControl: <button>Ask</button>,
      });
      expect(document.querySelector(".launcher-quick")).toBeNull();
      expect(screen.queryByRole("button", { name: "Briefing" })).toBeNull();
    } finally {
      delete (window as { __ahdclientNativeTabs?: boolean }).__ahdclientNativeTabs;
    }
  });

  it("moves Briefing and Ask beside the main action on phones", () => {
    renderLauncher({
      mobile: true,
      accountControl: <button>Account</button>,
      briefingControl: <button>Briefing</button>,
      settingsControl: <button>Settings</button>,
      askControl: <button>Ask</button>,
    });
    const bar = screen.getByRole("navigation", { name: "Client" });
    expect([...bar.querySelectorAll("button")].map((b) => b.textContent)).toEqual(["Account", "Settings"]);
    const quick = document.querySelector(".launcher-actions .launcher-quick")!;
    expect([...quick.querySelectorAll("button")].map((b) => b.textContent)).toEqual(["Briefing", "Ask"]);
  });

  it("offers only the online modes on mobile and defaults to multiplayer", async () => {
    localStorage.setItem("ahdclient.launcher.mode", "sp");
    const props = renderLauncher({ mobile: true, sandboxAvailable: true });
    expect(screen.queryByRole("button", { name: /Singleplayer/ })).toBeNull();
    expect(screen.queryByRole("button", { name: /Worldsim/ })).toBeNull();
    expect(screen.queryByRole("button", { name: "New Game" })).toBeNull();
    expect(screen.queryByRole("button", { name: "Load Game" })).toBeNull();
    expect(screen.getByRole("button", { name: "Multiplayer" }).getAttribute("aria-pressed")).toBe("true");
    await userEvent.click(screen.getByRole("button", { name: /Enter multiplayer/ }));
    expect(props.onPlayOnline).toHaveBeenCalledWith("live");
    await userEvent.click(screen.getByRole("button", { name: "Sandbox" }));
    await userEvent.click(screen.getByRole("button", { name: /Enter sandbox/ }));
    expect(props.onPlayOnline).toHaveBeenCalledWith("sandbox");
    localStorage.removeItem("ahdclient.launcher.mode");
  });

  it("hides the sandbox on mobile unless the account already has it", async () => {
    localStorage.setItem("ahdclient.launcher.mode", "sandbox");
    renderLauncher({ mobile: true, sandboxAvailable: false });
    expect(screen.queryByRole("button", { name: "Sandbox" })).toBeNull();
    expect(screen.queryByText(/Supporter/)).toBeNull();
    expect(screen.getByRole("button", { name: /Enter multiplayer/ })).toBeTruthy();
    expect(localStorage.getItem("ahdclient.launcher.mode")).toBe("mp");
  });
});

describe("Launcher with a runtime manifest", () => {
  const manifest = resolveCapabilities({
    schemaVersion: 1,
    gameVersion: "1.20.0",
    rulesVersion: "1.0.0",
    defaultPreset: "2027-default",
    presets: [
      { preset: "1979-default", era: "1979", seedable: false, playerCountries: [], computerCountries: [], backgroundCountries: [] },
      {
        preset: "2027-default",
        era: "2027",
        seedable: true,
        playerCountries: [{ id: "US", name: "United States" }],
        computerCountries: [
          { id: "UK", name: "United Kingdom" },
          { id: "DE", name: "Germany" },
          { id: "JP", name: "Japan" },
          { id: "CN", name: "China" },
        ],
        backgroundCountries: [],
      },
    ],
    modes: ["normal"],
    difficulties: ["normal"],
    autonomyLevels: ["v6"],
    defaultAutonomyLevel: "v6",
    featureFlags: [],
  });

  beforeEach(() => localStorage.clear());
  afterEach(() => cleanup());

  it("offers only seedable eras, defaulting to the manifest preset", async () => {
    renderLauncher({ capabilities: manifest });
    await userEvent.click(screen.getByRole("button", { name: /New Game/ }));
    const timeline = screen.getByRole("list", { name: /timeline/i });
    expect(timeline.textContent).toContain("2027");
    expect(timeline.textContent).not.toContain("1979");
    expect(screen.getByText(/You play in the United States\. The United Kingdom, Germany, Japan and China are run by the computer\./)).toBeTruthy();
  });

  it("lists unseedable eras under Classic eras only when Classic is available", async () => {
    renderLauncher({ capabilities: manifest, classicAvailable: true, onClassicEras: vi.fn() });
    await userEvent.click(screen.getByRole("button", { name: /New Game/ }));
    expect(screen.getByText("Classic eras")).toBeTruthy();
  });

  it("offers the one-time download before Classic is installed, then starts eras directly", async () => {
    const onClassicEras = vi.fn();
    const onClassicEra = vi.fn();
    renderLauncher({ capabilities: manifest, classicAvailable: true, classicSizeLabel: "310 MB", onClassicEras, onClassicEra });
    await userEvent.click(screen.getByRole("button", { name: /New Game/ }));
    expect(screen.getByText(/One-time download, 310 MB/)).toBeTruthy();
    await userEvent.click(screen.getByRole("button", { name: "Get Classic eras" }));
    expect(onClassicEras).toHaveBeenCalled();
    expect(onClassicEra).not.toHaveBeenCalled();
    cleanup();

    renderLauncher({ capabilities: manifest, classicAvailable: true, classicInstalled: true, onClassicEras, onClassicEra });
    await userEvent.click(screen.getByRole("button", { name: /New Game/ }));
    expect(screen.queryByRole("button", { name: "Get Classic eras" })).toBeNull();
    await userEvent.click(screen.getByRole("button", { name: /1979/ }));
    expect(onClassicEra).toHaveBeenCalledWith("1979");
  });
});
