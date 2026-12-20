import { describe, expect, it } from "vitest";
import {
  DOWNLOAD_PAGE,
  androidVersionCode,
  buildAndroidManifest,
} from "./generate-android-manifest.mjs";

const SAMPLE_SHA = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

describe("android update manifest", () => {
  it("derives versionCode the way Tauri does", () => {
    expect(androidVersionCode("2.11.0")).toBe(2011000);
    expect(androidVersionCode("2.4.13")).toBe(2004013);
  });

  it("rejects versions Tauri could not encode", () => {
    expect(() => androidVersionCode("2.11")).toThrow();
    expect(() => androidVersionCode("2.11.0-beta")).toThrow();
    expect(() => androidVersionCode("2.1000.0")).toThrow();
  });

  it("carries the version and the download page", () => {
    expect(buildAndroidManifest("2.11.0")).toEqual({
      versionCode: 2011000,
      versionName: "2.11.0",
      pageUrl: DOWNLOAD_PAGE,
    });
    expect(() => buildAndroidManifest("2.11.0", "http://example.test/")).toThrow();
  });

  it("includes verified APK download metadata when provided", () => {
    expect(
      buildAndroidManifest("2.12.2", DOWNLOAD_PAGE, {
        apkUrl: "https://ops.lakesidegames.net/downloads/AHDClient_2.12.2_universal.apk",
        sha256: SAMPLE_SHA.toUpperCase(),
      }),
    ).toEqual({
      versionCode: 2012002,
      versionName: "2.12.2",
      pageUrl: DOWNLOAD_PAGE,
      apkUrl: "https://ops.lakesidegames.net/downloads/AHDClient_2.12.2_universal.apk",
      sha256: SAMPLE_SHA,
    });
    expect(() =>
      buildAndroidManifest("2.12.2", DOWNLOAD_PAGE, {
        apkUrl: "http://ops.lakesidegames.net/downloads/AHDClient_2.12.2_universal.apk",
        sha256: SAMPLE_SHA,
      }),
    ).toThrow();
    expect(() =>
      buildAndroidManifest("2.12.2", DOWNLOAD_PAGE, {
        apkUrl: "https://ops.lakesidegames.net/downloads/AHDClient_2.12.2_universal.apk",
        sha256: "not-a-sha",
      }),
    ).toThrow();
  });
});
