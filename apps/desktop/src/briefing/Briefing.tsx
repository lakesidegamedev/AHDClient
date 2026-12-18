import { useCallback, useEffect, useRef, useState } from "react";
import { useT } from "../i18n.js";
import { briefing, changeDelta, changeValue, freshness, money, nextSection, nextTurn, number, percent, readSection, saveSection, SECTIONS, SECTION_LABELS } from "./briefingApi.js";
import type { Section, Snapshot } from "./briefingApi.js";
import "./briefing.css";

function Stats({ items }: { items: [string, string][] }): JSX.Element {
  return <dl className="briefing-stats">{items.map(([label, value]) =>
    <div key={label}><dt>{label}</dt><dd>{value}</dd></div>,
  )}</dl>;
}

function Identity({ image, title, context, row = false }: {
  image?: string | null | undefined; title: string; context: string;
  /** Inside a button: phrasing elements only, no heading. */
  row?: boolean;
}): JSX.Element {
  const initials = title.split(/\s+/).slice(0, 2).map((word) => word[0]).join("").toUpperCase() || "A";
  const picture = image ? <img src={image} alt="" referrerPolicy="no-referrer" /> : <span aria-hidden="true">{initials}</span>;
  if (row) return <span className="briefing-identity">{picture}<span><b>{title}</b><small>{context}</small></span></span>;
  return <div className="briefing-identity">
    {picture}
    <div><h2>{title}</h2><p>{context}</p></div>
  </div>;
}

function Sparkline({ values, label }: { values: number[]; label: string }): JSX.Element | null {
  const clean = values.filter(Number.isFinite).slice(-12);
  if (clean.length < 2) return null;
  const low = Math.min(...clean), high = Math.max(...clean), spread = Math.max(high - low, 0.0001);
  const points = clean.map((value, index) => `${(index / (clean.length - 1)) * 100},${36 - ((value - low) / spread) * 32}`).join(" ");
  return <figure className="briefing-chart"><svg viewBox="0 0 100 40" role="img" aria-label={label} preserveAspectRatio="none">
    <polyline points={points} fill="none" vectorEffect="non-scaling-stroke" />
  </svg></figure>;
}

export function Briefing({ floating = false, mobile = false, onBack, onGetStarted }: {
  floating?: boolean; mobile?: boolean; onBack?: () => void; onGetStarted?: () => void;
}): JSX.Element {
  const t = useT();
  const [section, setSection] = useState(readSection);
  const [snapshot, setSnapshot] = useState<Snapshot | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [opening, setOpening] = useState(false);
  const [pinned, setPinned] = useState(true);
  const [pinning, setPinning] = useState(false);
  const [now, setNow] = useState(Date.now);
  const alive = useRef(false);
  const inFlight = useRef(false);
  const touch = useRef<{ x: number; y: number } | null>(null);
  const tabs = useRef<Partial<Record<Section, HTMLButtonElement | null>>>({});

  const refresh = useCallback(async () => {
    if (inFlight.current) return;
    inFlight.current = true;
    setBusy(true);
    try {
      const next = await briefing.read();
      if (alive.current) { setSnapshot(next); setError(null); setNow(Date.now()); }
    } catch (failure) {
      if (alive.current) {
        if (String(failure) === "session-changed") setSnapshot(null);
        setError("Cannot refresh. Check your connection and try again.");
      }
    } finally {
      inFlight.current = false;
      if (alive.current) setBusy(false);
    }
  }, []);
  useEffect(() => {
    alive.current = true;
    void refresh();
    const resume = () => { if (!document.hidden) void refresh(); };
    const timer = setInterval(resume, 60_000);
    const clock = setInterval(() => { if (!document.hidden) setNow(Date.now()); }, 15_000);
    window.addEventListener("focus", resume);
    window.addEventListener("online", resume);
    document.addEventListener("visibilitychange", resume);
    return () => {
      alive.current = false;
      clearInterval(timer); clearInterval(clock);
      window.removeEventListener("focus", resume);
      window.removeEventListener("online", resume);
      document.removeEventListener("visibilitychange", resume);
    };
  }, [refresh]);

  const select = (next: Section, focus = false) => {
    setSection(next); saveSection(next);
    if (focus) tabs.current[next]?.focus();
  };
  const expired = snapshot != null && now - snapshot.updatedAt > 24 * 60 * 60_000;
  const ready = snapshot?.status === "ready" && !expired;
  const profile = ready ? snapshot.profile : null;
  const election = ready ? snapshot.election : null;
  const corp = ready ? snapshot.corporation : null;
  const stale = ready && (Boolean(error) || now - snapshot.updatedAt >= 120_000);
  const open = async () => {
    setOpening(true);
    try { await briefing.open(section); } catch { setError("Could not open the game page. Try again."); }
    finally { if (alive.current) setOpening(false); }
  };
  const openPage = (path: string) => {
    void briefing.openPage(path).catch(() => setError("Could not open the game page. Try again."));
  };
  const clock = ready ? nextTurn(snapshot.turn, now) : null;
  const inbox = ready ? snapshot.inbox : null;
  const pending = mobile && busy ? <div className="briefing-loading" role="status">
    <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" aria-hidden="true">
      <circle cx="12" cy="12" r="9" />
      <ellipse cx="12" cy="12" rx="4" ry="9" />
      <path d="M3 12h18" />
      <circle className="briefing-load-orbit" cx="12" cy="3" r="2" fill="currentColor" stroke="none" />
    </svg>
    <span>{t("briefing.loading")}</span>
  </div> : <p>{busy ? "Loading your briefing…" : "Your briefing is unavailable. Tap Refresh to try again."}</p>;

  if (mobile && onGetStarted && snapshot?.status === "signed-out") {
    return <main className="briefing briefing-page briefing-mobile">
      <header className="briefing-header"><h1>Briefing</h1></header>
      <section className="briefing-card briefing-intro">
        <h2>{t("briefing.welcomeTitle")}</h2>
        <p>{t("briefing.welcomeBody")}</p>
        <button className="briefing-open" onClick={onGetStarted}>{t("launcher.getStarted")}</button>
      </section>
    </main>;
  }

  return <main className={`briefing ${floating ? "briefing-floating" : "briefing-page"}${mobile ? " briefing-mobile" : ""}`}>
    <header className="briefing-header">
      <div><span className="briefing-eyebrow">A House Divided · Multiplayer</span><h1>Briefing</h1></div>
      {onBack && <button onClick={onBack}>Back</button>}
      {floating && <button aria-pressed={pinned} disabled={pinning} onClick={() => {
        setPinning(true);
        void briefing.pin(!pinned).then(() => setPinned(!pinned))
          .catch(() => setError("Could not change the window pin."))
          .finally(() => setPinning(false));
      }}>{pinned ? "Pinned" : "Pin on top"}</button>}
      {!floating && !mobile && <button onClick={() => void briefing.popOut().catch(() => setError("Could not open picture-in-picture."))}>Picture-in-picture</button>}
    </header>
    {ready && (snapshot.turn || inbox) && <div className="briefing-status">
      {snapshot.turn && <p>
        <strong>Turn {Math.round(snapshot.turn.current)}</strong>
        {snapshot.turn.date && <span>{snapshot.turn.date}</span>}
        {clock && <span>{clock}</span>}
      </p>}
      {inbox && <button onClick={() => void briefing.open("inbox").catch(() => setError("Could not open the game page. Try again."))}>
        {inbox.unread || inbox.mail
          ? `Inbox: ${[inbox.unread ? `${inbox.unread} unread` : "", inbox.mail ? `${inbox.mail} mail` : ""].filter(Boolean).join(", ")}`
          : "Inbox: all read"}
      </button>}
    </div>}
    <div className="briefing-tabs" role="tablist" aria-label="Briefing cards" onKeyDown={(event) => {
      const next = event.key === "ArrowRight" ? nextSection(section, 1)
        : event.key === "ArrowLeft" ? nextSection(section, -1)
          : event.key === "Home" ? "profile" : event.key === "End" ? "turns" : null;
      if (next) { event.preventDefault(); select(next, true); }
    }}>
      {SECTIONS.map((s) => <button key={s} ref={(el) => { tabs.current[s] = el; }}
        id={`briefing-tab-${s}`} role="tab" aria-selected={section === s}
        aria-controls="briefing-card" tabIndex={section === s ? 0 : -1}
        onClick={() => select(s)}>{SECTION_LABELS[s]}</button>)}
    </div>
    <section className="briefing-card" id="briefing-card" role="tabpanel"
      aria-labelledby={`briefing-tab-${section}`} tabIndex={0}
      onTouchStart={(event) => {
        const point = event.touches.length === 1 ? event.touches[0] : null;
        touch.current = point ? { x: point.clientX, y: point.clientY } : null;
      }}
      onTouchCancel={() => { touch.current = null; }}
      onTouchEnd={(event) => {
        const start = touch.current; touch.current = null;
        const point = event.changedTouches[0];
        if (!start || !point) return;
        const dx = point.clientX - start.x, dy = point.clientY - start.y;
        if (Math.abs(dx) > 55 && Math.abs(dx) > Math.abs(dy) * 1.5) select(nextSection(section, dx < 0 ? 1 : -1));
      }}>
      {!snapshot ? pending
        : snapshot.status === "signed-out" ? <div><h2>Sign in to see your stats</h2><p>Open your profile and sign in with your game account.</p></div>
          : snapshot.status === "no-character" ? <div><h2>No active character</h2><p>Open your profile to choose or create a character.</p></div>
            : expired ? <p>Your saved briefing has expired. Refresh to see current stats.</p>
              : section === "profile" && profile ? <>
                <Identity image={profile.avatarUrl} title={profile.name} context="Player profile" />
                <Stats items={[
                  ...(profile.isImperial ? [] : [
                    ["Actions", `${number(profile.actions, 0)}${profile.actionCap == null ? "" : ` / ${number(profile.actionCap, 0)}`}`],
                    ["Campaign funds", money(profile.funds, profile.homeCurrency)],
                  ] as [string, string][]),
                  ["Personal cash", money(profile.personalHomeLiquid, profile.homeCurrency)],
                  ...(profile.isImperial ? [] : [
                    ["State influence", percent(profile.politicalInfluence)],
                    ...(profile.nationalInfluence == null ? [] : [["National influence", number(profile.nationalInfluence)]] as [string, string][]),
                    ["Favorability", percent(profile.favorability)],
                  ] as [string, string][]),
                ]} />
              </> : section === "election" ? <>
                {election ? <><Identity title={election.electionYear ? `${election.electionYear} election` : "Your election"}
                  context={[election.electionType, election.state, election.countryId, election.status].filter(Boolean).join(" · ") || "Live race"} /><Stats items={[
                  ["Vote share", percent(election.myVotePct)],
                  ["Margin", percent(election.marginPct, true, " pp")],
                  ...(election.isMultiSeat ? [["Projected seats", `${number(election.seatsProjected, 0)} / ${number(election.totalSeats, 0)}`]] as [string, string][] : []),
                ]} /><Sparkline values={(election.history ?? []).map((point) => point.pct)} label="Vote share over recent turns" /></> : <><h2>Your election</h2><p>No election tally is available for your character yet.</p></>}
              </> : section === "corporation" ? <>
                {corp ? <><Identity image={corp.logoUrl} title={corp.name} context={corp.tickerSymbol ? `$${corp.tickerSymbol}` : "Corporation"} /><Stats items={[
                  ["Share price", money(corp.sharePrice, corp.liquidCurrencyCode)],
                  ["Price change", percent(corp.priceChange1h, true)],
                  ...(corp.marketCap == null ? [] : [["Market cap", money(corp.marketCap, corp.liquidCurrencyCode)]] as [string, string][]),
                  ["Liquid capital", money(corp.liquidCapital, corp.liquidCurrencyCode)],
                  ["Marketing", number(corp.marketingStrength)],
                ]} /><Sparkline values={(() => {
                  const prices = (corp.history ?? []).map((point) => point.sharePrice).filter((v): v is number => typeof v === "number" && Number.isFinite(v));
                  return prices.length >= 2 ? prices : (corp.history ?? []).map((point) => point.liquidCapital).filter((v): v is number => typeof v === "number" && Number.isFinite(v));
                })()} label="Corporation trend over recent turns" /></> : <><h2>Your corporation</h2><p>Your active character does not lead a corporation.</p></>}
              </> : section === "stocks" ? <>
                <h2>Market watch</h2>
                {snapshot.marketWatch?.length ? <ul className="briefing-watchlist">{snapshot.marketWatch.map((item) =>
                  <li key={item.sequentialId}><button onClick={() => openPage(`/corporation/${item.sequentialId}`)}>
                    <Identity row image={item.logoUrl} title={item.tickerSymbol ? `$${item.tickerSymbol}` : item.name} context={item.name} />
                    <strong>{money(item.sharePrice, item.liquidCurrencyCode)}</strong><span>{number(item.ownedShares, 0)} shares</span>
                  </button></li>
                )}</ul> : <p>Buy shares to populate your private market watch.</p>}
              </> : section === "turns" ? <>
                <h2>Latest turn</h2>
                {snapshot.turnBriefing?.length ? <ul className="briefing-events">{snapshot.turnBriefing.map((item) => {
                  const currency = item.category === "election" ? null : corp?.liquidCurrencyCode ?? null;
                  return <li key={`${item.category}-${item.label}`}><button onClick={() => openPage(item.href)}>
                    <span>{item.category}</span><strong>{item.label}</strong>
                    <em className={item.delta >= 0 ? "briefing-gain" : "briefing-loss"}>{changeDelta(item, currency)}</em>
                    <small>Now {changeValue(item, currency)}</small>
                  </button></li>;
                })}</ul> : <p>No material player changes were recorded in the latest turn.</p>}
              </> : null}
    </section>
    <div className="briefing-pagination" aria-label="Change card">
      <button aria-label="Previous card" onClick={() => select(nextSection(section, -1))}>‹</button>
      <span>{SECTIONS.indexOf(section) + 1} / {SECTIONS.length} · Swipe to change</span>
      <button aria-label="Next card" onClick={() => select(nextSection(section, 1))}>›</button>
    </div>
    {error && <p className="briefing-error" role="status">{error}</p>}
    <footer className="briefing-footer">
      <p className={stale ? "briefing-stale" : ""}>
        {ready ? <>{stale ? "Saved data · " : ""}<time dateTime={new Date(snapshot.updatedAt).toISOString()}>{freshness(snapshot.updatedAt, now)}</time></> : "Multiplayer stats"}
      </p>
      <div><button disabled={busy} onClick={() => void refresh()}>{busy ? "Refreshing…" : "Refresh"}</button>
        <button className="briefing-open" disabled={opening} onClick={() => void open()}>{opening ? "Opening…" : `Open ${SECTION_LABELS[section].toLowerCase()}`}</button></div>
    </footer>
    {mobile && <p className="briefing-widget-help">Add A House Divided widgets from your Home Screen widget picker, including small lock screen widgets on iPhone. Widgets refresh when your device allows; the update time shows how recent the stats are.</p>}
  </main>;
}
