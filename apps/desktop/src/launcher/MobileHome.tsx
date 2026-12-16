import type { ReactNode } from "react";
import logo from "../../src-tauri/icons/128x128.png";
import atlas from "../assets/mobile-atlas.svg";
import { useT } from "../i18n.js";
import "./mobile-home.css";

type Props = {
  signedIn: boolean;
  settings: ReactNode;
  account: ReactNode;
  briefing: ReactNode;
  ask: ReactNode;
  error: string | null;
  onPlay: () => void;
  onSandbox?: (() => void) | undefined;
};

export function MobileHome({ signedIn, settings, account, briefing, ask, error, onPlay, onSandbox }: Props): JSX.Element {
  const t = useT();
  const nativeTabs = (window as { __ahdclientNativeTabs?: boolean }).__ahdclientNativeTabs;
  return (
    <main className="mobile-home">
      <header className="mobile-home-header">
        <div className="mobile-home-brand">
          <img src={logo} width="34" height="34" alt="" />
          <span>A House Divided</span>
        </div>
        {settings}
      </header>

      <section className="mobile-home-hero" aria-labelledby="mobile-home-title">
        <img className="mobile-home-atlas" src={atlas} width="360" height="360" alt="" />
        <div className="mobile-home-intro">
          <p className="mobile-home-kicker">{t("mobileHome.multiplayer")}</p>
          <h1 id="mobile-home-title">
            {signedIn ? t("mobileHome.welcomeBack") : t("mobileHome.title")}
          </h1>
          <p>{t(signedIn ? "mobileHome.returningBody" : "mobileHome.description")}</p>
        </div>
      </section>

      <div className="mobile-home-content">
        {error && <p className="mobile-home-error" role="alert">{error}</p>}
        {signedIn ? (
          <>
            <button type="button" className="mobile-home-primary" onClick={onPlay}>
              {t("mobileHome.play")} <span aria-hidden="true">→</span>
            </button>
            <div className="mobile-home-account">{account}</div>
          </>
        ) : (
          <>
            <a className="mobile-home-primary" href="https://ahousedividedgame.com/register">
              {t("launcher.createAccount")} <span aria-hidden="true">→</span>
            </a>
            <p className="mobile-home-signin">
              {t("mobileHome.alreadyPlay")} <a href="https://ahousedividedgame.com/login">{t("mobileHome.signIn")}</a>
            </p>
          </>
        )}

        <nav className="mobile-home-links" aria-label={t("mobileHome.explore")}>
          <a className="mobile-home-row" href="https://ahousedividedgame.com/world">
            <span>
              <strong>{t("mobileHome.explore")}</strong>
              <small>{t(signedIn ? "mobileHome.worldBody" : "mobileHome.guestBody")}</small>
            </span>
            <span aria-hidden="true">↗</span>
          </a>
          {onSandbox && <button className="mobile-home-row" type="button" onClick={onSandbox}>
            <strong>{t("launcher.enterSandbox")}</strong><span aria-hidden="true">↗</span>
          </button>}
        </nav>
        {!nativeTabs && <div className="mobile-home-shortcuts">{briefing}{ask}</div>}
      </div>
    </main>
  );
}
