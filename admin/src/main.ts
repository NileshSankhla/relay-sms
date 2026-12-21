import { loadRuntimeConfig, RelayAdminApi } from './api.js';
import {
  deriveDefaultRelayUrl,
  loadSavedPublicConfig,
  mergeRuntimeConfigs,
  parseConfigFromUrlHash,
  savePublicConfig,
  scrubUrlFragment,
} from './instance_store.js';
import { validateHttpsProjectUrl } from './logic.js';
import { AdminSessionStore } from './session.js';
import { STRINGS } from './strings.js';
import { AdminPanelController } from './ui.js';

async function bootstrap(): Promise<void> {
  document.title = STRINGS.app.title;
  const root = document.getElementById('app');
  if (!root) return;

  const store = new AdminSessionStore();
  const api = new RelayAdminApi(() => store.getConfig());
  const controller = new AdminPanelController(root, store, api);

  const hashCfg =
    typeof window !== 'undefined' ? parseConfigFromUrlHash(window.location.hash) : null;
  if (hashCfg) scrubUrlFragment();

  const savedCfg = loadSavedPublicConfig();
  const serverCfg = await loadRuntimeConfig();

  let effective = savedCfg ?? { supabaseUrl: '', publishableKey: '' };
  let preconfigured = Boolean(savedCfg?.supabaseUrl && savedCfg?.publishableKey);

  if (serverCfg?.configured && serverCfg.supabaseUrl && serverCfg.publishableKey) {
    const validUrl = validateHttpsProjectUrl(serverCfg.supabaseUrl);
    if (validUrl && serverCfg.publishableKey.trim()) {
      effective = mergeRuntimeConfigs(effective, {
        supabaseUrl: validUrl,
        publishableKey: serverCfg.publishableKey.trim(),
        relayUrl: deriveDefaultRelayUrl(validUrl),
      });
      preconfigured = true;
    }
  }
  if (hashCfg) {
    effective = mergeRuntimeConfigs(effective, hashCfg);
    if (effective.supabaseUrl && effective.publishableKey) {
      savePublicConfig(effective);
      preconfigured = true;
    }
  }
  if (effective.supabaseUrl || effective.publishableKey || effective.firebase) {
    store.setConfig(effective, preconfigured);
  }

  // Open the 5-Minute Setup Wizard automatically on fresh/unconfigured visits.
  controller.setWizardOpen(!store.hasConfig());
  controller.render();
  if (store.hasConfig()) {
    void controller.refreshHealth(null);
  }

  let lastTouchMs = 0;
  const onActivity = (): void => {
    const now = Date.now();
    if (now - lastTouchMs < 1000) return;
    lastTouchMs = now;
    store.touchActivity();
  };

  for (const eventName of [
    'pointerdown',
    'keydown',
    'mousemove',
    'scroll',
    'touchstart',
    'focus',
  ]) {
    window.addEventListener(eventName, onActivity, { passive: true });
  }

  const intervalId = window.setInterval(() => {
    const stage = store.getStage();
    if (stage === 'signed_out') return;

    const expiry = store.checkExpiration();
    if (expiry === 'idle') {
      void controller.signOutWithMessage(STRINGS.auth.idleTimeoutNotice, 'error');
      return;
    }
    if (expiry === 'token_expired') {
      void controller.signOutWithMessage(STRINGS.auth.tokenExpiredNotice, 'error');
      return;
    }
    controller.updateIdleCountdown();
  }, 1000);

  window.addEventListener('pagehide', () => {
    window.clearInterval(intervalId);
    store.clearSession();
    root.replaceChildren();
  });
}

void bootstrap();
