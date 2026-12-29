import { describe, expect, it } from "vitest";
import { DEFAULT_CLIENT_FLAGS, normalizeClientFlags } from "./clientFlags.js";

describe("clientFlags", () => {
  it("defaults world on and sandbox off on missing or invalid payloads", () => {
    expect(normalizeClientFlags(null)).toEqual(DEFAULT_CLIENT_FLAGS);
    expect(normalizeClientFlags({ version: 2, features: {} })).toEqual(DEFAULT_CLIENT_FLAGS);
    expect(DEFAULT_CLIENT_FLAGS.features.world.enabled).toBe(true);
    expect(DEFAULT_CLIENT_FLAGS.features.sandbox.enabled).toBe(false);
  });

  it("accepts valid server flags and rejects spoofed origins", () => {
    const valid = normalizeClientFlags({
      version: 1,
      features: {
        world: { enabled: true, url: "https://world.ahousedividedgame.com", label: "World Divided" },
        sandbox: { enabled: true, url: "https://evil.example", label: "Spoof" },
      },
    });
    expect(valid.features.world.enabled).toBe(true);
    expect(valid.features.world.label).toBe("World Divided");
    expect(valid.features.sandbox.enabled).toBe(false);
    expect(valid.features.sandbox.url).toBe("https://sandbox.ahousedividedgame.com");
  });

  it("requires literal boolean true to enable a surface", () => {
    const coerced = normalizeClientFlags({
      version: 1,
      features: {
        world: { enabled: "true", url: "https://world.ahousedividedgame.com", label: "World Divided" },
        sandbox: { enabled: 1, url: "https://sandbox.ahousedividedgame.com", label: "Sandbox" },
      },
    });
    expect(coerced.features.world.enabled).toBe(false);
    expect(coerced.features.sandbox.enabled).toBe(false);
  });
});
