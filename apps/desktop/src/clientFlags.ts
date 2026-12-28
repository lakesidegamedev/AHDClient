import { invoke } from "@tauri-apps/api/core";

export interface ClientFeatureFlag {
  enabled: boolean;
  url: string;
  label: string;
}

export interface ClientFlags {
  version: 1;
  features: {
    world: ClientFeatureFlag;
    sandbox: ClientFeatureFlag;
  };
}

export const WORLD_ORIGIN = "https://world.ahousedividedgame.com";
export const SANDBOX_ORIGIN = "https://sandbox.ahousedividedgame.com";

export const DEFAULT_CLIENT_FLAGS: ClientFlags = {
  version: 1,
  features: {
    world: { enabled: false, url: WORLD_ORIGIN, label: "World Divided" },
    sandbox: { enabled: false, url: SANDBOX_ORIGIN, label: "Sandbox" },
  },
};

function isAllowedOrigin(raw: unknown, expected: string): boolean {
  if (typeof raw !== "string") return false;
  return raw === expected;
}

function readFeature(raw: unknown, expectedUrl: string, fallbackLabel: string): ClientFeatureFlag {
  if (!raw || typeof raw !== "object") {
    return { enabled: false, url: expectedUrl, label: fallbackLabel };
  }
  const obj = raw as Record<string, unknown>;
  if (!isAllowedOrigin(obj.url, expectedUrl)) {
    return { enabled: false, url: expectedUrl, label: fallbackLabel };
  }
  const label = typeof obj.label === "string" && obj.label.trim().length > 0
    ? obj.label.trim().slice(0, 40)
    : fallbackLabel;
  return {
    enabled: obj.enabled === true,
    url: expectedUrl,
    label,
  };
}

export function normalizeClientFlags(raw: unknown): ClientFlags {
  if (!raw || typeof raw !== "object") return DEFAULT_CLIENT_FLAGS;
  const obj = raw as Record<string, unknown>;
  if (obj.version !== 1 || !obj.features || typeof obj.features !== "object") {
    return DEFAULT_CLIENT_FLAGS;
  }
  const features = obj.features as Record<string, unknown>;
  return {
    version: 1,
    features: {
      world: readFeature(features.world, WORLD_ORIGIN, "World Divided"),
      sandbox: readFeature(features.sandbox, SANDBOX_ORIGIN, "Sandbox"),
    },
  };
}

export async function getClientFlags(): Promise<ClientFlags> {
  try {
    const result = await invoke<unknown>("get_client_flags");
    return normalizeClientFlags(result);
  } catch {
    return DEFAULT_CLIENT_FLAGS;
  }
}

export async function refreshClientFlags(): Promise<ClientFlags> {
  try {
    const result = await invoke<unknown>("refresh_client_flags");
    return normalizeClientFlags(result);
  } catch {
    return DEFAULT_CLIENT_FLAGS;
  }
}
