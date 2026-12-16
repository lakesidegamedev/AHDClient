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

      <div className="mobile-home-content">
        <section className="mobile-home-intro" aria-labelledby="mobile-home-title">
          <h1 id="mobile-home-title">
            {signedIn ? t("mobileHome.welcomeBack") : t("mobileHome.title")}
          </h1>
          <p>{t(signedIn ? "mobileHome.returningBody" : "mobileHome.description")}</p>
        </section>

        {error && <p className="mobile-home-error" role="alert">{error}</p>}
        {signedIn ? (
          <div className="mobile-home-actions">
            <button type="button" className="mobile-home-primary" onClick={onPlay}>
              {t("mobileHome.play")}
            </button>
            <div className="mobile-home-account">{account}</div>
          </div>
        ) : (
          <div className="mobile-home-actions">
            <a className="mobile-home-primary" href="https://ahousedividedgame.com/register">
              {t("launcher.createAccount")}
            </a>
            <a className="mobile-home-secondary" href="https://ahousedividedgame.com/login">{t("mobileHome.signIn")}</a>
          </div>
        )}

        <nav className="mobile-home-links" aria-label={t("mobileHome.explore")}>
          <a className="mobile-home-explore" href="https://ahousedividedgame.com/world">
            <span className="mobile-home-explore-copy">
              <strong>{t("mobileHome.explore")} <span aria-hidden="true">↗</span></strong>
              <small>{t(signedIn ? "mobileHome.worldBody" : "mobileHome.guestBody")}</small>
            </span>
            <img className="mobile-home-atlas" src={atlas} width="164" height="164" alt="" />
          </a>
          <a className="mobile-home-row" href="https://wiki.ahousedividedgame.com/">
            <strong>{t("mobileHome.guide")}</strong><span aria-hidden="true">↗</span>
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
