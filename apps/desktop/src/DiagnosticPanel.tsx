import { useEffect, useMemo, useRef, useState } from "react";
import { useT, type TranslationKey } from "./i18n.js";
import { useDialog } from "./useDialog.js";
import {
  clearDiagnostics,
  diagnosticEntries,
  diagnosticLines,
  diagnosticRuntime,
  formatDiagnosticBundle,
  submitDiagnostics,
  subscribeDiagnostics,
} from "./diagnostics.js";

interface Props {
  mobile?: boolean;
  open: boolean;
  screen: string;
  game: string;
  onClose: () => void;
}

export function DiagnosticPanel(props: Props): JSX.Element | null {
  return props.open ? <DiagnosticDialog {...props} /> : null;
}

function DiagnosticDialog({ mobile = false, screen, game, onClose }: Props): JSX.Element {
  const t = useT();
  const dialogRef = useRef<HTMLElement>(null);
  useDialog(dialogRef, onClose);
  const [revision, setRevision] = useState(0);
  const [statusKey, setStatusKey] = useState<TranslationKey | null>(null);
  const [sending, setSending] = useState(false);
  useEffect(() => subscribeDiagnostics(() => setRevision((value) => value + 1)), []);
  const runtime = useMemo(() => diagnosticRuntime(screen, game), [screen, game, revision]);
  const logs = diagnosticEntries();

  const copy = async () => {
    try {
      await navigator.clipboard.writeText(formatDiagnosticBundle(runtime));
      setStatusKey("diagnostics.copied");
    } catch {
      setStatusKey("diagnostics.copyUnavailable");
    }
  };
  const send = async () => {
    if (sending) return;
    setSending(true);
    setStatusKey(null);
    try {
      await submitDiagnostics("manual", "Manual diagnostics from Settings.", diagnosticLines(), runtime);
      setStatusKey("diagnostics.sent");
    } catch {
      setStatusKey("diagnostics.sendFailed");
    } finally {
      setSending(false);
    }
  };

  return (
    <div className={mobile ? "client-settings-backdrop client-settings-mobile" : "client-settings-backdrop"} role="presentation" onMouseDown={onClose}>
      <section ref={dialogRef} className="client-settings-dialog client-diagnostics-panel" role="dialog" aria-modal="true" aria-labelledby="developer-diagnostics-title" onMouseDown={(event) => event.stopPropagation()}>
        <header>
          <div>{!mobile && <span className="client-settings-kicker">AHDClient</span>}<h2 id="developer-diagnostics-title">{t("diagnostics.title")}</h2></div>
          <button className="client-settings-close" type="button" aria-label={t("diagnostics.close")} onClick={onClose}>×</button>
        </header>
        <p className="client-diagnostics-privacy">{t("diagnostics.privacy")}</p>
        <dl className="client-runtime-grid">
          <div><dt>{t("diagnostics.version")}</dt><dd>{runtime.clientVersion}</dd></div>
          <div><dt>{t("diagnostics.platform")}</dt><dd>{runtime.platform}</dd></div>
          <div><dt>{t("diagnostics.screen")}</dt><dd>{runtime.screen}</dd></div>
          <div><dt>{t("diagnostics.game")}</dt><dd>{runtime.game}</dd></div>
          <div><dt>{t("diagnostics.network")}</dt><dd>{runtime.online ? t("diagnostics.networkOnline") : t("diagnostics.networkOffline")}</dd></div>
          <div><dt>{t("diagnostics.viewport")}</dt><dd>{runtime.viewport}</dd></div>
          <div className="wide"><dt>{t("diagnostics.language")}</dt><dd>{runtime.language}</dd></div>
          <div className="wide"><dt>{t("diagnostics.userAgent")}</dt><dd>{runtime.userAgent}</dd></div>
        </dl>
        <div className="client-console-heading"><strong>{t("diagnostics.consoleHeading")}</strong><small>{t("diagnostics.consoleCount", { count: logs.length })}</small></div>
        <pre className="client-console-output" aria-label={t("diagnostics.consoleHeading")}>{logs.length ? logs.map((entry) => `${entry.at.slice(11, 23)} ${entry.level.toUpperCase().padEnd(6)} ${entry.message}`).join("\n") : t("diagnostics.consoleEmpty")}</pre>
        {statusKey && <p className="client-diagnostics-status" role="status">{t(statusKey)}</p>}
        <footer className="client-diagnostics-actions">
          <button className="secondary" type="button" onClick={() => { clearDiagnostics(); setStatusKey("diagnostics.cleared"); }}>{t("diagnostics.clear")}</button>
          <span />
          <button className="secondary" type="button" onClick={() => void copy()}>{t("diagnostics.copy")}</button>
          <button type="button" disabled={sending} onClick={() => void send()}>{sending ? t("diagnostics.sending") : t("diagnostics.send")}</button>
        </footer>
      </section>
    </div>
  );
}
