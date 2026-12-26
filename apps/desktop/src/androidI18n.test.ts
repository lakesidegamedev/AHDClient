import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import { describe, expect, it } from "vitest";

const RES_DIR = resolve(
  import.meta.dirname,
  "../src-tauri/gen/android/app/src/main/res",
);

const LOCALES = ["de", "es", "fr", "pt", "it"] as const;

function parseStringEntries(xml: string): Map<string, string> {
  const result = new Map<string, string>();
  let pos = 0;
  while (pos < xml.length) {
    const start = xml.indexOf("<string ", pos);
    if (start === -1) break;
    const nameAttr = xml.indexOf('name="', start);
    if (nameAttr === -1) break;
    const nameStart = nameAttr + 6;
    const nameEnd = xml.indexOf('"', nameStart);
    if (nameEnd === -1) break;
    const name = xml.slice(nameStart, nameEnd);
    const gt = xml.indexOf(">", nameEnd);
    if (gt === -1) break;
    const end = xml.indexOf("</string>", gt);
    if (end === -1) break;
    result.set(name, xml.slice(gt + 1, end));
    pos = end + 9;
  }
  return result;
}

function parsePluralsEntries(xml: string): Map<string, Map<string, string>> {
  const result = new Map<string, Map<string, string>>();
  let pos = 0;
  while (pos < xml.length) {
    const start = xml.indexOf("<plurals ", pos);
    if (start === -1) break;
    const nameAttr = xml.indexOf('name="', start);
    if (nameAttr === -1) break;
    const nameStart = nameAttr + 6;
    const nameEnd = xml.indexOf('"', nameStart);
    if (nameEnd === -1) break;
    const name = xml.slice(nameStart, nameEnd);
    const gt = xml.indexOf(">", nameEnd);
    if (gt === -1) break;
    const end = xml.indexOf("</plurals>", gt);
    if (end === -1) break;
    const body = xml.slice(gt + 1, end);
    const items = new Map<string, string>();
    let itemPos = 0;
    while (itemPos < body.length) {
      const iStart = body.indexOf("<item ", itemPos);
      if (iStart === -1) break;
      const qAttr = body.indexOf('quantity="', iStart);
      if (qAttr === -1) break;
      const qStart = qAttr + 10;
      const qEnd = body.indexOf('"', qStart);
      if (qEnd === -1) break;
      const quantity = body.slice(qStart, qEnd);
      const iGt = body.indexOf(">", qEnd);
      if (iGt === -1) break;
      const iEnd = body.indexOf("</item>", iGt);
      if (iEnd === -1) break;
      items.set(quantity, body.slice(iGt + 1, iEnd));
      itemPos = iEnd + 7;
    }
    result.set(name, items);
    pos = end + 10;
  }
  return result;
}

function extractFormatSpecifiers(value: string): string[] {
  const specs: string[] = [];
  let i = 0;
  while (i < value.length) {
    if (value[i] !== "%") {
      i += 1;
      continue;
    }
    if (i + 1 < value.length && value[i + 1] === "%") {
      specs.push("%%");
      i += 2;
      continue;
    }
    let j = i + 1;
    // Optional positional index like 1$
    const digitsStart = j;
    while (j < value.length) {
      const d = value.charAt(j);
      if (d < "0" || d > "9") break;
      j += 1;
    }
    if (j > digitsStart && j < value.length && value.charAt(j) === "$") {
      j += 1;
    } else {
      j = i + 1;
    }
    // Optional precision/width digits and dot
    while (j < value.length) {
      const d = value.charAt(j);
      if ((d < "0" || d > "9") && d !== ".") break;
      j += 1;
    }
    if (j < value.length) {
      const ch = value.charAt(j);
      if (ch === "s" || ch === "d" || ch === "f" || ch === "x" || ch === "X" || ch === "c") {
        specs.push(value.slice(i, j + 1));
        i = j + 1;
        continue;
      }
    }
    i += 1;
  }
  specs.sort();
  return specs;
}

function hasUnescapedSingleQuote(value: string): boolean {
  // Android allows raw apostrophes inside a double-quoted string resource.
  if (value.length >= 2 && value.startsWith('"') && value.endsWith('"')) return false;
  for (let i = 0; i < value.length; i += 1) {
    if (value[i] === "'" && (i === 0 || value[i - 1] !== "\\")) {
      return true;
    }
  }
  return false;
}

function readXml(dir: string): string {
  return readFileSync(resolve(RES_DIR, dir, "strings.xml"), "utf8");
}

describe("Android strings.xml localization parity", () => {
  const enXml = readXml("values");
  const enStrings = parseStringEntries(enXml);
  const enPlurals = parsePluralsEntries(enXml);

  it("parses the English resource table", () => {
    expect(enStrings.size).toBeGreaterThan(250);
    expect(enPlurals.size).toBeGreaterThan(0);
  });

  for (const locale of LOCALES) {
    it(`keeps full key parity and matching format specifiers in values-${locale}`, () => {
      const xml = readXml(`values-${locale}`);
      const localized = parseStringEntries(xml);
      const localizedPlurals = parsePluralsEntries(xml);

      const missingStrings = [...enStrings.keys()].filter((key) => !localized.has(key));
      const extraStrings = [...localized.keys()].filter((key) => !enStrings.has(key));
      expect(missingStrings, `missing strings in values-${locale}`).toEqual([]);
      expect(extraStrings, `extra strings in values-${locale}`).toEqual([]);

      for (const [key, enVal] of enStrings) {
        const val = localized.get(key) ?? "";
        expect(val.trim().length, `empty string ${key} in values-${locale}`).toBeGreaterThan(0);
        expect(
          extractFormatSpecifiers(val),
          `format specifiers mismatch for ${key} in values-${locale}`,
        ).toEqual(extractFormatSpecifiers(enVal));
        expect(
          hasUnescapedSingleQuote(val),
          `unescaped apostrophe in ${key} (values-${locale}): ${val}`,
        ).toBe(false);
      }

      const missingPlurals = [...enPlurals.keys()].filter((key) => !localizedPlurals.has(key));
      const extraPlurals = [...localizedPlurals.keys()].filter((key) => !enPlurals.has(key));
      expect(missingPlurals, `missing plurals in values-${locale}`).toEqual([]);
      expect(extraPlurals, `extra plurals in values-${locale}`).toEqual([]);

      for (const [key, enItems] of enPlurals) {
        const items = localizedPlurals.get(key);
        expect(items, `missing plural ${key} in values-${locale}`).toBeDefined();
        for (const [qty, enVal] of enItems) {
          const val = items?.get(qty) ?? "";
          expect(val.trim().length, `empty plural ${key}[${qty}] in values-${locale}`).toBeGreaterThan(0);
          expect(
            extractFormatSpecifiers(val),
            `plural format mismatch for ${key}[${qty}] in values-${locale}`,
          ).toEqual(extractFormatSpecifiers(enVal));
          expect(
            hasUnescapedSingleQuote(val),
            `unescaped apostrophe in ${key}[${qty}] (values-${locale}): ${val}`,
          ).toBe(false);
        }
      }
    });
  }

  it("uses no en or em dashes in any Android strings.xml file", () => {
    for (const dir of ["values", ...LOCALES.map((l) => `values-${l}`)]) {
      const xml = readXml(dir);
      expect(xml.includes("\u2013"), `en dash found in ${dir}/strings.xml`).toBe(false);
      expect(xml.includes("\u2014"), `em dash found in ${dir}/strings.xml`).toBe(false);
    }
  });
});
