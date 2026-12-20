#!/usr/bin/env node
// Writes the small manifest the Android app reads to learn that a newer direct
// download exists. Published next to the APK as AHDClient-android-latest.json.
// versionCode is derived the way Tauri derives it for the Android build, so the
// number here always matches the APK it describes.
import { createHash } from "node:crypto";
import { readFileSync, writeFileSync } from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
// Keep pageUrl on ops.lakesidegames.net so older 2.11.x installs accept the
// manifest; Caddy redirects /downloads/android to lakesidegames.net/download/a-house-divided/.
export const DOWNLOAD_PAGE = "https://ops.lakesidegames.net/downloads/android";
export const DEFAULT_APK_BASE = "https://ops.lakesidegames.net/downloads/";

function isDigits(part) {
  if (!part || part.length === 0) return false;
  for (let i = 0; i < part.length; i++) {
    const c = part.charCodeAt(i);
    if (c < 48 || c > 57) return false;
  }
  return true;
}

function isSha256Hex(value) {
  if (typeof value !== "string" || value.length !== 64) return false;
  const lower = value.toLowerCase();
  for (let i = 0; i < lower.length; i++) {
    const c = lower.charCodeAt(i);
    const digit = c >= 48 && c <= 57;
    const hex = c >= 97 && c <= 102;
    if (!digit && !hex) return false;
  }
  return true;
}

export function androidVersionCode(version) {
  if (typeof version !== "string") throw new Error(`not a plain x.y.z version: ${version}`);
  const parts = version.split(".");
  if (parts.length !== 3 || !parts.every(isDigits)) {
    throw new Error(`not a plain x.y.z version: ${version}`);
  }
  const [major, minor, patch] = parts.map(Number);
  if (minor > 999 || patch > 999) throw new Error(`version out of range: ${version}`);
  return major * 1_000_000 + minor * 1_000 + patch;
}

export function buildAndroidManifest(version, pageUrl = DOWNLOAD_PAGE, apk = null) {
  if (!URL.canParse(pageUrl) || new URL(pageUrl).protocol !== "https:") {
    throw new Error(`download page must use HTTPS: ${pageUrl}`);
  }
  const manifest = { versionCode: androidVersionCode(version), versionName: version, pageUrl };
  if (apk) {
    if (!apk.apkUrl || !URL.canParse(apk.apkUrl) || new URL(apk.apkUrl).protocol !== "https:") {
      throw new Error(`APK URL must use HTTPS: ${apk.apkUrl}`);
    }
    if (!isSha256Hex(apk.sha256)) {
      throw new Error(`APK sha256 must be 64 hex chars: ${apk.sha256}`);
    }
    manifest.apkUrl = apk.apkUrl;
    manifest.sha256 = apk.sha256.toLowerCase();
  }
  return manifest;
}

if (
  process.argv[1] &&
  path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)
) {
  let output = "AHDClient-android-latest.json";
  let apkPath = null;
  let apkUrl = null;
  let pageUrl = DOWNLOAD_PAGE;
  const args = process.argv.slice(2);
  for (let i = 0; i < args.length; i++) {
    const arg = args[i];
    if (arg === "--apk" && args[i + 1]) {
      apkPath = args[++i];
    } else if (arg === "--apk-url" && args[i + 1]) {
      apkUrl = args[++i];
    } else if (arg === "--page-url" && args[i + 1]) {
      pageUrl = args[++i];
    } else if (!arg.startsWith("--")) {
      output = arg;
    }
  }
  const version = JSON.parse(
    readFileSync(path.join(root, "apps/desktop/src-tauri/tauri.conf.json"), "utf8"),
  ).version;
  let apk = null;
  if (apkPath) {
    const sha256 = createHash("sha256").update(readFileSync(apkPath)).digest("hex");
    const resolvedUrl = apkUrl ?? `${DEFAULT_APK_BASE}AHDClient_${version}_universal.apk`;
    apk = { apkUrl: resolvedUrl, sha256 };
  }
  writeFileSync(output, `${JSON.stringify(buildAndroidManifest(version, pageUrl, apk), null, 2)}\n`);
}
