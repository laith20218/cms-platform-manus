import { StrictMode } from 'react';
import { createRoot } from 'react-dom/client';
import { App } from './app/App';
import './styles/globals.css';
// W16.4 — apply the stored font-size preference BEFORE first paint (the
// rem-based UI scales off <html>); the server value reconciles after login
// via useFontSizeSync in AppShell.
import { applyFontSizeStep, readStoredFontSizeStep } from './features/settings/font-size';
// SECURE BRIDGE (2026-12) — the boot gate. The new APK's WebMessageListener
// channel is asynchronous, so the identity (shell.info) and the remembered
// session (unsealed durable tokens) must cross ONCE before first render;
// afterwards every consumer reads the warmed caches synchronously. In a plain
// browser, an old production shell, or a WebView provider without
// WebMessageListener support, both warm-ups resolve immediately — nothing
// changes for those environments. The gate is bounded so a wedged bridge can
// never hold the login form hostage; on timeout the app proceeds honestly
// degraded (browser installation id, no remembered session).
import { warmNativeBridge } from '@/utils/native-secure-bridge';
import { restoreDurableSessionAsync } from '@/services/session-store';

/** Upper bound for the whole bridge gate (one shell.info round-trip plus the
 *  durable unseal): comfortably above a healthy in-app round-trip, far below
 *  anything a student would notice as a hang. */
const NATIVE_BRIDGE_BOOT_BUDGET_MS = 4_000;

async function boot(): Promise<void> {
  applyFontSizeStep(readStoredFontSizeStep());

  const gate = Promise.all([warmNativeBridge(), restoreDurableSessionAsync()]);
  const bounded = new Promise<void>(resolve => {
    void gate.finally(() => resolve());
    setTimeout(resolve, NATIVE_BRIDGE_BOOT_BUDGET_MS);
  });
  await bounded;
}

void boot().finally(() => {
  createRoot(document.getElementById('root')!).render(
    <StrictMode>
      <App />
    </StrictMode>
  );
});
