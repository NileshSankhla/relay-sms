import { ApiError, RelayAdminApi } from './api.js';
import {
  clearSavedPublicConfig,
  parseGoogleServicesJson,
  savePublicConfig,
} from './instance_store.js';
import {
  buildSetupWizardCommand,
  buildSupabaseDashboardLinks,
  classifyDeviceLifecycle,
  classifyRoute,
  DEFAULT_INVITE_TTL_MINUTES,
  deriveDefaultRelayUrl,
  formatCountdownMs,
  formatHexGroups,
  formatInviteRoleBadge,
  formatInviteTtl,
  formatTimestamp,
  getActiveRoutesForReceiver,
  INVITE_TTL_PRESETS,
  isValidTotpCode,
  resolveInitialRelayOverride,
  resolveWizardDiagnosticsDraft,
  shortHex,
  syncRelayOverrideOnUrlChange,
  validateHttpsProjectUrl,
  validateInviteInput,
  validatePublishableKeyInput,
} from './logic.js';
import { encodeQrCode, qrSvgPath } from './qr.js';
import { AdminSessionStore } from './session.js';
import { buildSetupBundle } from './setup_payload.js';
import { STRINGS } from './strings.js';
import type {
  DeviceLifecycleKind,
  DeviceRole,
  DiagnosticStatus,
  FirebasePublicConfig,
  HealthState,
  Installation,
  IntegrationDiagnosticReport,
  InviteRoleChoice,
  RouteStatusKind,
  RuntimeConfig,
  WizardDraftConfig,
} from './types.js';

const SVG_NS = 'http://www.w3.org/2000/svg';

type StatusTone = 'info' | 'ok' | 'error';
type BadgeTone = 'neutral' | 'ok' | 'warn' | 'bad';
type IconKind = 'shield' | 'check' | 'warn' | 'fail' | 'clock' | 'upload' | 'external' | 'link';

function el<K extends keyof HTMLElementTagNameMap>(
  tag: K,
  className?: string,
  text?: string,
): HTMLElementTagNameMap[K] {
  const node = document.createElement(tag);
  if (className) node.className = className;
  if (text !== undefined) node.textContent = text;
  return node;
}

function makeBadge(text: string, tone: BadgeTone): HTMLSpanElement {
  return el('span', `badge badge-${tone}`, text);
}

function makeSvgIcon(kind: IconKind, className = 'icon-svg'): SVGSVGElement {
  const svg = document.createElementNS(SVG_NS, 'svg');
  svg.setAttribute('viewBox', '0 0 16 16');
  svg.setAttribute('class', className);
  svg.setAttribute('aria-hidden', 'true');
  svg.setAttribute('fill', 'none');
  svg.setAttribute('stroke', 'currentColor');
  svg.setAttribute('stroke-width', '1.65');
  svg.setAttribute('stroke-linecap', 'round');
  svg.setAttribute('stroke-linejoin', 'round');

  const addPath = (d: string): void => {
    const p = document.createElementNS(SVG_NS, 'path');
    p.setAttribute('d', d);
    svg.append(p);
  };
  const addCircle = (cx: number, cy: number, r: number): void => {
    const c = document.createElementNS(SVG_NS, 'circle');
    c.setAttribute('cx', String(cx));
    c.setAttribute('cy', String(cy));
    c.setAttribute('r', String(r));
    svg.append(c);
  };

  switch (kind) {
    case 'shield':
      addPath('M8 1.75L13 3.75V7.6C13 10.75 10.9 13.3 8 14.25C5.1 13.3 3 10.75 3 7.6V3.75L8 1.75Z');
      break;
    case 'check':
      addCircle(8, 8, 6.25);
      addPath('M5.3 8.2L7.1 10L10.8 6.1');
      break;
    case 'warn':
      addPath('M8 2.25L14 13.25H2L8 2.25Z');
      addPath('M8 6.25V9.25');
      addPath('M8 11.4H8.01');
      break;
    case 'fail':
      addCircle(8, 8, 6.25);
      addPath('M5.75 5.75L10.25 10.25');
      addPath('M10.25 5.75L5.75 10.25');
      break;
    case 'clock':
      addCircle(8, 8, 6.25);
      addPath('M8 4.5V8L10.5 9.5');
      break;
    case 'upload':
      addPath('M8 10.5V2.75');
      addPath('M4.75 5.75L8 2.5L11.25 5.75');
      addPath('M2.5 11.25V13.25H13.5V11.25');
      break;
    case 'external':
      addPath('M6.5 3.25H3.25V12.75H12.75V9.5');
      addPath('M9.25 2.75H13.25V6.75');
      addPath('M7.25 8.75L13.25 2.75');
      break;
    case 'link':
      addPath('M6.5 9.5L9.5 6.5');
      addPath('M5.5 7.2L4.1 8.6C3.1 9.6 3.1 11.2 4.1 12.2C5.1 13.2 6.7 13.2 7.7 12.2L9.1 10.8');
      addPath('M10.5 8.8L11.9 7.4C12.9 6.4 12.9 4.8 11.9 3.8C10.9 2.8 9.3 2.8 8.3 3.8L6.9 5.2');
      break;
  }
  return svg;
}

function makeExternalAnchor(
  href: string,
  label: string,
  className = 'shortcut-link',
): HTMLAnchorElement {
  const a = el('a', className);
  a.href = href;
  a.target = '_blank';
  a.rel = 'noopener noreferrer';
  a.append(el('span', undefined, label), makeSvgIcon('external', 'icon-svg icon-sm'));
  return a;
}

function randomFriendlySuffix(): string {
  const bytes = new Uint8Array(4);
  crypto.getRandomValues(bytes);
  return Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('');
}

function getBrowserOrigin(): string | null {
  try {
    if (typeof window === 'undefined') return null;
    return validateHttpsProjectUrl(window.location.origin);
  } catch {
    return null;
  }
}

export class AdminPanelController {
  private readonly root: HTMLElement;
  private readonly store: AdminSessionStore;
  private readonly api: RelayAdminApi;

  private busy = false;
  private wizardOpen = false;
  private diagnosticsRunning = false;
  private wizardDraft: WizardDraftConfig | null = null;
  private wizardRelayDetailsOpen = false;
  private wizardLegacyDetailsOpen = false;
  private statusMessage = '';
  private statusTone: StatusTone = 'info';

  private healthEl!: HTMLDivElement;
  private wizardNavBtn!: HTMLButtonElement;
  private primaryNavBtn!: HTMLButtonElement;
  private statusBannerEl!: HTMLDivElement;
  private sessionMetaEl!: HTMLDivElement;
  private idleTimerEl!: HTMLSpanElement;
  private refreshHeaderBtn!: HTMLButtonElement;
  private signOutBtn!: HTMLButtonElement;
  private mainContainerEl!: HTMLElement;

  constructor(root: HTMLElement, store: AdminSessionStore, api: RelayAdminApi) {
    this.root = root;
    this.store = store;
    this.api = api;
    this.buildShell();
  }

  setWizardOpen(open: boolean): void {
    this.wizardOpen = open;
  }

  isWizardOpen(): boolean {
    return this.wizardOpen;
  }

  private buildShell(): void {
    const shell = el('div', 'shell');

    const header = el('header', 'top-header');
    const brand = el('div', 'brand');
    const titleRow = el('div', 'brand-title-row');
    titleRow.append(makeSvgIcon('shield', 'brand-mark'), el('h1', 'app-title', STRINGS.app.title));
    brand.append(titleRow, el('p', 'app-subtitle', STRINGS.app.subtitle));

    const headerControls = el('div', 'header-controls');
    const navRow = el('div', 'header-nav-row');

    this.primaryNavBtn = el('button', 'btn btn-nav', STRINGS.app.signInNavButton);
    this.primaryNavBtn.type = 'button';
    this.primaryNavBtn.addEventListener('click', () => {
      this.wizardOpen = false;
      this.render();
    });

    this.wizardNavBtn = el('button', 'btn btn-nav', STRINGS.app.setupWizardButton);
    this.wizardNavBtn.type = 'button';
    this.wizardNavBtn.addEventListener('click', () => {
      this.wizardOpen = true;
      this.render();
    });

    this.healthEl = el('div', 'health-pill', STRINGS.health.checking);
    navRow.append(this.primaryNavBtn, this.wizardNavBtn, this.healthEl);

    this.sessionMetaEl = el('div', 'session-meta');
    this.idleTimerEl = el('span', 'idle-badge');
    this.refreshHeaderBtn = el('button', 'btn btn-secondary btn-sm', STRINGS.app.refreshAll);
    this.refreshHeaderBtn.type = 'button';
    this.refreshHeaderBtn.addEventListener('click', () => {
      void this.runAction(async () => {
        await this.refreshDashboard();
      });
    });

    this.signOutBtn = el('button', 'btn btn-danger-outline btn-sm', STRINGS.app.signOut);
    this.signOutBtn.type = 'button';
    this.signOutBtn.addEventListener('click', () => {
      void this.signOutWithMessage(STRINGS.auth.signedOutNotice, 'info');
    });

    this.sessionMetaEl.append(this.idleTimerEl, this.refreshHeaderBtn, this.signOutBtn);
    headerControls.append(navRow, this.sessionMetaEl);
    header.append(brand, headerControls);

    this.statusBannerEl = el('div', 'status-banner');
    this.statusBannerEl.setAttribute('role', 'status');
    this.statusBannerEl.setAttribute('aria-live', 'polite');
    this.statusBannerEl.hidden = true;

    this.mainContainerEl = el('main', 'main-content');

    shell.append(header, this.statusBannerEl, this.mainContainerEl);
    this.root.replaceChildren(shell);
  }

  setStatus(message: string, tone: StatusTone = 'info'): void {
    this.statusMessage = message;
    this.statusTone = tone;
    this.renderStatusBanner();
  }

  clearStatus(): void {
    this.statusMessage = '';
    this.renderStatusBanner();
  }

  private renderStatusBanner(): void {
    if (!this.statusMessage) {
      this.statusBannerEl.hidden = true;
      this.statusBannerEl.textContent = '';
      return;
    }
    this.statusBannerEl.hidden = false;
    this.statusBannerEl.className = `status-banner status-${this.statusTone}`;
    this.statusBannerEl.textContent = this.statusMessage;
  }

  private renderHealth(health: HealthState): void {
    if (!health.checked) {
      this.healthEl.className = 'health-pill';
      this.healthEl.textContent = STRINGS.health.checking;
      return;
    }
    if (health.publicHealthOk && health.adminApiOk !== false) {
      this.healthEl.className = 'health-pill health-ok';
      this.healthEl.textContent =
        health.adminApiOk === true ? STRINGS.health.healthyBoth : STRINGS.health.healthyPublicOnly;
      return;
    }
    if (health.publicHealthCorsBlocked && health.adminApiOk === true) {
      this.healthEl.className = 'health-pill health-ok';
      this.healthEl.textContent = STRINGS.health.healthyViaAdminCorsBlocked;
      return;
    }
    this.healthEl.className = 'health-pill health-bad';
    this.healthEl.textContent = health.detail
      ? `${STRINGS.health.errorPrefix} ${health.detail}`
      : STRINGS.health.unhealthyAdminFail;
  }

  private updateHeaderNav(stage: string): void {
    const inMfaStep = stage === 'mfa_verify' || stage === 'mfa_enroll';
    this.primaryNavBtn.hidden = inMfaStep;
    this.wizardNavBtn.hidden = inMfaStep;

    this.primaryNavBtn.textContent =
      stage === 'authenticated' ? STRINGS.app.controlPlaneButton : STRINGS.app.signInNavButton;
    this.primaryNavBtn.className = this.wizardOpen ? 'btn btn-nav' : 'btn btn-nav btn-nav-active';
    this.primaryNavBtn.setAttribute('aria-pressed', this.wizardOpen ? 'false' : 'true');

    this.wizardNavBtn.className = this.wizardOpen ? 'btn btn-nav btn-nav-active' : 'btn btn-nav';
    this.wizardNavBtn.setAttribute('aria-pressed', this.wizardOpen ? 'true' : 'false');
  }

  updateIdleCountdown(): void {
    const stage = this.store.getStage();
    if (stage === 'signed_out') {
      this.sessionMetaEl.hidden = true;
      return;
    }
    this.sessionMetaEl.hidden = false;
    const claims = this.store.getClaims();
    const who = claims?.email ?? claims?.sub ?? '';
    const remaining = formatCountdownMs(this.store.getRemainingIdleMs());
    this.idleTimerEl.textContent = `${STRINGS.app.sessionAdminLabel}: ${who} · ${STRINGS.app.sessionIdleLabel} ${remaining}`;
    this.refreshHeaderBtn.hidden = stage !== 'authenticated';
  }

  async refreshHealth(adminApiOk: boolean | null): Promise<void> {
    const health = await this.api.probeHealth(adminApiOk);
    this.store.setHealth(health);
    this.renderHealth(health);
  }

  async runIntegrationCheck(overrideConfig?: RuntimeConfig): Promise<void> {
    if (this.diagnosticsRunning) return;
    this.diagnosticsRunning = true;
    this.render();
    try {
      const aal2Token =
        this.store.getStage() === 'authenticated' ? this.store.getAccessToken() : null;
      const targetApi = overrideConfig ? new RelayAdminApi(() => overrideConfig) : this.api;
      const report = await targetApi.checkIntegrationStatus(aal2Token);
      this.store.setDiagnostics(report);
      const health = await targetApi.probeHealth(report.adminVerified);
      this.store.setHealth(health);
      this.renderHealth(health);
    } finally {
      this.diagnosticsRunning = false;
      this.render();
    }
  }

  async signOutWithMessage(message: string, tone: StatusTone): Promise<void> {
    const token = this.store.getAccessToken();
    this.store.clearSession();
    this.wizardDraft = null;
    this.wizardRelayDetailsOpen = false;
    this.wizardLegacyDetailsOpen = false;
    this.clearMainSensitiveDom();
    await this.api.logoutBestEffort(token);
    this.setStatus(message, tone);
    this.render();
  }

  private configToWizardDraft(cfg: RuntimeConfig): WizardDraftConfig {
    return {
      supabaseUrl: cfg.supabaseUrl,
      publishableKey: cfg.publishableKey,
      relayUrl: resolveInitialRelayOverride(cfg.supabaseUrl, cfg.relayUrl),
      firebase: {
        projectId: cfg.firebase?.projectId ?? '',
        senderId: cfg.firebase?.senderId ?? '',
        apiKey: cfg.firebase?.apiKey ?? '',
        ...(cfg.firebase?.appId ? { appId: cfg.firebase.appId } : {}),
        senderAppId: cfg.firebase?.senderAppId ?? '',
        receiverAppId: cfg.firebase?.receiverAppId ?? '',
      },
    };
  }

  private clearMainSensitiveDom(): void {
    this.mainContainerEl.replaceChildren();
  }

  private async runAction(fn: () => Promise<void>): Promise<void> {
    if (this.busy) return;
    const expiry = this.store.checkExpiration();
    if (expiry === 'idle') {
      await this.signOutWithMessage(STRINGS.auth.idleTimeoutNotice, 'error');
      return;
    }
    if (expiry === 'token_expired') {
      await this.signOutWithMessage(STRINGS.auth.tokenExpiredNotice, 'error');
      return;
    }

    this.busy = true;
    this.store.touchActivity();
    try {
      await fn();
    } catch (err: unknown) {
      if (err instanceof ApiError) {
        if (err.status === 401 && this.store.getStage() === 'authenticated') {
          await this.signOutWithMessage(STRINGS.auth.unauthorizedNotice, 'error');
          return;
        }
        this.setStatus(err.message, 'error');
      } else {
        this.setStatus(STRINGS.errors.requestFailed, 'error');
      }
    } finally {
      this.busy = false;
    }
  }

  private async refreshDashboard(): Promise<void> {
    const token = this.store.getAccessToken();
    if (!token || this.store.getStage() !== 'authenticated') return;
    const [registry, audit] = await Promise.all([
      this.api.fetchRegistry(token),
      this.api.fetchAuditList(token),
    ]);
    const fcmConfigured =
      typeof registry.fcm_configured === 'boolean' ? registry.fcm_configured : null;
    this.store.setDashboardData(
      registry.installations,
      registry.routes,
      audit.entries,
      fcmConfigured,
    );
    await this.refreshHealth(true);
    this.render();
  }

  render(): void {
    this.renderStatusBanner();
    this.renderHealth(this.store.getHealth());
    this.updateIdleCountdown();

    const stage = this.store.getStage();
    this.updateHeaderNav(stage);

    if (stage === 'mfa_verify') {
      this.mainContainerEl.replaceChildren(this.renderMfaVerifyView());
      return;
    }
    if (stage === 'mfa_enroll') {
      this.mainContainerEl.replaceChildren(this.renderMfaEnrollView());
      return;
    }
    if (this.wizardOpen) {
      this.mainContainerEl.replaceChildren(this.renderSetupWizardView());
      return;
    }
    if (stage === 'signed_out') {
      this.mainContainerEl.replaceChildren(this.renderSignInView());
      return;
    }
    this.mainContainerEl.replaceChildren(this.renderDashboardView());
  }

  private renderSetupWizardView(): HTMLElement {
    const wrap = el('div', 'wizard-layout');
    const cfg = this.store.getConfig();
    const initialDraft = this.wizardDraft ?? this.configToWizardDraft(cfg);
    let lastObservedSupabaseUrl = initialDraft.supabaseUrl;
    const isAuthenticated = this.store.getStage() === 'authenticated';

    const topBar = el('section', 'card wizard-intro-card');
    const introHead = el('div', 'section-header-row');
    const introCopy = el('div');
    introCopy.append(
      el('h2', 'card-title', STRINGS.wizard.title),
      el('p', 'card-hint', STRINGS.wizard.subtitle),
    );
    const introActions = el('div', 'button-row');
    const proceedBtn = el(
      'button',
      'btn btn-primary',
      isAuthenticated ? STRINGS.wizard.backToControlPlane : STRINGS.wizard.backToSignIn,
    );
    proceedBtn.type = 'button';
    proceedBtn.addEventListener('click', () => {
      this.wizardOpen = false;
      this.render();
    });
    introActions.append(proceedBtn);
    if (this.store.hasConfig()) {
      const forgetBtn = el('button', 'btn btn-secondary', STRINGS.app.forgetSavedConfig);
      forgetBtn.type = 'button';
      forgetBtn.addEventListener('click', () => {
        clearSavedPublicConfig();
        this.store.setConfig({ supabaseUrl: '', publishableKey: '' }, false);
        this.store.setDiagnostics(null);
        this.wizardDraft = null;
        this.wizardRelayDetailsOpen = false;
        this.wizardLegacyDetailsOpen = false;
        this.setStatus(STRINGS.app.savedConfigCleared, 'info');
        this.render();
      });
      introActions.append(forgetBtn);
    }
    introHead.append(introCopy, introActions);
    topBar.append(introHead);

    // Step 1: Supabase Connection
    const step1 = el('section', 'card wizard-step');
    step1.append(
      el('h3', 'step-title', STRINGS.wizard.step1Title),
      el('p', 'card-hint', STRINGS.wizard.step1Hint),
    );

    const linksRow = el('div', 'shortcut-bar');
    linksRow.append(el('span', 'shortcut-label', STRINGS.wizard.step1LinksLabel));
    const initLinks = buildSupabaseDashboardLinks(initialDraft.supabaseUrl);
    const linkHome = makeExternalAnchor(initLinks.home, STRINGS.wizard.linkSupabaseDashboard);
    const linkApiKeys = makeExternalAnchor(initLinks.apiKeys, STRINGS.wizard.linkSupabaseApiKeys);
    const linkAuthEmail = makeExternalAnchor(
      initLinks.authProviders,
      STRINGS.wizard.linkSupabaseAuthProviders,
    );
    const linkAuthMfa = makeExternalAnchor(initLinks.authMfa, STRINGS.wizard.linkSupabaseAuthMfa);
    const refBadge = makeBadge(
      initLinks.ref
        ? `${STRINGS.wizard.step1RefDetectedPrefix} ${initLinks.ref}`
        : STRINGS.wizard.step1RefPending,
      initLinks.ref ? 'ok' : 'neutral',
    );
    linksRow.append(linkHome, linkApiKeys, linkAuthEmail, linkAuthMfa, refBadge);
    step1.append(linksRow);

    const step1Grid = el('div', 'form-grid-2');

    const urlGroup = el('label', 'field-label', STRINGS.config.supabaseUrlLabel);
    const urlInput = el('input', 'field-input');
    urlInput.type = 'url';
    urlInput.placeholder = STRINGS.config.supabaseUrlPlaceholder;
    urlInput.value = initialDraft.supabaseUrl;
    urlInput.required = true;
    const urlStatusEl = el('span', 'field-validation');
    urlGroup.append(urlInput, urlStatusEl);

    const keyGroup = el('label', 'field-label', STRINGS.config.publishableKeyLabel);
    const keyInput = el('input', 'field-input');
    keyInput.type = 'text';
    keyInput.placeholder = STRINGS.config.publishableKeyPlaceholder;
    keyInput.value = initialDraft.publishableKey;
    keyInput.required = true;
    keyInput.autocomplete = 'off';
    keyInput.spellcheck = false;
    const keyStatusEl = el('span', 'field-validation');
    keyGroup.append(keyInput, keyStatusEl);

    step1Grid.append(urlGroup, keyGroup);

    const relayDetails = el('details', 'config-details');
    relayDetails.open = this.wizardRelayDetailsOpen || Boolean(initialDraft.relayUrl);
    relayDetails.addEventListener('toggle', () => {
      this.wizardRelayDetailsOpen = relayDetails.open;
    });
    relayDetails.append(el('summary', 'field-label', STRINGS.config.relayUrlLabel));
    const relayInput = el('input', 'field-input');
    relayInput.type = 'url';
    relayInput.placeholder =
      deriveDefaultRelayUrl(initialDraft.supabaseUrl) || STRINGS.config.relayUrlPlaceholder;
    relayInput.value = initialDraft.relayUrl;
    relayDetails.append(relayInput);

    const step1Footer = el('div', 'step-action-row');
    const testHealthBtn = el('button', 'btn btn-secondary', STRINGS.wizard.step1TestHealthButton);
    testHealthBtn.type = 'button';
    const inlineHealthPill = el('span', 'badge badge-neutral');
    const currentHealth = this.store.getHealth();
    if (currentHealth.checked) {
      if (currentHealth.publicHealthOk) {
        inlineHealthPill.className = 'badge badge-ok';
        inlineHealthPill.textContent = STRINGS.health.healthyPublicOnly;
      } else {
        inlineHealthPill.className = 'badge badge-bad';
        inlineHealthPill.textContent = currentHealth.detail
          ? `${STRINGS.health.errorPrefix} ${currentHealth.detail}`
          : STRINGS.health.unhealthyAdminFail;
      }
    } else {
      inlineHealthPill.hidden = true;
    }
    step1Footer.append(testHealthBtn, inlineHealthPill);
    step1.append(step1Grid, relayDetails, step1Footer);

    // Step 2: Firebase Config (in.relaysms.v2)
    const step2 = el('section', 'card wizard-step');
    const step2Head = el('div', 'section-header-row');
    const step2Copy = el('div');
    step2Copy.append(
      el('h3', 'step-title', STRINGS.wizard.step2Title),
      el('p', 'card-hint', STRINGS.wizard.step2Hint),
    );
    const fbConsoleLink = makeExternalAnchor(
      'https://console.firebase.google.com',
      STRINGS.wizard.linkFirebaseConsole,
      'btn btn-secondary btn-sm',
    );
    step2Head.append(step2Copy, fbConsoleLink);
    step2.append(step2Head);

    const dropzone = el('div', 'dropzone');
    dropzone.setAttribute('role', 'region');
    dropzone.setAttribute('aria-label', STRINGS.wizard.dropzoneTitle);
    const dropFileInput = el('input', 'sr-file-input');
    dropFileInput.type = 'file';
    dropFileInput.accept = '.json,application/json';
    dropFileInput.hidden = true;
    const dropIcon = makeSvgIcon('upload', 'dropzone-icon');
    const dropTitle = el('div', 'dropzone-title', STRINGS.wizard.dropzoneTitle);
    const dropHint = el('p', 'meta-text', STRINGS.wizard.dropzoneHint);
    const dropBtn = el('button', 'btn btn-secondary btn-sm', STRINGS.wizard.dropzoneButton);
    dropBtn.type = 'button';
    dropBtn.addEventListener('click', () => dropFileInput.click());
    const dropStatusEl = el('p', 'field-validation');
    dropStatusEl.hidden = true;
    dropzone.append(dropIcon, dropTitle, dropHint, dropBtn, dropFileInput, dropStatusEl);
    step2.append(dropzone);

    const makeFbField = (
      labelText: string,
      val: string,
      placeholder = '',
    ): [HTMLLabelElement, HTMLInputElement] => {
      const lbl = el('label', 'field-label', labelText);
      const inp = el('input', 'field-input mono-input');
      inp.type = 'text';
      inp.value = val;
      if (placeholder) inp.placeholder = placeholder;
      inp.autocomplete = 'off';
      inp.spellcheck = false;
      lbl.append(inp);
      return [lbl, inp];
    };

    const fbGrid = el('div', 'form-grid-2');
    const [gProj, iProj] = makeFbField(
      STRINGS.config.firebaseProjectIdLabel,
      initialDraft.firebase.projectId,
    );
    const [gSend, iSend] = makeFbField(
      STRINGS.config.firebaseSenderIdLabel,
      initialDraft.firebase.senderId,
    );
    const [gKey, iKey] = makeFbField(
      STRINGS.config.firebaseApiKeyLabel,
      initialDraft.firebase.apiKey,
    );
    const [gUnifiedApp, iUnifiedApp] = makeFbField(
      STRINGS.config.firebaseUnifiedAppIdLabel,
      initialDraft.firebase.appId ?? '',
      '1:...:android:...',
    );
    fbGrid.append(gProj, gSend, gKey, gUnifiedApp);

    const legacyFbDetails = el('details', 'config-details');
    legacyFbDetails.open =
      this.wizardLegacyDetailsOpen ||
      Boolean(
        !initialDraft.firebase.appId &&
        (initialDraft.firebase.senderAppId || initialDraft.firebase.receiverAppId),
      );
    legacyFbDetails.addEventListener('toggle', () => {
      this.wizardLegacyDetailsOpen = legacyFbDetails.open;
    });
    legacyFbDetails.append(el('summary', 'field-label', STRINGS.config.firebaseLegacyHeading));
    const legacyFbGrid = el('div', 'form-grid-2');
    const [gSApp, iSApp] = makeFbField(
      STRINGS.config.firebaseSenderAppIdLabel,
      initialDraft.firebase.senderAppId,
    );
    const [gRApp, iRApp] = makeFbField(
      STRINGS.config.firebaseReceiverAppIdLabel,
      initialDraft.firebase.receiverAppId,
    );
    legacyFbGrid.append(gSApp, gRApp);
    legacyFbDetails.append(legacyFbGrid);

    const saveWizardCfgBtn = el('button', 'btn btn-primary', STRINGS.wizard.saveAndApplyButton);
    saveWizardCfgBtn.type = 'button';
    const step2Actions = el('div', 'step-action-row');
    step2Actions.append(saveWizardCfgBtn);
    step2.append(fbGrid, legacyFbDetails, step2Actions);

    // Step 3: 1-Command Deploy & Admin Provisioning
    const step3 = el('section', 'card wizard-step');
    step3.append(
      el('h3', 'step-title', STRINGS.wizard.step3Title),
      el('p', 'card-hint', STRINGS.wizard.step3Hint),
    );

    const cliBox = el('div', 'cli-box');
    cliBox.append(el('span', 'field-label', STRINGS.wizard.cliCommandLabel));
    const currentOrigin = getBrowserOrigin();
    const cliCodeEl = el(
      'code',
      'mono-block cli-command',
      buildSetupWizardCommand(initialDraft.supabaseUrl, currentOrigin),
    );
    const copyCliBtn = el('button', 'btn btn-secondary btn-sm', STRINGS.wizard.copyCommandButton);
    copyCliBtn.type = 'button';
    copyCliBtn.addEventListener('click', () => {
      void this.copyToClipboard(cliCodeEl.textContent ?? '', STRINGS.wizard.copiedCommandNotice);
    });
    const cliRow = el('div', 'cli-command-row');
    cliRow.append(cliCodeEl, copyCliBtn);
    cliBox.append(cliRow);

    const cliBullets = el('ul', 'bullet-list');
    cliBullets.append(
      el('li', undefined, STRINGS.wizard.cliBullet1),
      el('li', undefined, STRINGS.wizard.cliBullet2),
      el('li', undefined, STRINGS.wizard.cliBullet3),
    );
    step3.append(cliBox, cliBullets);

    const captureWizardDraft = (): WizardDraftConfig => {
      const appId = iUnifiedApp.value;
      const draft: WizardDraftConfig = {
        supabaseUrl: urlInput.value,
        publishableKey: keyInput.value,
        relayUrl: relayInput.value,
        firebase: {
          projectId: iProj.value,
          senderId: iSend.value,
          apiKey: iKey.value,
          ...(appId ? { appId } : {}),
          senderAppId: iSApp.value,
          receiverAppId: iRApp.value,
        },
      };
      this.wizardDraft = draft;
      return draft;
    };

    // Step 4: Live Integration Self-Check
    const step4 = this.renderDiagnosticsCard(() => captureWizardDraft());

    // Dynamic Step 1 + Step 3 updates as user types URL/Key (no DOM replacement!)
    const syncLiveWizardBindings = (persistDraft = true): void => {
      const nextRelay = syncRelayOverrideOnUrlChange(
        lastObservedSupabaseUrl,
        urlInput.value,
        relayInput.value,
      );
      if (nextRelay !== relayInput.value) {
        relayInput.value = nextRelay;
      }
      lastObservedSupabaseUrl = urlInput.value;

      const rawUrl = urlInput.value.trim();
      const validUrl = validateHttpsProjectUrl(rawUrl);
      relayInput.placeholder =
        (validUrl ? deriveDefaultRelayUrl(validUrl) : '') || STRINGS.config.relayUrlPlaceholder;

      const nextLinks = buildSupabaseDashboardLinks(rawUrl);
      linkHome.href = nextLinks.home;
      linkApiKeys.href = nextLinks.apiKeys;
      linkAuthEmail.href = nextLinks.authProviders;
      linkAuthMfa.href = nextLinks.authMfa;

      if (nextLinks.ref) {
        refBadge.className = 'badge badge-ok';
        refBadge.textContent = `${STRINGS.wizard.step1RefDetectedPrefix} ${nextLinks.ref}`;
      } else {
        refBadge.className = 'badge badge-neutral';
        refBadge.textContent = STRINGS.wizard.step1RefPending;
      }

      if (!rawUrl) {
        urlStatusEl.className = 'field-validation';
        urlStatusEl.textContent = '';
      } else if (validUrl) {
        urlStatusEl.className = 'field-validation field-validation-ok';
        urlStatusEl.textContent = STRINGS.wizard.step1UrlValid;
      } else {
        urlStatusEl.className = 'field-validation field-validation-bad';
        urlStatusEl.textContent = STRINGS.wizard.step1UrlInvalid;
      }

      const keyValidation = validatePublishableKeyInput(keyInput.value);
      if (!keyValidation.ok) {
        keyStatusEl.className = 'field-validation field-validation-bad';
        keyStatusEl.textContent = keyValidation.error;
      } else {
        keyStatusEl.className = 'field-validation field-validation-ok';
        keyStatusEl.textContent = STRINGS.wizard.step1KeyValid;
      }

      cliCodeEl.textContent = buildSetupWizardCommand(rawUrl, currentOrigin);
      if (persistDraft) {
        captureWizardDraft();
      }
    };
    syncLiveWizardBindings(false);
    urlInput.addEventListener('input', () => syncLiveWizardBindings(true));
    keyInput.addEventListener('input', () => syncLiveWizardBindings(true));
    for (const draftInput of [relayInput, iProj, iSend, iKey, iUnifiedApp, iSApp, iRApp]) {
      draftInput.addEventListener('input', () => {
        captureWizardDraft();
      });
    }

    // Step 1 Health test handler
    testHealthBtn.addEventListener('click', () => {
      const resolved = resolveWizardDiagnosticsDraft(captureWizardDraft());
      if (!resolved.ok) {
        this.setStatus(resolved.error, 'error');
        return;
      }
      this.clearStatus();
      testHealthBtn.disabled = true;
      void new RelayAdminApi(() => resolved.config)
        .probeHealth(null)
        .then((health) => {
          this.store.setHealth(health);
          this.renderHealth(health);
          inlineHealthPill.hidden = false;
          if (health.publicHealthOk) {
            inlineHealthPill.className = 'badge badge-ok';
            inlineHealthPill.textContent = STRINGS.health.healthyPublicOnly;
          } else {
            inlineHealthPill.className = 'badge badge-bad';
            inlineHealthPill.textContent = health.detail
              ? `${STRINGS.health.errorPrefix} ${health.detail}`
              : STRINGS.health.unhealthyAdminFail;
          }
        })
        .finally(() => {
          testHealthBtn.disabled = false;
        });
    });

    // Step 2 Google Services file parsing (picker & drag-and-drop)
    const handleGoogleServicesText = (txt: string): void => {
      try {
        const parsedFb = parseGoogleServicesJson(txt, {
          projectId: iProj.value.trim(),
          senderId: iSend.value.trim(),
          apiKey: iKey.value.trim(),
          appId: iUnifiedApp.value.trim(),
          senderAppId: iSApp.value.trim(),
          receiverAppId: iRApp.value.trim(),
        });
        iProj.value = parsedFb.projectId;
        iSend.value = parsedFb.senderId;
        iKey.value = parsedFb.apiKey;
        if (parsedFb.appId) iUnifiedApp.value = parsedFb.appId;
        if (parsedFb.senderAppId) iSApp.value = parsedFb.senderAppId;
        if (parsedFb.receiverAppId) iRApp.value = parsedFb.receiverAppId;
        if (!parsedFb.appId && (parsedFb.senderAppId || parsedFb.receiverAppId)) {
          legacyFbDetails.open = true;
          this.wizardLegacyDetailsOpen = true;
        }
        captureWizardDraft();
        dropStatusEl.hidden = false;
        dropStatusEl.className = 'field-validation field-validation-ok';
        dropStatusEl.textContent = STRINGS.config.firebaseImportLoaded;
        this.setStatus(STRINGS.config.firebaseImportLoaded, 'ok');
      } catch {
        dropStatusEl.hidden = false;
        dropStatusEl.className = 'field-validation field-validation-bad';
        dropStatusEl.textContent = STRINGS.config.firebaseImportFailed;
        this.setStatus(STRINGS.config.firebaseImportFailed, 'error');
      }
    };

    dropFileInput.addEventListener('change', () => {
      const picked = dropFileInput.files?.[0];
      if (!picked) return;
      void picked
        .text()
        .then(handleGoogleServicesText)
        .catch(() => {
          this.setStatus(STRINGS.config.firebaseImportFailed, 'error');
        });
    });

    dropzone.addEventListener('dragenter', (e) => {
      e.preventDefault();
      dropzone.classList.add('dropzone-active');
      dropTitle.textContent = STRINGS.wizard.dropzoneActiveHint;
    });
    dropzone.addEventListener('dragover', (e) => {
      e.preventDefault();
      dropzone.classList.add('dropzone-active');
    });
    dropzone.addEventListener('dragleave', () => {
      dropzone.classList.remove('dropzone-active');
      dropTitle.textContent = STRINGS.wizard.dropzoneTitle;
    });
    dropzone.addEventListener('drop', (e) => {
      e.preventDefault();
      dropzone.classList.remove('dropzone-active');
      dropTitle.textContent = STRINGS.wizard.dropzoneTitle;
      const dropped = e.dataTransfer?.files?.[0];
      if (!dropped) return;
      void dropped
        .text()
        .then(handleGoogleServicesText)
        .catch(() => {
          this.setStatus(STRINGS.config.firebaseImportFailed, 'error');
        });
    });

    // Save config locally
    saveWizardCfgBtn.addEventListener('click', () => {
      const draft = captureWizardDraft();
      const nextCfg = this.collectInputsConfig(
        draft.supabaseUrl,
        draft.publishableKey,
        draft.relayUrl,
        draft.firebase,
      );
      if (!nextCfg) return;
      savePublicConfig(nextCfg);
      this.store.setConfig(nextCfg, true);
      this.wizardDraft = null;
      this.wizardRelayDetailsOpen = Boolean(
        resolveInitialRelayOverride(nextCfg.supabaseUrl, nextCfg.relayUrl),
      );
      this.setStatus(STRINGS.app.savedConfigStored, 'ok');
      void this.refreshHealth(null);
      this.render();
    });

    wrap.append(topBar, step1, step2, step3, step4);
    return wrap;
  }

  private renderDiagnosticsCard(getDraftSnapshot?: () => WizardDraftConfig): HTMLElement {
    const card = el('section', 'card wizard-step');
    const head = el('div', 'section-header-row');
    const headCopy = el('div');
    headCopy.append(
      el('h3', 'step-title', STRINGS.wizard.step4Title),
      el('p', 'card-hint', STRINGS.wizard.step4Hint),
    );
    const controls = el('div', 'button-row');
    const runBtn = el(
      'button',
      'btn btn-primary',
      this.diagnosticsRunning ? STRINGS.wizard.runningCheckButton : STRINGS.wizard.runCheckButton,
    );
    runBtn.type = 'button';
    runBtn.disabled = this.diagnosticsRunning;
    runBtn.addEventListener('click', () => {
      const draft = getDraftSnapshot ? getDraftSnapshot() : null;
      let effective: RuntimeConfig | undefined;
      if (draft) {
        const resolved = resolveWizardDiagnosticsDraft(draft);
        if (!resolved.ok) {
          this.setStatus(resolved.error, 'error');
          return;
        }
        effective = resolved.config;
        if (resolved.canSave) {
          savePublicConfig(resolved.config);
          this.store.setConfig(resolved.config, true);
        }
        this.clearStatus();
      }
      void this.runIntegrationCheck(effective);
    });
    controls.append(runBtn);

    if (this.store.getStage() === 'signed_out') {
      const signInShortcut = el('button', 'btn btn-secondary', STRINGS.wizard.goToSignInButton);
      signInShortcut.type = 'button';
      signInShortcut.addEventListener('click', () => {
        if (getDraftSnapshot) {
          const draft = getDraftSnapshot();
          const resolved = resolveWizardDiagnosticsDraft(draft);
          if (!resolved.ok) {
            if (
              !this.store.hasConfig() ||
              draft.supabaseUrl.trim() ||
              draft.publishableKey.trim()
            ) {
              this.setStatus(resolved.error, 'error');
              return;
            }
          } else if (!resolved.canSave) {
            this.setStatus(STRINGS.config.keyRequiredError, 'error');
            return;
          } else {
            savePublicConfig(resolved.config);
            this.store.setConfig(resolved.config, true);
            this.wizardDraft = null;
          }
        }
        this.wizardOpen = false;
        this.clearStatus();
        this.render();
      });
      controls.append(signInShortcut);
    }

    head.append(headCopy, controls);
    card.append(head);

    const report: IntegrationDiagnosticReport | null = this.store.getDiagnostics();
    if (!report) {
      card.append(el('p', 'empty-state', STRINGS.wizard.checkIdleHint));
      return card;
    }

    card.append(
      el(
        'p',
        'meta-text tabular-num',
        `${STRINGS.wizard.lastCheckedPrefix} ${formatTimestamp(report.checkedAtMs)}`,
      ),
    );

    const list = el('ul', 'diag-list');
    const statusIconMap: Record<DiagnosticStatus, [IconKind, BadgeTone]> = {
      pass: ['check', 'ok'],
      warn: ['warn', 'warn'],
      fail: ['fail', 'bad'],
      pending: ['clock', 'neutral'],
    };

    for (const item of report.checks) {
      const row = el('li', `diag-item diag-${item.status}`);
      const [iconKind, badgeTone] = statusIconMap[item.status];
      const topLine = el('div', 'diag-item-head');
      const labelWrap = el('div', 'diag-label-wrap');
      labelWrap.append(
        makeSvgIcon(iconKind, `diag-icon diag-icon-${item.status}`),
        el('span', 'diag-label', item.label),
      );
      topLine.append(labelWrap, makeBadge(STRINGS.wizard.statusLabels[item.status], badgeTone));

      const summary = el('p', 'diag-summary', item.summary);
      row.append(topLine, summary);
      if (item.detail) {
        row.append(el('p', 'mono-sub', item.detail));
      }
      list.append(row);
    }
    card.append(list);
    return card;
  }

  private renderSignInView(): HTMLElement {
    const card = el('section', 'card auth-card');
    card.append(
      el('h2', 'card-title', STRINGS.auth.signInTitle),
      el('p', 'card-hint', STRINGS.auth.signInHint),
    );

    const cfg = this.store.getConfig();
    const configInfo = el('div', 'config-bar');
    configInfo.append(
      el(
        'span',
        'meta-text',
        this.store.hasConfig()
          ? `${STRINGS.app.configBannerPreconfigured} (${cfg.supabaseUrl})`
          : STRINGS.app.configBannerManual,
      ),
    );
    const barBtns = el('div', 'button-row');
    const openWizardBtn = el('button', 'btn btn-link', STRINGS.app.toggleConfigOverride);
    openWizardBtn.type = 'button';
    openWizardBtn.addEventListener('click', () => {
      this.wizardOpen = true;
      this.render();
    });
    barBtns.append(openWizardBtn);

    if (this.store.hasConfig()) {
      const forgetBtn = el('button', 'btn btn-link', STRINGS.app.forgetSavedConfig);
      forgetBtn.type = 'button';
      forgetBtn.addEventListener('click', () => {
        clearSavedPublicConfig();
        this.store.setConfig({ supabaseUrl: '', publishableKey: '' }, false);
        this.store.setDiagnostics(null);
        this.wizardDraft = null;
        this.wizardRelayDetailsOpen = false;
        this.wizardLegacyDetailsOpen = false;
        this.wizardOpen = true;
        this.setStatus(STRINGS.app.savedConfigCleared, 'info');
        this.render();
      });
      barBtns.append(forgetBtn);
    }
    configInfo.append(barBtns);
    card.append(configInfo);

    const form = el('form', 'stack-form');
    form.noValidate = true;

    const emailGroup = el('label', 'field-label', STRINGS.auth.emailLabel);
    const emailInput = el('input', 'field-input');
    emailInput.type = 'email';
    emailInput.autocomplete = 'username';
    emailInput.placeholder = STRINGS.auth.emailPlaceholder;
    emailInput.required = true;
    emailGroup.append(emailInput);

    const passGroup = el('label', 'field-label', STRINGS.auth.passwordLabel);
    const passInput = el('input', 'field-input');
    passInput.type = 'password';
    passInput.autocomplete = 'current-password';
    passInput.placeholder = STRINGS.auth.passwordPlaceholder;
    passInput.required = true;
    passGroup.append(passInput);

    const submitBtn = el('button', 'btn btn-primary', STRINGS.auth.signInButton);
    submitBtn.type = 'submit';
    if (!this.store.hasConfig()) {
      submitBtn.disabled = true;
    }

    form.append(emailGroup, passGroup, submitBtn);

    form.addEventListener('submit', (e) => {
      e.preventDefault();
      void this.runAction(async () => {
        if (!this.store.hasConfig()) {
          this.wizardOpen = true;
          this.setStatus(STRINGS.config.urlRequiredError, 'error');
          this.render();
          return;
        }

        const email = emailInput.value.trim();
        const password = passInput.value;
        passInput.value = '';
        if (!email || !password) {
          this.setStatus(STRINGS.auth.emailPasswordRequired, 'error');
          return;
        }

        this.clearStatus();
        submitBtn.disabled = true;
        try {
          const { accessToken, claims } = await this.api.signInWithPassword(email, password);
          if (claims.aal === 'aal2') {
            this.store.completeAuthentication(accessToken, claims);
            this.wizardOpen = false;
            await this.refreshDashboard();
            return;
          }

          const factors = await this.api.listTotpFactors(accessToken);
          const verifiedTotp = factors.filter(
            (f) => f.factorType === 'totp' && f.status === 'verified',
          );
          if (verifiedTotp.length > 0) {
            this.store.beginMfaVerify(accessToken, claims, verifiedTotp);
            this.render();
            return;
          }

          const enrollment = await this.api.enrollTotp(
            accessToken,
            `relay-admin-${randomFriendlySuffix()}`,
          );
          this.store.beginMfaEnroll(accessToken, claims, enrollment);
          this.render();
        } finally {
          submitBtn.disabled = false;
        }
      });
    });

    card.append(form);
    return card;
  }

  private renderMfaVerifyView(): HTMLElement {
    const card = el('section', 'card auth-card');
    card.append(
      el('h2', 'card-title', STRINGS.auth.mfaVerifyTitle),
      el('p', 'card-hint', STRINGS.auth.mfaVerifyHint),
    );

    const factors = this.store.getFactors();
    const factor = factors[0];
    if (!factor) {
      return card;
    }

    const factorLabel = factor.friendlyName
      ? `${STRINGS.auth.mfaFactorLabelPrefix} ${factor.friendlyName}`
      : `${STRINGS.auth.mfaFactorLabelPrefix} ${factor.id}`;
    card.append(el('p', 'meta-text', factorLabel));

    const form = el('form', 'stack-form');
    form.noValidate = true;

    const codeGroup = el('label', 'field-label', STRINGS.auth.mfaCodeLabel);
    const codeInput = el('input', 'field-input code-input');
    codeInput.type = 'text';
    codeInput.inputMode = 'numeric';
    codeInput.autocomplete = 'one-time-code';
    codeInput.maxLength = 6;
    codeInput.placeholder = STRINGS.auth.mfaCodePlaceholder;
    codeInput.required = true;
    codeGroup.append(codeInput);

    const actions = el('div', 'button-row');
    const verifyBtn = el('button', 'btn btn-primary', STRINGS.auth.mfaVerifyButton);
    verifyBtn.type = 'submit';

    const cancelBtn = el('button', 'btn btn-secondary', STRINGS.auth.mfaCancelButton);
    cancelBtn.type = 'button';
    cancelBtn.addEventListener('click', () => {
      void this.signOutWithMessage(STRINGS.auth.signedOutNotice, 'info');
    });

    actions.append(verifyBtn, cancelBtn);
    form.append(codeGroup, actions);

    form.addEventListener('submit', (e) => {
      e.preventDefault();
      void this.runAction(async () => {
        const code = codeInput.value.trim();
        codeInput.value = '';
        if (!isValidTotpCode(code)) {
          this.setStatus(STRINGS.auth.mfaInvalidCode, 'error');
          return;
        }
        const aal1 = this.store.getAccessToken();
        if (!aal1) {
          await this.signOutWithMessage(STRINGS.auth.unauthorizedNotice, 'error');
          return;
        }
        verifyBtn.disabled = true;
        try {
          const upgraded = await this.api.challengeAndVerifyTotp(aal1, factor.id, code);
          this.store.completeAuthentication(upgraded.accessToken, upgraded.claims);
          this.wizardOpen = false;
          this.clearStatus();
          await this.refreshDashboard();
        } finally {
          verifyBtn.disabled = false;
        }
      });
    });

    card.append(form);
    return card;
  }

  private renderMfaEnrollView(): HTMLElement {
    const card = el('section', 'card auth-card');
    card.append(
      el('h2', 'card-title', STRINGS.auth.mfaEnrollTitle),
      el('p', 'card-hint', STRINGS.auth.mfaEnrollHint),
    );

    const enrollment = this.store.getEnrollment();
    if (!enrollment) {
      return card;
    }

    const qrWrap = el('div', 'qr-panel');
    const matrix = encodeQrCode(enrollment.uri);
    const { viewBoxSize, pathData } = qrSvgPath(matrix, 4);

    const svg = document.createElementNS(SVG_NS, 'svg');
    svg.setAttribute('class', 'qr-svg');
    svg.setAttribute('viewBox', `0 0 ${viewBoxSize} ${viewBoxSize}`);
    svg.setAttribute('role', 'img');
    svg.setAttribute('aria-label', STRINGS.auth.mfaEnrollTitle);

    const bgRect = document.createElementNS(SVG_NS, 'rect');
    bgRect.setAttribute('class', 'qr-bg');
    bgRect.setAttribute('x', '0');
    bgRect.setAttribute('y', '0');
    bgRect.setAttribute('width', String(viewBoxSize));
    bgRect.setAttribute('height', String(viewBoxSize));

    const modulesPath = document.createElementNS(SVG_NS, 'path');
    modulesPath.setAttribute('class', 'qr-fg');
    modulesPath.setAttribute('d', pathData);

    svg.append(bgRect, modulesPath);
    qrWrap.append(svg);

    const secretBox = el('div', 'secret-box');
    secretBox.append(
      el('div', 'field-label', STRINGS.auth.mfaSecretLabel),
      el('code', 'mono-block', enrollment.secret),
    );

    const helperBtns = el('div', 'button-row');
    const copySecretBtn = el('button', 'btn btn-secondary', STRINGS.auth.mfaCopySecret);
    copySecretBtn.type = 'button';
    copySecretBtn.addEventListener('click', () => {
      void this.copyToClipboard(enrollment.secret, STRINGS.auth.mfaSecretCopied);
    });

    const regenBtn = el('button', 'btn btn-secondary', STRINGS.auth.mfaRegenerate);
    regenBtn.type = 'button';
    regenBtn.addEventListener('click', () => {
      void this.runAction(async () => {
        const aal1 = this.store.getAccessToken();
        const claims = this.store.getClaims();
        if (!aal1 || !claims) return;
        await this.api.deleteFactorBestEffort(aal1, enrollment.factorId);
        const nextEnroll = await this.api.enrollTotp(aal1, `relay-admin-${randomFriendlySuffix()}`);
        this.store.beginMfaEnroll(aal1, claims, nextEnroll);
        this.clearStatus();
        this.render();
      });
    });

    helperBtns.append(copySecretBtn, regenBtn);
    secretBox.append(helperBtns);

    const form = el('form', 'stack-form');
    form.noValidate = true;

    const codeGroup = el('label', 'field-label', STRINGS.auth.mfaCodeLabel);
    const codeInput = el('input', 'field-input code-input');
    codeInput.type = 'text';
    codeInput.inputMode = 'numeric';
    codeInput.autocomplete = 'one-time-code';
    codeInput.maxLength = 6;
    codeInput.placeholder = STRINGS.auth.mfaCodePlaceholder;
    codeInput.required = true;
    codeGroup.append(codeInput);

    const actions = el('div', 'button-row');
    const verifyBtn = el('button', 'btn btn-primary', STRINGS.auth.mfaEnrollVerifyButton);
    verifyBtn.type = 'submit';

    const cancelBtn = el('button', 'btn btn-secondary', STRINGS.auth.mfaCancelButton);
    cancelBtn.type = 'button';
    cancelBtn.addEventListener('click', () => {
      void this.signOutWithMessage(STRINGS.auth.signedOutNotice, 'info');
    });

    actions.append(verifyBtn, cancelBtn);
    form.append(codeGroup, actions);

    form.addEventListener('submit', (e) => {
      e.preventDefault();
      void this.runAction(async () => {
        const code = codeInput.value.trim();
        codeInput.value = '';
        if (!isValidTotpCode(code)) {
          this.setStatus(STRINGS.auth.mfaInvalidCode, 'error');
          return;
        }
        const aal1 = this.store.getAccessToken();
        if (!aal1) {
          await this.signOutWithMessage(STRINGS.auth.unauthorizedNotice, 'error');
          return;
        }
        verifyBtn.disabled = true;
        try {
          const upgraded = await this.api.challengeAndVerifyTotp(aal1, enrollment.factorId, code);
          this.store.completeAuthentication(upgraded.accessToken, upgraded.claims);
          this.wizardOpen = false;
          this.clearStatus();
          await this.refreshDashboard();
        } finally {
          verifyBtn.disabled = false;
        }
      });
    });

    card.append(qrWrap, secretBox, form);
    return card;
  }

  private renderDashboardView(): HTMLElement {
    const wrap = el('div', 'dashboard');

    const toolbar = el('div', 'toolbar');
    const metaGroup = el('div', 'toolbar-meta');
    const lastSynced = this.store.getLastSyncedMs();
    const syncedText =
      lastSynced === null
        ? STRINGS.app.notSyncedYet
        : `${STRINGS.app.lastSyncedLabel}: ${formatTimestamp(lastSynced)}`;
    metaGroup.append(el('span', 'meta-text tabular-num', syncedText));

    const fcmState = this.store.getFcmConfigured();
    if (fcmState === true) {
      metaGroup.append(makeBadge(STRINGS.app.fcmStatusConfigured, 'ok'));
    } else if (fcmState === false) {
      metaGroup.append(makeBadge(STRINGS.app.fcmStatusMissing, 'warn'));
    }

    const diagBtn = el(
      'button',
      'btn btn-secondary btn-sm',
      STRINGS.controlPlane.runDiagnosticsButton,
    );
    diagBtn.type = 'button';
    diagBtn.addEventListener('click', () => {
      this.wizardOpen = true;
      this.render();
      void this.runIntegrationCheck();
    });

    toolbar.append(metaGroup, diagBtn);
    wrap.append(toolbar);

    const pairingBanner = el('div', 'pairing-banner');
    const pairingLead = el('div', 'pairing-banner-lead');
    pairingLead.append(
      makeSvgIcon('link', 'pairing-icon'),
      el('strong', 'pairing-headline', STRINGS.controlPlane.permanentPairingHeadline),
    );
    pairingBanner.append(
      pairingLead,
      el('p', 'pairing-detail', STRINGS.controlPlane.permanentPairingDetail),
    );
    wrap.append(pairingBanner);

    wrap.append(
      this.renderInvitesCard(),
      this.renderDevicesCard(),
      this.renderRoutesCard(),
      this.renderAuditCard(),
    );
    return wrap;
  }

  private renderInvitesCard(): HTMLElement {
    const card = el('section', 'card');
    card.append(
      el('h2', 'card-title', STRINGS.invites.sectionTitle),
      el('p', 'card-hint', STRINGS.invites.sectionHint),
    );

    const form = el('form', 'stack-form');
    form.noValidate = true;

    const topRow = el('div', 'inline-form');

    const roleGroup = el('label', 'field-label', STRINGS.invites.roleLabel);
    const roleSelect = el('select', 'field-input');
    const optSender = el('option', undefined, STRINGS.invites.roleSender);
    optSender.value = 'sender';
    const optReceiver = el('option', undefined, STRINGS.invites.roleReceiver);
    optReceiver.value = 'receiver';
    const optBoth = el('option', undefined, STRINGS.invites.roleBoth);
    optBoth.value = 'both';
    roleSelect.append(optSender, optReceiver, optBoth);
    roleGroup.append(roleSelect);

    const labelGroup = el('label', 'field-label', STRINGS.invites.labelField);
    const labelInput = el('input', 'field-input');
    labelInput.type = 'text';
    labelInput.maxLength = 32;
    labelInput.placeholder = STRINGS.invites.labelPlaceholder;
    labelInput.required = true;
    labelGroup.append(labelInput);

    const ttlGroup = el('label', 'field-label', STRINGS.invites.ttlLabel);
    const ttlInput = el('input', 'field-input tabular-num');
    ttlInput.type = 'number';
    ttlInput.min = '0';
    ttlInput.max = '525600';
    ttlInput.value = String(DEFAULT_INVITE_TTL_MINUTES);
    ttlInput.required = true;
    ttlGroup.append(ttlInput);

    topRow.append(roleGroup, labelGroup, ttlGroup);

    const presetRow = el('div', 'preset-row');
    const presetGroup = el('div', 'preset-group');
    presetGroup.append(el('span', 'field-label preset-heading', STRINGS.invites.ttlPresetsLabel));
    const presetButtonsWrap = el('div', 'preset-buttons');
    const presetButtons = new Map<number, HTMLButtonElement>();

    const syncPresetHighlight = (valStr: string): void => {
      const trimmed = valStr.trim();
      const parsedNum = trimmed === '' ? Number.NaN : Number(trimmed);
      for (const [minutes, btn] of presetButtons.entries()) {
        const active = Number.isInteger(parsedNum) && parsedNum === minutes;
        btn.className = active ? 'btn btn-preset btn-preset-active' : 'btn btn-preset';
        btn.setAttribute('aria-pressed', active ? 'true' : 'false');
      }
    };

    for (const preset of INVITE_TTL_PRESETS) {
      const pBtn = el('button', 'btn btn-preset', preset.label);
      pBtn.type = 'button';
      pBtn.addEventListener('click', () => {
        ttlInput.value = String(preset.minutes);
        syncPresetHighlight(ttlInput.value);
      });
      presetButtons.set(preset.minutes, pBtn);
      presetButtonsWrap.append(pBtn);
    }
    syncPresetHighlight(ttlInput.value);
    ttlInput.addEventListener('input', () => syncPresetHighlight(ttlInput.value));
    presetGroup.append(presetButtonsWrap);

    const submitBtn = el('button', 'btn btn-primary', STRINGS.invites.createButton);
    submitBtn.type = 'submit';

    presetRow.append(presetGroup, submitBtn);
    form.append(topRow, presetRow);

    form.addEventListener('submit', (e) => {
      e.preventDefault();
      void this.runAction(async () => {
        const parsed = validateInviteInput(roleSelect.value, labelInput.value, ttlInput.value);
        if (!parsed.ok) {
          this.setStatus(parsed.error, 'error');
          return;
        }
        const token = this.store.getAccessToken();
        if (!token) return;

        submitBtn.disabled = true;
        try {
          if (parsed.role === 'both') {
            const senderInvite = await this.api.createInvite(token, {
              role: 'sender',
              label: parsed.label,
              ttl_minutes: parsed.ttlMinutes,
            });
            let receiverInvite: string;
            try {
              receiverInvite = await this.api.createInvite(token, {
                role: 'receiver',
                label: parsed.label,
                ttl_minutes: parsed.ttlMinutes,
              });
            } catch (err: unknown) {
              if (err instanceof ApiError && err.status === 401) {
                throw err;
              }
              // Preserve the single-use sender invite in RAM so it is not lost on partial failure.
              this.store.setIssuedInvite({
                invite: senderInvite,
                role: 'sender',
                label: parsed.label,
                ttlMinutes: parsed.ttlMinutes,
                issuedAtMs: Date.now(),
              });
              const detail = err instanceof ApiError ? err.message : STRINGS.errors.requestFailed;
              this.setStatus(`${STRINGS.invites.bothPartialErrorPrefix} ${detail}`, 'error');
              this.render();
              return;
            }
            this.store.setIssuedInvite({
              invite: senderInvite,
              role: 'both',
              label: parsed.label,
              ttlMinutes: parsed.ttlMinutes,
              issuedAtMs: Date.now(),
              senderInvite,
              receiverInvite,
            });
            labelInput.value = '';
            this.setStatus(STRINGS.invites.createdBothNotice, 'ok');
            await this.refreshDashboard();
          } else {
            const invite = await this.api.createInvite(token, {
              role: parsed.role,
              label: parsed.label,
              ttl_minutes: parsed.ttlMinutes,
            });
            this.store.setIssuedInvite({
              invite,
              role: parsed.role,
              label: parsed.label,
              ttlMinutes: parsed.ttlMinutes,
              issuedAtMs: Date.now(),
            });
            labelInput.value = '';
            this.setStatus(STRINGS.invites.createdNotice, 'ok');
            await this.refreshDashboard();
          }
        } finally {
          submitBtn.disabled = false;
        }
      });
    });

    card.append(form);

    const issued = this.store.getIssuedInvite();
    if (issued) {
      const box = el('div', 'invite-reveal');
      const bothPair =
        issued.role === 'both' && issued.senderInvite && issued.receiverInvite
          ? { sender: issued.senderInvite, receiver: issued.receiverInvite }
          : null;

      box.append(
        el('div', 'invite-reveal-title', STRINGS.invites.oneTimeTitle),
        el(
          'p',
          'meta-text',
          `${formatInviteRoleBadge(issued.role)} · ${issued.label} · ${formatInviteTtl(issued.ttlMinutes)}`,
        ),
      );
      if (bothPair) {
        const senderGroup = el('div', 'field-label', STRINGS.invites.senderTokenLabel);
        senderGroup.append(el('code', 'mono-block', bothPair.sender));
        const receiverGroup = el('div', 'field-label', STRINGS.invites.receiverTokenLabel);
        receiverGroup.append(el('code', 'mono-block', bothPair.receiver));
        box.append(senderGroup, receiverGroup);
      } else {
        box.append(el('code', 'mono-block', issued.invite));
      }

      const bundle = bothPair
        ? buildSetupBundle(this.store.getConfig(), 'both', bothPair)
        : issued.role === 'both'
          ? null
          : buildSetupBundle(this.store.getConfig(), issued.role, issued.invite);
      if (bundle) {
        const setupCard = el('div', 'setup-qr-wrap');
        setupCard.append(
          el('div', 'invite-reveal-title', STRINGS.invites.setupQrTitle),
          el('p', 'meta-text', STRINGS.invites.setupQrHint),
        );
        try {
          const matrix = encodeQrCode(bundle.json);
          const { viewBoxSize, pathData } = qrSvgPath(matrix, 4);
          const svg = document.createElementNS(SVG_NS, 'svg');
          svg.setAttribute('viewBox', `0 0 ${viewBoxSize} ${viewBoxSize}`);
          svg.setAttribute('class', 'qr-svg setup-qr-svg');
          svg.setAttribute('role', 'img');
          svg.setAttribute('aria-label', STRINGS.invites.setupQrTitle);
          const bg = document.createElementNS(SVG_NS, 'rect');
          bg.setAttribute('class', 'qr-bg');
          bg.setAttribute('width', String(viewBoxSize));
          bg.setAttribute('height', String(viewBoxSize));
          const pathEl = document.createElementNS(SVG_NS, 'path');
          pathEl.setAttribute('class', 'qr-fg');
          pathEl.setAttribute('d', pathData);
          svg.append(bg, pathEl);
          setupCard.append(svg);
        } catch {
          // Setup link fallback still renders cleanly below.
        }
        setupCard.append(el('code', 'mono-block setup-link-block', bundle.uri));
        box.append(setupCard);
      } else {
        const missingRow = el('div', 'button-row');
        missingRow.append(el('p', 'meta-text', STRINGS.invites.setupQrMissingFirebase));
        const openWizBtn = el(
          'button',
          'btn btn-secondary btn-sm',
          STRINGS.invites.openWizardFirebaseButton,
        );
        openWizBtn.type = 'button';
        openWizBtn.addEventListener('click', () => {
          this.wizardOpen = true;
          this.render();
        });
        missingRow.append(openWizBtn);
        box.append(missingRow);
      }

      const btns = el('div', 'button-row');
      if (bundle) {
        const copySetupBtn = el('button', 'btn btn-primary', STRINGS.invites.copySetupLinkButton);
        copySetupBtn.type = 'button';
        copySetupBtn.addEventListener('click', () => {
          void this.copyToClipboard(bundle.uri, STRINGS.invites.copiedSetupLinkNotice);
        });
        btns.append(copySetupBtn);
      }
      if (bothPair) {
        const copySenderBtn = el('button', 'btn btn-secondary', STRINGS.invites.copySenderButton);
        copySenderBtn.type = 'button';
        copySenderBtn.addEventListener('click', () => {
          void this.copyToClipboard(bothPair.sender, STRINGS.invites.copiedSenderNotice);
        });
        const copyReceiverBtn = el(
          'button',
          'btn btn-secondary',
          STRINGS.invites.copyReceiverButton,
        );
        copyReceiverBtn.type = 'button';
        copyReceiverBtn.addEventListener('click', () => {
          void this.copyToClipboard(bothPair.receiver, STRINGS.invites.copiedReceiverNotice);
        });
        btns.append(copySenderBtn, copyReceiverBtn);
      } else {
        const copyBtn = el('button', 'btn btn-secondary', STRINGS.invites.copyButton);
        copyBtn.type = 'button';
        copyBtn.addEventListener('click', () => {
          void this.copyToClipboard(issued.invite, STRINGS.invites.copiedNotice);
        });
        btns.append(copyBtn);
      }

      const clearBtn = el('button', 'btn btn-danger-outline', STRINGS.invites.clearButton);
      clearBtn.type = 'button';
      clearBtn.addEventListener('click', () => {
        this.store.clearIssuedInvite();
        this.setStatus(STRINGS.invites.clearedNotice, 'info');
        this.render();
      });

      btns.append(clearBtn);
      box.append(btns);
      card.append(box);
    }

    return card;
  }

  private collectInputsConfig(
    supabaseRaw: string,
    publishableRaw: string,
    relayRaw: string,
    fbRaw: FirebasePublicConfig,
    quiet = false,
  ): RuntimeConfig | null {
    const resolved = resolveWizardDiagnosticsDraft({
      supabaseUrl: supabaseRaw,
      publishableKey: publishableRaw,
      relayUrl: relayRaw,
      firebase: fbRaw,
    });
    if (!resolved.ok) {
      if (!quiet) this.setStatus(resolved.error, 'error');
      return null;
    }
    if (!resolved.canSave) {
      if (!quiet) this.setStatus(STRINGS.config.keyRequiredError, 'error');
      return null;
    }
    return resolved.config;
  }

  private renderDevicesCard(): HTMLElement {
    const card = el('section', 'card');
    card.append(el('h2', 'card-title', STRINGS.devices.sectionTitle));

    const installations = this.store.getInstallations();
    const routes = this.store.getRoutes();
    if (installations.length === 0) {
      card.append(el('p', 'empty-state', STRINGS.devices.empty));
      return card;
    }

    const lifecycleBadgeInfo = (kind: DeviceLifecycleKind): [string, BadgeTone] => {
      switch (kind) {
        case 'route_active':
          return [STRINGS.devices.lifecycleRouteActive, 'ok'];
        case 'paired':
          return [STRINGS.devices.lifecyclePaired, 'warn'];
        case 'push_ready':
          return [STRINGS.devices.lifecyclePushReady, 'ok'];
        case 'enrolled':
          return [STRINGS.devices.lifecycleEnrolled, 'neutral'];
        case 'revoked':
          return [STRINGS.devices.lifecycleRevoked, 'bad'];
      }
    };

    const tableWrap = el('div', 'table-wrap');
    const table = el('table', 'responsive-table');
    const thead = el('thead');
    const headRow = el('tr');
    for (const col of [
      STRINGS.devices.colLabel,
      STRINGS.devices.colId,
      STRINGS.devices.colRole,
      STRINGS.devices.colStatus,
      STRINGS.devices.colLastSeen,
      STRINGS.devices.colActions,
    ]) {
      headRow.append(el('th', undefined, col));
    }
    thead.append(headRow);

    const tbody = el('tbody');
    for (const dev of installations) {
      const tr = el('tr');

      const tdLabel = el('td', 'peer-name', dev.label);
      tdLabel.dataset.label = STRINGS.devices.colLabel;

      const tdId = el('td', 'mono-cell');
      tdId.dataset.label = STRINGS.devices.colId;
      tdId.title = dev.id;
      tdId.textContent = shortHex(dev.id);

      const tdRole = el('td');
      tdRole.dataset.label = STRINGS.devices.colRole;
      tdRole.append(makeBadge(dev.role, 'neutral'));

      const tdStatus = el('td');
      tdStatus.dataset.label = STRINGS.devices.colStatus;
      const statusBadges = el('div', 'badge-row');
      const lifecycle = classifyDeviceLifecycle(dev, routes);
      const [lifeText, lifeTone] = lifecycleBadgeInfo(lifecycle);
      statusBadges.append(makeBadge(lifeText, lifeTone));
      if (!dev.revoked && typeof dev.has_push_token === 'boolean') {
        statusBadges.append(
          makeBadge(
            dev.has_push_token ? STRINGS.devices.pushBadgeReady : STRINGS.devices.pushBadgeMissing,
            dev.has_push_token ? 'ok' : 'warn',
          ),
        );
      }
      tdStatus.append(statusBadges);

      const tdLastSeen = el('td', 'tabular-num', formatTimestamp(dev.last_seen_ms));
      tdLastSeen.dataset.label = STRINGS.devices.colLastSeen;

      const tdActions = el('td');
      tdActions.dataset.label = STRINGS.devices.colActions;
      const actionsWrap = el('div', 'actions-cell');

      if (!dev.revoked) {
        if (dev.role === 'receiver') {
          const activeRoutes = getActiveRoutesForReceiver(dev.id, routes);
          if (activeRoutes.length > 0) {
            const closeAllBtn = el(
              'button',
              'btn btn-secondary btn-sm',
              STRINGS.devices.closeAllWindowsButton,
            );
            closeAllBtn.type = 'button';
            closeAllBtn.addEventListener('click', () => {
              const confirmed = window.confirm(
                `${STRINGS.devices.confirmCloseAllPrefix} ${activeRoutes.length} ${STRINGS.devices.confirmCloseAllSuffix} "${dev.label}" (${shortHex(dev.id)})?`,
              );
              if (!confirmed) return;
              void this.runAction(async () => {
                const token = this.store.getAccessToken();
                if (!token) return;
                const closed = await this.api.closeAllWindowsForReceiver(token, dev.id, routes);
                this.setStatus(
                  `${STRINGS.devices.closeAllSuccessPrefix} ${closed} ${STRINGS.devices.closeAllSuccessSuffix}`,
                  'ok',
                );
                await this.refreshDashboard();
              });
            });
            actionsWrap.append(closeAllBtn);
          }
        }

        const revokeBtn = el('button', 'btn btn-danger btn-sm', STRINGS.devices.revokeButton);
        revokeBtn.type = 'button';
        revokeBtn.addEventListener('click', () => {
          const confirmed = window.confirm(
            `${STRINGS.devices.confirmRevokePrefix} "${dev.label}" (${dev.id})? ${STRINGS.devices.confirmRevokeSuffix}`,
          );
          if (!confirmed) return;
          void this.runAction(async () => {
            const token = this.store.getAccessToken();
            if (!token) return;
            await this.api.revokeInstallation(token, dev.id);
            this.setStatus(STRINGS.devices.revokeSuccess, 'ok');
            await this.refreshDashboard();
          });
        });
        actionsWrap.append(revokeBtn);
      }

      tdActions.append(actionsWrap);
      tr.append(tdLabel, tdId, tdRole, tdStatus, tdLastSeen, tdActions);
      tbody.append(tr);
    }

    table.append(thead, tbody);
    tableWrap.append(table);
    card.append(tableWrap);
    return card;
  }

  private renderRoutesCard(): HTMLElement {
    const card = el('section', 'card');
    card.append(el('h2', 'card-title', STRINGS.routes.sectionTitle));

    const routes = this.store.getRoutes();
    if (routes.length === 0) {
      card.append(el('p', 'empty-state', STRINGS.routes.empty));
      return card;
    }

    const byId = new Map<string, Installation>(this.store.getInstallations().map((d) => [d.id, d]));

    const statusBadgeInfo = (kind: RouteStatusKind): [string, BadgeTone] => {
      switch (kind) {
        case 'active':
          return [STRINGS.routes.statusActive, 'ok'];
        case 'ready':
          return [STRINGS.routes.statusReady, 'warn'];
        case 'awaiting_peer':
          return [STRINGS.routes.statusAwaitingPeer, 'neutral'];
        case 'mismatch':
          return [STRINGS.routes.statusMismatch, 'bad'];
        case 'revoked_peer':
          return [STRINGS.routes.statusRevokedPeer, 'bad'];
        case 'inactive':
          return [STRINGS.routes.statusInactive, 'neutral'];
      }
    };

    const tableWrap = el('div', 'table-wrap');
    const table = el('table', 'responsive-table');
    const thead = el('thead');
    const headRow = el('tr');
    for (const col of [
      STRINGS.routes.colSender,
      STRINGS.routes.colReceiver,
      STRINGS.routes.colStatus,
      STRINGS.routes.colTranscript,
      STRINGS.routes.colActions,
    ]) {
      headRow.append(el('th', undefined, col));
    }
    thead.append(headRow);

    const tbody = el('tbody');
    for (const route of routes) {
      const tr = el('tr');
      const senderDev = byId.get(route.sender);
      const receiverDev = byId.get(route.receiver);
      const cls = classifyRoute(route, byId);

      const tdSender = el('td');
      tdSender.dataset.label = STRINGS.routes.colSender;
      tdSender.append(
        el('div', 'peer-name', senderDev ? senderDev.label : shortHex(route.sender)),
        el('div', 'mono-sub', route.sender),
      );

      const tdReceiver = el('td');
      tdReceiver.dataset.label = STRINGS.routes.colReceiver;
      tdReceiver.append(
        el('div', 'peer-name', receiverDev ? receiverDev.label : shortHex(route.receiver)),
        el('div', 'mono-sub', route.receiver),
      );

      const tdStatus = el('td');
      tdStatus.dataset.label = STRINGS.routes.colStatus;
      const [badgeText, badgeTone] = statusBadgeInfo(cls.status);
      tdStatus.append(makeBadge(badgeText, badgeTone));

      const tdTranscript = el('td');
      tdTranscript.dataset.label = STRINGS.routes.colTranscript;
      const transcriptWrap = el('div', 'transcript-cell');
      const confirmBadges = el('div', 'badge-row');
      confirmBadges.append(
        makeBadge(
          route.sender_confirmation
            ? STRINGS.routes.senderConfirmedYes
            : STRINGS.routes.senderConfirmedNo,
          route.sender_confirmation ? 'ok' : 'neutral',
        ),
        makeBadge(
          route.receiver_confirmation
            ? STRINGS.routes.receiverConfirmedYes
            : STRINGS.routes.receiverConfirmedNo,
          route.receiver_confirmation ? 'ok' : 'neutral',
        ),
      );
      transcriptWrap.append(confirmBadges);

      const senderFp = route.sender_confirmation?.self_fp ?? route.receiver_confirmation?.peer_fp;
      const receiverFp = route.receiver_confirmation?.self_fp ?? route.sender_confirmation?.peer_fp;
      const nonceHash =
        route.sender_confirmation?.nonce_hash ?? route.receiver_confirmation?.nonce_hash;

      if (senderFp) {
        transcriptWrap.append(
          el('div', 'fp-line', `${STRINGS.routes.senderFpLabel} ${formatHexGroups(senderFp)}`),
        );
      }
      if (receiverFp) {
        transcriptWrap.append(
          el('div', 'fp-line', `${STRINGS.routes.receiverFpLabel} ${formatHexGroups(receiverFp)}`),
        );
      }
      if (nonceHash) {
        transcriptWrap.append(
          el('div', 'fp-line', `${STRINGS.routes.nonceHashLabel} ${shortHex(nonceHash)}`),
        );
      }
      if (cls.status === 'mismatch') {
        transcriptWrap.append(el('div', 'warn-text', STRINGS.routes.mismatchWarning));
      }
      tdTranscript.append(transcriptWrap);

      const tdActions = el('td');
      tdActions.dataset.label = STRINGS.routes.colActions;
      const routeActionsWrap = el('div', 'actions-cell');

      if (cls.canApprove && route.sender_confirmation && route.receiver_confirmation) {
        const sc = route.sender_confirmation;
        const rc = route.receiver_confirmation;
        const approveBtn = el('button', 'btn btn-primary btn-sm', STRINGS.routes.approveButton);
        approveBtn.type = 'button';
        approveBtn.addEventListener('click', () => {
          const confirmed = window.confirm(
            `${STRINGS.routes.confirmApprove}\n\n${STRINGS.routes.senderFpLabel} ${formatHexGroups(sc.self_fp)}\n${STRINGS.routes.receiverFpLabel} ${formatHexGroups(rc.self_fp)}\n${STRINGS.routes.nonceHashLabel} ${shortHex(sc.nonce_hash)}`,
          );
          if (!confirmed) return;
          void this.runAction(async () => {
            const token = this.store.getAccessToken();
            if (!token) return;
            await this.api.approveRoute(token, {
              sender: route.sender,
              receiver: route.receiver,
              nonce_hash: sc.nonce_hash,
              sender_fp: sc.self_fp,
              receiver_fp: rc.self_fp,
            });
            this.setStatus(STRINGS.routes.approveSuccess, 'ok');
            await this.refreshDashboard();
          });
        });
        routeActionsWrap.append(approveBtn);
      }

      if (cls.canCloseWindow) {
        const closeBtn = el('button', 'btn btn-secondary btn-sm', STRINGS.routes.closeWindowButton);
        closeBtn.type = 'button';
        closeBtn.addEventListener('click', () => {
          if (!window.confirm(STRINGS.routes.confirmCloseWindow)) return;
          void this.runAction(async () => {
            const token = this.store.getAccessToken();
            if (!token) return;
            await this.api.closeWindow(token, route.sender, route.receiver);
            this.setStatus(STRINGS.routes.closeWindowSuccess, 'ok');
            await this.refreshDashboard();
          });
        });
        routeActionsWrap.append(closeBtn);
      }

      if (cls.canUnpair) {
        const unpairBtn = el(
          'button',
          'btn btn-danger-outline btn-sm',
          STRINGS.routes.unpairButton,
        );
        unpairBtn.type = 'button';
        unpairBtn.addEventListener('click', () => {
          if (!window.confirm(STRINGS.routes.confirmUnpair)) return;
          void this.runAction(async () => {
            const token = this.store.getAccessToken();
            if (!token) return;
            await this.api.unpair(token, route.sender, route.receiver);
            this.setStatus(STRINGS.routes.unpairSuccess, 'ok');
            await this.refreshDashboard();
          });
        });
        routeActionsWrap.append(unpairBtn);
      }

      tdActions.append(routeActionsWrap);
      tr.append(tdSender, tdReceiver, tdStatus, tdTranscript, tdActions);
      tbody.append(tr);
    }

    table.append(thead, tbody);
    tableWrap.append(table);
    card.append(tableWrap);
    return card;
  }

  private renderAuditCard(): HTMLElement {
    const card = el('section', 'card');
    card.append(
      el('h2', 'card-title', STRINGS.audit.sectionTitle),
      el('p', 'card-hint', STRINGS.audit.sectionHint),
    );

    const entries = this.store.getAuditEntries();
    if (entries.length === 0) {
      card.append(el('p', 'empty-state', STRINGS.audit.empty));
      return card;
    }

    const tableWrap = el('div', 'table-wrap');
    const table = el('table', 'responsive-table');
    const thead = el('thead');
    const headRow = el('tr');
    headRow.append(
      el('th', undefined, STRINGS.audit.colTime),
      el('th', undefined, STRINGS.audit.colAction),
    );
    thead.append(headRow);

    const tbody = el('tbody');
    for (const entry of entries) {
      const tr = el('tr');
      const tdTime = el('td', 'tabular-num', formatTimestamp(entry.at_ms));
      tdTime.dataset.label = STRINGS.audit.colTime;
      tdTime.title = new Date(entry.at_ms).toISOString();

      const tdAction = el('td');
      tdAction.dataset.label = STRINGS.audit.colAction;
      const actionLabel = STRINGS.audit.actions[entry.action] ?? entry.action;
      tdAction.append(makeBadge(actionLabel, 'neutral'));

      tr.append(tdTime, tdAction);
      tbody.append(tr);
    }

    table.append(thead, tbody);
    tableWrap.append(table);
    card.append(tableWrap);
    return card;
  }

  private async copyToClipboard(text: string, successMessage: string): Promise<void> {
    try {
      await navigator.clipboard.writeText(text);
      this.setStatus(successMessage, 'ok');
    } catch {
      this.setStatus(STRINGS.invites.copyFailed, 'error');
    }
  }
}

export type { DeviceRole, InviteRoleChoice };
