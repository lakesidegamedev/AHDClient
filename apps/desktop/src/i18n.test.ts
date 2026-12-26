import { describe, expect, it } from "vitest";
import { defaultLanguage, translate } from "./i18n.js";
import { DE } from "./i18n.de.js";
import { EN } from "./i18n.en.js";
import { ES } from "./i18n.es.js";
import { FR } from "./i18n.fr.js";
import { IT } from "./i18n.it.js";
import { PT } from "./i18n.pt.js";

describe("client language", () => {
  it("follows German, Spanish, French, Portuguese and Italian operating-system locales and falls back to English", () => {
    expect(defaultLanguage(["de-DE"])).toBe("de");
    expect(defaultLanguage(["de-CH", "en"])).toBe("de");
    expect(defaultLanguage(["es-ES"])).toBe("es");
    expect(defaultLanguage(["es-MX", "en"])).toBe("es");
    expect(defaultLanguage(["fr-FR"])).toBe("fr");
    expect(defaultLanguage(["fr-CA", "en"])).toBe("fr");
    expect(defaultLanguage(["pt-BR"])).toBe("pt");
    expect(defaultLanguage(["pt-PT", "en"])).toBe("pt");
    expect(defaultLanguage(["it-IT"])).toBe("it");
    expect(defaultLanguage(["it-CH", "en"])).toBe("it");
    expect(defaultLanguage(["ja-JP"])).toBe("en");
  });

  it("has German, Spanish, French, Portuguese and Italian client-shell copy", () => {
    expect(translate("de", "settings.title")).toBe("Einstellungen");
    expect(translate("de", "launcher.newGame")).toBe("Neues Spiel");
    expect(translate("de", "runtime.label")).toBe("Spielversion");
    expect(translate("es", "settings.title")).toBe("Ajustes");
    expect(translate("es", "launcher.newGame")).toBe("Nueva partida");
    expect(translate("es", "mobileHome.support")).toBe("Apoyar el juego");
    expect(translate("fr", "settings.title")).toBe("Paramètres");
    expect(translate("fr", "launcher.newGame")).toBe("Nouvelle partie");
    expect(translate("fr", "mobileHome.support")).toBe("Soutenir le jeu");
    expect(translate("pt", "settings.title")).toBe("Definições");
    expect(translate("pt", "launcher.newGame")).toBe("Novo jogo");
    expect(translate("pt", "mobileHome.support")).toBe("Apoiar o jogo");
    expect(translate("it", "settings.title")).toBe("Impostazioni");
    expect(translate("it", "launcher.newGame")).toBe("Nuova partita");
    expect(translate("it", "mobileHome.support")).toBe("Sostieni il gioco");
  });

  it("fills placeholders and keeps them identical across all languages", () => {
    expect(translate("en", "settings.autosaveEveryN", { n: 5 })).toBe("Every 5 turns");
    expect(translate("de", "settings.autosaveEveryN", { n: 5 })).toBe("Alle 5 Züge");
    expect(translate("es", "settings.autosaveEveryN", { n: 5 })).toBe("Cada 5 turnos");
    expect(translate("fr", "settings.autosaveEveryN", { n: 5 })).toBe("Tous les 5 tours");
    expect(translate("pt", "settings.autosaveEveryN", { n: 5 })).toBe("A cada 5 turnos");
    expect(translate("it", "settings.autosaveEveryN", { n: 5 })).toBe("Ogni 5 turni");
    const holes = (text: string) => (text.match(/\{\w+\}/g) ?? []).sort().join(",");
    for (const key of Object.keys(EN) as (keyof typeof EN)[]) {
      for (const pack of [DE, ES, FR, PT, IT]) {
        expect(pack[key], key).toBeTruthy();
        expect(holes(pack[key]), key).toBe(holes(EN[key]));
      }
    }
  });

  it("uses no dashes in player copy", () => {
    for (const text of [...Object.values(EN), ...Object.values(DE), ...Object.values(ES), ...Object.values(FR), ...Object.values(PT), ...Object.values(IT)]) {
      expect(text).not.toMatch(/[\u2013\u2014]/);
    }
  });
});

describe("client screens in German", () => {
  it("has German copy for the screens and dialogs", () => {
    expect(translate("de", "worlds.title")).toBe("Deine Welten");
    expect(translate("de", "boot.retry")).toBe("Noch einmal versuchen");
    expect(translate("de", "worldsim.completed", { n: 3 })).toBe("3 Züge abgeschlossen");
  });

  it("never shows engine jargon in player copy", () => {
    for (const text of Object.values(EN)) expect(text).not.toMatch(/\bNPPs?\b/);
  });
});
