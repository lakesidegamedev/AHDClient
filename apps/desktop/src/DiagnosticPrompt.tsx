import { useRef } from "react";
import { useT } from "./i18n.js";
import { useDialog } from "./useDialog.js";
import type { DiagnosticReason } from "./diagnostics";

interface Props {
  incident: { reason: DiagnosticReason; message: string } | null;
  sending: boolean;
  onDismiss: () => void;
  onSend: () => void;
}

export function DiagnosticPrompt(props: Props): JSX.Element | null {
  return props.incident ? <PromptDialog {...props} incident={props.incident} /> : null;
}

function PromptDialog({ incident, sending, onDismiss, onSend }: Props & { incident: NonNullable<Props["incident"]> }): JSX.Element {
  const t = useT();
  const dialogRef = useRef<HTMLElement>(null);
  useDialog(dialogRef, () => { if (!sending) onDismiss(); });
  return <div className="client-settings-backdrop" role="presentation">
    <section ref={dialogRef} className="client-diagnostic-dialog" role="dialog" aria-modal="true" aria-labelledby="diagnostic-title">
      <span className="client-settings-kicker">{t("diagnostics.promptKicker")}</span>
      <h2 id="diagnostic-title">{t("diagnostics.promptTitle")}</h2>
      <p>{incident.message}</p>
      <small>{t("diagnostics.promptDetail")}</small>
      <div><button className="secondary" type="button" disabled={sending} onClick={onDismiss}>{t("diagnostics.promptNotNow")}</button><button type="button" disabled={sending} onClick={onSend}>{sending ? t("diagnostics.sending") : t("diagnostics.promptSend")}</button></div>
    </section>
  </div>;
}
