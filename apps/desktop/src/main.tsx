import React, { Suspense, lazy } from "react";
import { createRoot } from "react-dom/client";
import { App } from "./App.js";
import { installDiagnosticCapture } from "./diagnostics.js";
import "./app.css";

const Briefing = lazy(() => import("./briefing/Briefing.js").then((m) => ({ default: m.Briefing })));
const AskApp = lazy(() => import("./ask/AskApp.js").then((m) => ({ default: m.AskApp })));

installDiagnosticCapture();
const container = document.getElementById("root");
if (!container) throw new Error("Missing #root");
const view = new URLSearchParams(location.search).get("view");
if (view === "ask") {
  void import("./ask/appearance.js").then((m) => m.followAskAppearance());
}
createRoot(container).render(
  <React.StrictMode>
    <Suspense fallback={null}>
      {view === "briefing" ? <Briefing floating /> : view === "ask" ? <AskApp /> : <App />}
    </Suspense>
  </React.StrictMode>,
);
