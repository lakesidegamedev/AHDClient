import type { ReactNode } from "react";
import logo from "../assets/ahd-logo-80.webp";
import atlas from "../assets/mobile-atlas.svg";
import { useT } from "../i18n.js";
import "./mobile-home.css";

type Props = {
  signedIn: boolean;
  onSettings: () => void;
  account: ReactNode;
  briefing: ReactNode;
  ask: ReactNode;
  error: string | null;
  onPlay: () => void;
  onSupport?: (() => void) | undefined;
  onSandbox?: (() => void) | undefined;
};

export function MobileHome({ signedIn, onSettings, account, briefing, ask, error, onPlay, onSupport, onSandbox }: Props): JSX.Element {
  const t = useT();
  const nativeTabs = (window as { __ahdclientNativeTabs?: boolean }).__ahdclientNativeTabs;
  return (
    <main className="mobile-home">
      <header className="mobile-home-header">
        <img src={logo} width="48" height="48" alt="" />
        <button type="button" className="mobile-home-settings" aria-label={t("settings.title")} onClick={onSettings}>
          <svg width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor"
            strokeWidth="1.6" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
            <path d="M10 3h4l.6 2.5a7 7 0 0 1 1.6.9l2.5-.7 2 3.5-1.9 1.8v2l1.9 1.8-2 3.5-2.5-.7a7 7 0 0 1-1.6.9L14 21h-4l-.6-2.5a7 7 0 0 1-1.6-.9l-2.5.7-2-3.5 1.9-1.8v-2L3.3 9.2l2-3.5 2.5.7a7 7 0 0 1 1.6-.9z" />
            <circle cx="12" cy="12" r="2.7" />
          </svg>
        </button>
      </header>

      <div className="mobile-home-content">
        <div className="mobile-home-stage">
          <img className="mobile-home-atlas" src={atlas} width="360" height="360" alt="" />
          <h1>A House <span>Divided</span></h1>
        </div>

        {error && <p className="mobile-home-error" role="alert">{error}</p>}
        <nav className="mobile-home-actions" aria-label={t("mobileHome.menu")}>
          {signedIn ? (
            <button type="button" className="mobile-home-primary" onClick={onPlay}>
              {t("mobileHome.continue")}
            </button>
          ) : (
            <a className="mobile-home-primary" href="https://ahousedividedgame.com/register">
              {t("mobileHome.start")}
            </a>
          )}
          {!signedIn && (
            <a className="mobile-home-secondary" href="https://ahousedividedgame.com/login">{t("mobileHome.signIn")}</a>
          )}
          <a className="mobile-home-secondary" href="https://ahousedividedgame.com/world">{t("mobileHome.explore")}</a>
          {onSandbox && <button className="mobile-home-secondary" type="button" onClick={onSandbox}>
            {t("launcher.enterSandbox")}
          </button>}
          {onSupport && <button className="mobile-home-support" type="button" onClick={onSupport}>
            {t("mobileHome.support")}
          </button>}
        </nav>

        {signedIn && <div className="mobile-home-account">{account}</div>}
        {!nativeTabs && <div className="mobile-home-shortcuts">{briefing}{ask}</div>}
      </div>
    </main>
  );
}
