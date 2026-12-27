import { ApiError, RelayAdminApi } from './api.js';
import { makeAuthTopologySvg, makeBrandMarkSvg } from './brand.js';
import { makeSvgIcon, type IconKind } from './icons.js';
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
  extractSupabaseProjectRef,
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
import { showConfirmDialog } from './modal.js';
import { encodeQrCode, qrSvgPath } from './qr.js';
import { AdminSessionStore, IDLE_TIMEOUT_MS } from './session.js';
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
  Route,
  RouteStatusKind,
  RuntimeConfig,
  WizardDraftConfig,
} from './types.js';

const SVG_NS = 'http://www.w3.org/2000/svg';

type StatusTone = 'info' | 'ok' | 'error';
type BadgeTone = 'neutral' | 'ok' | 'warn' | 'bad';
type ThemeMode = 'dark' | 'light';
type DashboardTab = 'overview' | 'invites' | 'devices' | 'routes' | 'audit';
type DeviceFilter = 'all' | 'active' | 'push_ready' | 'revoked';
type RouteFilter = 'all' | 'active' | 'ready' | 'awaiting_peer' | 'mismatch' | 'revoked_peer';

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

function makeBadge(text: string, tone: BadgeTone, icon?: IconKind): HTMLSpanElement {
  const span = el('span', `badge badge-${tone}`);
  if (icon) span.append(makeSvgIcon(icon, 'icon-svg icon-sm'));
  span.append(document.createTextNode(text));
  return span;
}

function makeBrandLockup(large = false): HTMLDivElement {
  const lockup = el('div', 'brand-lockup');
  lockup.append(makeBrandMarkSvg(large ? 'brand-mark-svg brand-mark-lg' : 'brand-mark-svg', true));
  const wrap = el('div', 'brand-wordmark-wrap');
  const wordmark = el('div', large ? 'brand-wordmark brand-wordmark-lg' : 'brand-wordmark');
  wordmark.setAttribute('translate', 'no');
  wordmark.append(
    el('span', 'brand-wordmark-primary', STRINGS.app.brandPrimary),
    el('span', 'brand-wordmark-accent', STRINGS.app.brandSecondary),
  );
  wrap.append(wordmark, el('span', 'brand-version', STRINGS.app.versionBadge));
  lockup.append(wrap);
  return lockup;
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

function makeQrSvg(payload: string, ariaLabel: string, className = 'qr-svg'): SVGSVGElement {
  const matrix = encodeQrCode(payload);
  const { viewBoxSize, pathData } = qrSvgPath(matrix, 4);
  const svg = document.createElementNS(SVG_NS, 'svg');
  svg.setAttribute('class', className);
  svg.setAttribute('viewBox', `0 0 ${viewBoxSize} ${viewBoxSize}`);
  svg.setAttribute('role', 'img');
  svg.setAttribute('aria-label', ariaLabel);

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
  return svg;
}

function makeLifecycleDots(kind: DeviceLifecycleKind): HTMLDivElement {
  const track = el('div', 'lifecycle-track');
  track.setAttribute('aria-hidden', 'true');
  const stageIndex =
    kind === 'route_active'
      ? 4
      : kind === 'paired'
        ? 3
        : kind === 'push_ready'
          ? 2
          : kind === 'enrolled'
            ? 1
            : 0;
  for (let i = 1; i <= 4; i++) {
    if (i > 1) {
      const conn = el(
        'span',
        kind === 'revoked'
          ? 'lifecycle-connector'
          : i <= stageIndex
            ? 'lifecycle-connector done'
            : 'lifecycle-connector',
      );
      track.append(conn);
    }
    const dotClass =
      kind === 'revoked'
        ? i === 1
          ? 'lifecycle-step-dot revoked'
          : 'lifecycle-step-dot'
        : i <= stageIndex
          ? 'lifecycle-step-dot done'
          : 'lifecycle-step-dot';
    track.append(el('span', dotClass));
  }
  return track;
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
  private activeTab: DashboardTab = 'overview';
  private sidebarOpen = false;
  private theme: ThemeMode = 'dark';

  private deviceFilter: DeviceFilter = 'all';
  private deviceSearch = '';
  private routeFilter: RouteFilter = 'all';
  private auditFilter = 'all';

  private inviteRoleDraft: InviteRoleChoice = 'sender';
  private inviteLabelDraft = '';
  private inviteTtlDraft = String(DEFAULT_INVITE_TTL_MINUTES);

  private diagnosticsRunning = false;
  private wizardDraft: WizardDraftConfig | null = null;
  private wizardRelayDetailsOpen = false;
  private wizardLegacyDetailsOpen = false;

  private statusMessage = '';
  private statusTone: StatusTone = 'info';

  // Live header / sidebar references updated cheaply without re-rendering full DOM
  private idleValueEl: HTMLSpanElement | null = null;
  private idleBarFillEl: HTMLDivElement | null = null;
  private statusBannerEl: HTMLDivElement | null = null;
  private healthPillEl: HTMLDivElement | null = null;
  private instanceDotEl: HTMLSpanElement | null = null;
  private shellEl: HTMLDivElement | null = null;

  constructor(root: HTMLElement, store: AdminSessionStore, api: RelayAdminApi) {
    this.root = root;
    this.store = store;
    this.api = api;
    this.applyTheme('dark');
  }

  setWizardOpen(open: boolean): void {
    this.wizardOpen = open;
    this.sidebarOpen = false;
  }

  isWizardOpen(): boolean {
    return this.wizardOpen;
  }

  private applyTheme(mode: ThemeMode): void {
    this.theme = mode;
    if (typeof document !== 'undefined') {
      document.documentElement.dataset.theme = mode;
      const meta = document.querySelector('meta[name="theme-color"]');
      if (meta) meta.setAttribute('content', mode === 'dark' ? '#07100D' : '#F3F6F4');
    }
  }

  private toggleTheme(): void {
    this.applyTheme(this.theme === 'dark' ? 'light' : 'dark');
    this.render();
  }

  setStatus(message: string, tone: StatusTone = 'info'): void {
    this.statusMessage = message;
    this.statusTone = tone;
    this.syncStatusBanner();
  }

  clearStatus(): void {
    this.statusMessage = '';
    this.syncStatusBanner();
  }

  private syncStatusBanner(): void {
    if (!this.statusBannerEl) return;
    if (!this.statusMessage) {
      this.statusBannerEl.hidden = true;
      this.statusBannerEl.replaceChildren();
      return;
    }
    this.statusBannerEl.hidden = false;
    this.statusBannerEl.className = `status-banner status-${this.statusTone}`;
    const iconKind: IconKind =
      this.statusTone === 'ok' ? 'check-circle' : this.statusTone === 'error' ? 'fail' : 'info';
    const textEl = el('span', 'status-banner-text', this.statusMessage);
    const closeBtn = el('button', 'status-banner-close');
    closeBtn.type = 'button';
    closeBtn.setAttribute('aria-label', STRINGS.app.dismissStatusLabel);
    closeBtn.append(makeSvgIcon('x', 'icon-svg icon-sm'));
    closeBtn.addEventListener('click', () => this.clearStatus());
    this.statusBannerEl.replaceChildren(makeSvgIcon(iconKind, 'icon-svg'), textEl, closeBtn);
  }

  private makeStatusBannerEl(): HTMLDivElement {
    const banner = el('div', 'status-banner');
    banner.setAttribute('role', 'status');
    banner.setAttribute('aria-live', 'polite');
    banner.hidden = true;
    this.statusBannerEl = banner;
    this.syncStatusBanner();
    return banner;
  }

  private syncHealthIndicators(health: HealthState): void {
    if (this.healthPillEl) {
      const dot = el('span', 'health-pill-dot');
      if (!health.checked) {
        this.healthPillEl.className = 'health-pill';
        this.healthPillEl.title = STRINGS.health.checking;
        this.healthPillEl.replaceChildren(
          dot,
          document.createTextNode(STRINGS.app.edgeShortChecking),
        );
      } else if (health.publicHealthOk && health.adminApiOk !== false) {
        this.healthPillEl.className = 'health-pill health-ok';
        this.healthPillEl.title =
          health.adminApiOk === true
            ? STRINGS.health.healthyBoth
            : STRINGS.health.healthyPublicOnly;
        this.healthPillEl.replaceChildren(
          dot,
          document.createTextNode(STRINGS.app.edgeShortHealthy),
        );
      } else if (health.publicHealthCorsBlocked && health.adminApiOk === true) {
        this.healthPillEl.className = 'health-pill health-ok';
        this.healthPillEl.title = STRINGS.health.healthyViaAdminCorsBlocked;
        this.healthPillEl.replaceChildren(
          dot,
          document.createTextNode(STRINGS.app.edgeShortCorsFallback),
        );
      } else {
        this.healthPillEl.className = 'health-pill health-bad';
        this.healthPillEl.title = health.detail
          ? `${STRINGS.health.errorPrefix} ${health.detail}`
          : STRINGS.health.unhealthyAdminFail;
        this.healthPillEl.replaceChildren(dot, document.createTextNode(STRINGS.app.edgeShortError));
      }
    }

    if (this.instanceDotEl) {
      if (!this.store.hasConfig()) {
        this.instanceDotEl.className = 'instance-dot';
      } else if (!health.checked) {
        this.instanceDotEl.className = 'instance-dot instance-dot-warn';
      } else if (
        (health.publicHealthOk && health.adminApiOk !== false) ||
        (health.publicHealthCorsBlocked && health.adminApiOk === true)
      ) {
        this.instanceDotEl.className = 'instance-dot instance-dot-ok';
      } else {
        this.instanceDotEl.className = 'instance-dot instance-dot-bad';
      }
    }
  }

  updateIdleCountdown(): void {
    if (!this.idleValueEl || !this.idleBarFillEl) return;
    if (this.store.getStage() === 'signed_out') return;
    const remainingMs = this.store.getRemainingIdleMs();
    this.idleValueEl.textContent = formatCountdownMs(remainingMs);
    const ratio = Math.max(0, Math.min(1, remainingMs / IDLE_TIMEOUT_MS));
    this.idleBarFillEl.style.transform = `scaleX(${ratio.toFixed(4)})`;

    const level =
      remainingMs <= 45_000 ? 'idle-critical' : remainingMs <= 120_000 ? 'idle-urgent' : '';
    this.idleValueEl.className = level ? `idle-meter-value ${level}` : 'idle-meter-value';
    this.idleBarFillEl.className = level ? `idle-bar-fill ${level}` : 'idle-bar-fill';
  }

  async refreshHealth(adminApiOk: boolean | null): Promise<void> {
    const health = await this.api.probeHealth(adminApiOk);
    this.store.setHealth(health);
    this.syncHealthIndicators(health);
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
      this.syncHealthIndicators(health);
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
    this.inviteLabelDraft = '';
    this.deviceSearch = '';
    this.activeTab = 'overview';
    this.sidebarOpen = false;
    this.root.replaceChildren();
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

  private makeThemeToggleBtn(compact = false): HTMLButtonElement {
    const isDark = this.theme === 'dark';
    const btn = el('button', compact ? 'btn btn-ghost btn-sm btn-icon' : 'btn btn-ghost btn-sm');
    btn.type = 'button';
    btn.setAttribute(
      'aria-label',
      isDark ? STRINGS.app.themeLightLabel : STRINGS.app.themeDarkLabel,
    );
    btn.title = isDark ? STRINGS.app.themeLightLabel : STRINGS.app.themeDarkLabel;
    btn.append(makeSvgIcon(isDark ? 'sun' : 'moon', 'icon-svg icon-sm'));
    if (!compact) {
      btn.append(
        document.createTextNode(isDark ? STRINGS.app.themeLightText : STRINGS.app.themeDarkText),
      );
    }
    btn.addEventListener('click', () => this.toggleTheme());
    return btn;
  }

  private makeCopyButton(
    text: string,
    label: string,
    successNotice: string,
    className = 'btn btn-secondary btn-sm',
    iconOnly = false,
  ): HTMLButtonElement {
    const btn = el('button', className);
    btn.type = 'button';
    if (iconOnly) {
      btn.setAttribute('aria-label', label);
      btn.title = label;
    }
    const icon = makeSvgIcon('copy', 'icon-svg icon-sm');
    btn.append(icon);
    if (!iconOnly) btn.append(el('span', undefined, label));

    btn.addEventListener('click', () => {
      void this.copyToClipboard(text, successNotice).then((ok) => {
        if (!ok) return;
        btn.replaceChildren(makeSvgIcon('check', 'icon-svg icon-sm'));
        if (!iconOnly) btn.append(el('span', undefined, STRINGS.app.copySuccessShort));
        window.setTimeout(() => {
          btn.replaceChildren(makeSvgIcon('copy', 'icon-svg icon-sm'));
          if (!iconOnly) btn.append(el('span', undefined, label));
        }, 1600);
      });
    });
    return btn;
  }

  private makePasswordField(
    labelText: string,
    placeholder: string,
    autocomplete: AutoFill,
  ): [HTMLLabelElement, HTMLInputElement] {
    const lbl = el('label', 'field-label', labelText);
    const wrap = el('div', 'password-wrap');
    const inp = el('input', 'field-input');
    inp.type = 'password';
    inp.autocomplete = autocomplete;
    inp.placeholder = placeholder;
    inp.required = true;
    inp.spellcheck = false;

    const toggle = el('button', 'password-toggle-btn');
    toggle.type = 'button';
    toggle.setAttribute('aria-label', STRINGS.app.showPasswordLabel);
    toggle.setAttribute('aria-pressed', 'false');
    toggle.append(makeSvgIcon('eye', 'icon-svg'));
    toggle.addEventListener('click', () => {
      const showing = inp.type === 'text';
      inp.type = showing ? 'password' : 'text';
      toggle.setAttribute(
        'aria-label',
        showing ? STRINGS.app.showPasswordLabel : STRINGS.app.hidePasswordLabel,
      );
      toggle.setAttribute('aria-pressed', showing ? 'false' : 'true');
      toggle.replaceChildren(makeSvgIcon(showing ? 'eye' : 'eye-off', 'icon-svg'));
    });

    wrap.append(inp, toggle);
    lbl.append(wrap);
    return [lbl, inp];
  }

  render(): void {
    // Clear live refs before building fresh tree
    this.idleValueEl = null;
    this.idleBarFillEl = null;
    this.statusBannerEl = null;
    this.healthPillEl = null;
    this.instanceDotEl = null;
    this.shellEl = null;

    const stage = this.store.getStage();

    if (stage === 'mfa_verify') {
      this.root.replaceChildren(this.renderAuthSplitShell(this.renderMfaVerifyCard(), false));
      return;
    }
    if (stage === 'mfa_enroll') {
      this.root.replaceChildren(this.renderAuthSplitShell(this.renderMfaEnrollCard(), false));
      return;
    }
    if (stage === 'signed_out' && !this.wizardOpen) {
      this.root.replaceChildren(this.renderAuthSplitShell(this.renderSignInCard(), true));
      return;
    }

    this.root.replaceChildren(this.renderWorkspaceShell(stage));
    this.syncHealthIndicators(this.store.getHealth());
    this.updateIdleCountdown();
  }

  /* ── Split-Plane Security Auth Shell (Sign In / TOTP Verify / Enroll) ─── */
  private renderAuthSplitShell(card: HTMLElement, showWizardToggle: boolean): HTMLElement {
    const split = el('div', 'auth-split');

    // Left Architectural Obsidian Identity Plane
    const left = el('aside', 'auth-identity-pane');
    left.append(makeAuthTopologySvg());

    const top = el('div', 'auth-identity-top');
    top.append(makeBrandLockup(true));

    const center = el('div', 'auth-identity-center');
    const heroCopy = el('div');
    heroCopy.append(
      el('h1', 'auth-hero-headline', STRINGS.auth.authHeroHeadline),
      el('p', 'auth-hero-subhead', STRINGS.auth.authHeroSubhead),
    );

    const pillars = el('div', 'pillar-list');
    const pillarItems: Array<[IconKind, string, string]> = [
      ['shield', STRINGS.auth.pillar1Title, STRINGS.auth.pillar1Desc],
      ['fingerprint', STRINGS.auth.pillar2Title, STRINGS.auth.pillar2Desc],
      ['clock', STRINGS.auth.pillar3Title, STRINGS.auth.pillar3Desc],
    ];
    for (const [icon, title, desc] of pillarItems) {
      const row = el('div', 'pillar-row');
      const copy = el('div');
      copy.append(el('strong', 'pillar-title', title), el('p', 'pillar-desc', desc));
      row.append(makeSvgIcon(icon, 'icon-svg icon-md pillar-icon'), copy);
      pillars.append(row);
    }

    center.append(heroCopy, pillars);

    const foot = el('div', 'auth-identity-foot');
    foot.append(el('span', undefined, STRINGS.auth.authFooterNote));

    left.append(top, center, foot);

    // Right Form Plane
    const right = el('main', 'auth-form-pane');
    right.id = 'main-content';

    const topbar = el('div', 'auth-form-topbar');
    const healthPill = el('div', 'health-pill');
    this.healthPillEl = healthPill;
    if (this.store.hasConfig()) {
      this.syncHealthIndicators(this.store.getHealth());
      topbar.append(healthPill);
    }
    if (showWizardToggle) {
      const wizBtn = el('button', 'btn btn-secondary btn-sm');
      wizBtn.type = 'button';
      wizBtn.append(
        makeSvgIcon('wizard', 'icon-svg icon-sm'),
        document.createTextNode(STRINGS.app.setupWizardButton),
      );
      wizBtn.addEventListener('click', () => {
        this.wizardOpen = true;
        this.render();
      });
      topbar.append(wizBtn);
    }
    topbar.append(this.makeThemeToggleBtn(true));

    const centerWrap = el('div', 'auth-form-center');
    const banner = this.makeStatusBannerEl();
    banner.style.margin = '0';
    centerWrap.append(banner, card);

    right.append(topbar, centerWrap);
    split.append(left, right);
    return split;
  }

  private renderSignInCard(): HTMLElement {
    const card = el('section', 'auth-card-surface');

    const head = el('div', 'auth-card-head');
    head.append(
      el('h2', 'auth-card-title', STRINGS.auth.signInTitle),
      el('p', 'card-hint', STRINGS.auth.signInHint),
    );
    card.append(head);

    const cfg = this.store.getConfig();
    const targetBox = el('div', 'target-instance-box');
    const targetTop = el('div', 'target-instance-top');
    targetTop.append(
      el('span', 'instance-chip-label', STRINGS.app.instanceLabel),
      makeBadge(
        this.store.hasConfig() ? STRINGS.auth.instanceReadyBadge : STRINGS.auth.instanceUnsetBadge,
        this.store.hasConfig() ? 'ok' : 'warn',
      ),
    );
    targetBox.append(targetTop);
    targetBox.append(
      el(
        'div',
        this.store.hasConfig() ? 'target-instance-url' : 'target-instance-prose',
        this.store.hasConfig() ? cfg.supabaseUrl : STRINGS.app.configBannerManual,
      ),
    );
    const targetActions = el('div', 'target-instance-actions');
    const editBtn = el('button', 'btn btn-link', STRINGS.app.toggleConfigOverride);
    editBtn.type = 'button';
    editBtn.addEventListener('click', () => {
      this.wizardOpen = true;
      this.render();
    });
    targetActions.append(editBtn);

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
      targetActions.append(forgetBtn);
    }
    targetBox.append(targetActions);
    card.append(targetBox);

    const form = el('form', 'stack-form');
    form.noValidate = true;

    const emailGroup = el('label', 'field-label', STRINGS.auth.emailLabel);
    const emailInput = el('input', 'field-input');
    emailInput.type = 'email';
    emailInput.autocomplete = 'username';
    emailInput.spellcheck = false;
    emailInput.placeholder = STRINGS.auth.emailPlaceholder;
    emailInput.required = true;
    emailGroup.append(emailInput);

    const [passGroup, passInput] = this.makePasswordField(
      STRINGS.auth.passwordLabel,
      STRINGS.auth.passwordPlaceholder,
      'current-password',
    );

    const submitBtn = el('button', 'btn btn-primary btn-block');
    submitBtn.type = 'submit';
    submitBtn.append(
      document.createTextNode(STRINGS.auth.signInButton),
      makeSvgIcon('arrow-right', 'icon-svg'),
    );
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
            this.activeTab = 'overview';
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

  private renderMfaVerifyCard(): HTMLElement {
    const card = el('section', 'auth-card-surface');
    const head = el('div', 'auth-card-head');
    head.append(
      el('h2', 'auth-card-title', STRINGS.auth.mfaVerifyTitle),
      el('p', 'card-hint', STRINGS.auth.mfaVerifyHint),
    );
    card.append(head);

    const factors = this.store.getFactors();
    const factor = factors[0];
    if (!factor) return card;

    const factorBox = el('div', 'target-instance-box');
    const factorRow = el('div', 'target-instance-top');
    factorRow.append(
      el('span', 'instance-chip-label', STRINGS.auth.mfaFactorLabelPrefix),
      makeBadge('TOTP', 'ok', 'lock'),
    );
    factorBox.append(factorRow, el('div', 'target-instance-url', factor.friendlyName ?? factor.id));
    card.append(factorBox);

    const form = el('form', 'stack-form');
    form.noValidate = true;

    const codeGroup = el('label', 'field-label', STRINGS.auth.mfaCodeLabel);
    const codeInput = el('input', 'field-input code-input');
    codeInput.type = 'text';
    codeInput.inputMode = 'numeric';
    codeInput.autocomplete = 'one-time-code';
    codeInput.spellcheck = false;
    codeInput.maxLength = 6;
    codeInput.placeholder = STRINGS.auth.mfaCodePlaceholder;
    codeInput.required = true;
    codeGroup.append(codeInput);

    const actions = el('div', 'button-row');
    const verifyBtn = el('button', 'btn btn-primary btn-block', STRINGS.auth.mfaVerifyButton);
    verifyBtn.type = 'submit';
    const cancelBtn = el('button', 'btn btn-secondary btn-block', STRINGS.auth.mfaCancelButton);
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
          this.activeTab = 'overview';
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

  private renderMfaEnrollCard(): HTMLElement {
    const card = el('section', 'auth-card-surface');
    const head = el('div', 'auth-card-head');
    head.append(
      el('h2', 'auth-card-title', STRINGS.auth.mfaEnrollTitle),
      el('p', 'card-hint', STRINGS.auth.mfaEnrollHint),
    );
    card.append(head);

    const enrollment = this.store.getEnrollment();
    if (!enrollment) return card;

    const qrPlate = el('div', 'qr-plate');
    const qrFrame = el('div', 'qr-frame');
    qrFrame.append(makeQrSvg(enrollment.uri, STRINGS.auth.mfaEnrollTitle, 'qr-svg'));
    qrPlate.append(qrFrame);

    const secretBox = el('div', 'secret-box');
    secretBox.append(
      el('span', 'instance-chip-label', STRINGS.auth.mfaSecretLabel),
      el('code', 'mono-block', formatHexGroups(enrollment.secret, 4).toUpperCase()),
    );

    const helperBtns = el('div', 'button-row');
    helperBtns.append(
      this.makeCopyButton(
        enrollment.secret,
        STRINGS.auth.mfaCopySecret,
        STRINGS.auth.mfaSecretCopied,
      ),
    );

    const regenBtn = el('button', 'btn btn-secondary btn-sm');
    regenBtn.type = 'button';
    regenBtn.append(
      makeSvgIcon('refresh', 'icon-svg icon-sm'),
      document.createTextNode(STRINGS.auth.mfaRegenerate),
    );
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
    helperBtns.append(regenBtn);
    secretBox.append(helperBtns);

    const form = el('form', 'stack-form');
    form.noValidate = true;

    const codeGroup = el('label', 'field-label', STRINGS.auth.mfaCodeLabel);
    const codeInput = el('input', 'field-input code-input');
    codeInput.type = 'text';
    codeInput.inputMode = 'numeric';
    codeInput.autocomplete = 'one-time-code';
    codeInput.spellcheck = false;
    codeInput.maxLength = 6;
    codeInput.placeholder = STRINGS.auth.mfaCodePlaceholder;
    codeInput.required = true;
    codeGroup.append(codeInput);

    const actions = el('div', 'button-row');
    const verifyBtn = el('button', 'btn btn-primary btn-block', STRINGS.auth.mfaEnrollVerifyButton);
    verifyBtn.type = 'submit';
    const cancelBtn = el('button', 'btn btn-secondary btn-block', STRINGS.auth.mfaCancelButton);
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
          this.activeTab = 'overview';
          this.clearStatus();
          await this.refreshDashboard();
        } finally {
          verifyBtn.disabled = false;
        }
      });
    });

    card.append(qrPlate, secretBox, form);
    return card;
  }

  /* ── Enterprise Persistent-Rail Workspace Shell ─────────────────────────── */
  private renderWorkspaceShell(stage: string): HTMLElement {
    const isAuthenticated = stage === 'authenticated';
    const shell = el('div', this.sidebarOpen ? 'app-shell sidebar-open' : 'app-shell');
    this.shellEl = shell;

    const skip = el('a', 'skip-link', STRINGS.app.skipToContent);
    skip.href = '#main-content';
    shell.append(skip);

    const backdrop = el('div', 'sidebar-backdrop');
    backdrop.addEventListener('click', () => {
      this.sidebarOpen = false;
      this.shellEl?.classList.remove('sidebar-open');
    });

    // Left Persistent Navigation Rail
    const sidebar = el('aside', 'sidebar');
    sidebar.setAttribute('aria-label', STRINGS.app.navSectionLabel);

    const sideTop = el('div', 'sidebar-top');
    sideTop.append(makeBrandLockup(false));
    const closeDrawerBtn = el('button', 'btn btn-ghost btn-sm btn-icon sidebar-close-btn');
    closeDrawerBtn.type = 'button';
    closeDrawerBtn.setAttribute('aria-label', STRINGS.app.closeMenuLabel);
    closeDrawerBtn.append(makeSvgIcon('x', 'icon-svg'));
    closeDrawerBtn.addEventListener('click', () => {
      this.sidebarOpen = false;
      this.shellEl?.classList.remove('sidebar-open');
    });
    sideTop.append(closeDrawerBtn);
    sidebar.append(sideTop);

    // Instance Target Chip
    const cfg = this.store.getConfig();
    const ref = extractSupabaseProjectRef(cfg.supabaseUrl);
    const links = buildSupabaseDashboardLinks(cfg.supabaseUrl);
    const chip = el('a', 'instance-chip');
    chip.href = links.home;
    chip.target = '_blank';
    chip.rel = 'noopener noreferrer';
    chip.title = this.store.hasConfig() ? cfg.supabaseUrl : STRINGS.app.instanceNotSet;
    const chipHead = el('div', 'instance-chip-head');
    const dot = el('span', 'instance-dot');
    this.instanceDotEl = dot;
    chipHead.append(el('span', 'instance-chip-label', STRINGS.app.instanceLabel), dot);
    chip.append(
      chipHead,
      el(
        'span',
        'instance-chip-value',
        ref
          ? `ref: ${ref}`
          : this.store.hasConfig()
            ? STRINGS.app.instanceLocalOnly
            : STRINGS.app.instanceNotSet,
      ),
    );
    sidebar.append(chip);

    // Navigation items
    const nav = el('nav', 'sidebar-nav');
    const installations = this.store.getInstallations();
    const routes = this.store.getRoutes();
    const byId = new Map<string, Installation>(installations.map((d) => [d.id, d]));
    const readyCount = routes.filter((r) => classifyRoute(r, byId).status === 'ready').length;
    const mismatchCount = routes.filter((r) => classifyRoute(r, byId).status === 'mismatch').length;
    const attentionCount = readyCount + mismatchCount;

    const makeNavItem = (
      icon: IconKind,
      label: string,
      active: boolean,
      onClick: () => void,
      count?: { value: number; tone?: 'warn' | 'bad' },
    ): HTMLButtonElement => {
      const btn = el('button', active ? 'nav-item nav-item-active' : 'nav-item');
      btn.type = 'button';
      if (active) btn.setAttribute('aria-current', 'page');
      btn.append(makeSvgIcon(icon, 'icon-svg'), el('span', 'nav-item-label', label));
      if (count && count.value > 0) {
        const cls =
          count.tone === 'bad'
            ? 'nav-count nav-count-bad'
            : count.tone === 'warn'
              ? 'nav-count nav-count-warn'
              : 'nav-count';
        btn.append(el('span', cls, String(count.value)));
      }
      btn.addEventListener('click', () => {
        this.sidebarOpen = false;
        onClick();
      });
      return btn;
    };

    if (isAuthenticated) {
      const primaryGroup = el('div', 'nav-group');
      primaryGroup.append(el('div', 'nav-group-label', STRINGS.app.navSectionLabel));
      primaryGroup.append(
        makeNavItem(
          'overview',
          STRINGS.app.navOverview,
          !this.wizardOpen && this.activeTab === 'overview',
          () => {
            this.wizardOpen = false;
            this.activeTab = 'overview';
            this.render();
          },
        ),
        makeNavItem(
          'invite',
          STRINGS.app.navInvites,
          !this.wizardOpen && this.activeTab === 'invites',
          () => {
            this.wizardOpen = false;
            this.activeTab = 'invites';
            this.render();
          },
        ),
        makeNavItem(
          'device',
          STRINGS.app.navDevices,
          !this.wizardOpen && this.activeTab === 'devices',
          () => {
            this.wizardOpen = false;
            this.activeTab = 'devices';
            this.render();
          },
          { value: installations.filter((d) => !d.revoked).length },
        ),
        makeNavItem(
          'route',
          STRINGS.app.navRoutes,
          !this.wizardOpen && this.activeTab === 'routes',
          () => {
            this.wizardOpen = false;
            this.activeTab = 'routes';
            this.render();
          },
          attentionCount > 0
            ? { value: attentionCount, tone: mismatchCount > 0 ? 'bad' : 'warn' }
            : routes.length > 0
              ? { value: routes.length }
              : undefined,
        ),
        makeNavItem(
          'audit',
          STRINGS.app.navAudit,
          !this.wizardOpen && this.activeTab === 'audit',
          () => {
            this.wizardOpen = false;
            this.activeTab = 'audit';
            this.render();
          },
        ),
      );
      nav.append(primaryGroup);
    }

    const cfgGroup = el('div', 'nav-group');
    cfgGroup.append(el('div', 'nav-group-label', STRINGS.app.navConfigLabel));
    cfgGroup.append(
      makeNavItem('wizard', STRINGS.app.setupWizardButton, this.wizardOpen, () => {
        this.wizardOpen = true;
        this.render();
      }),
    );
    if (!isAuthenticated) {
      cfgGroup.append(
        makeNavItem('lock', STRINGS.app.signInNavButton, !this.wizardOpen, () => {
          this.wizardOpen = false;
          this.render();
        }),
      );
    }
    nav.append(cfgGroup);
    sidebar.append(nav);

    // Sidebar Footer (Operator Session Card + Idle Lock Meter + Theme Toggle)
    const footer = el('div', 'sidebar-footer');
    if (isAuthenticated) {
      const claims = this.store.getClaims();
      const who = claims?.email ?? claims?.sub ?? 'operator';
      const opCard = el('div', 'operator-card');

      const opHead = el('div', 'operator-head');
      opHead.append(el('div', 'operator-avatar', who.slice(0, 1).toUpperCase()));
      const opInfo = el('div', 'operator-info');
      const roleRow = el('div', 'operator-role-row');
      roleRow.append(
        el('span', 'operator-role', STRINGS.app.operatorRoleLabel),
        makeBadge(STRINGS.app.aal2Badge, 'ok'),
      );
      const emailEl = el('div', 'operator-email', who);
      emailEl.title = who;
      opInfo.append(roleRow, emailEl);
      opHead.append(opInfo);

      const idleMeter = el('div', 'idle-meter');
      const idleRow = el('div', 'idle-meter-row');
      const idleVal = el(
        'span',
        'idle-meter-value',
        formatCountdownMs(this.store.getRemainingIdleMs()),
      );
      this.idleValueEl = idleVal;
      idleRow.append(el('span', undefined, STRINGS.app.sessionIdleLabel), idleVal);
      const track = el('div', 'idle-bar-track');
      const fill = el('div', 'idle-bar-fill');
      this.idleBarFillEl = fill;
      track.append(fill);
      idleMeter.append(idleRow, track);

      const signOutBtn = el('button', 'btn btn-danger-outline btn-sm btn-block');
      signOutBtn.type = 'button';
      signOutBtn.append(
        makeSvgIcon('logout', 'icon-svg icon-sm'),
        document.createTextNode(STRINGS.app.signOut),
      );
      signOutBtn.addEventListener('click', () => {
        void this.signOutWithMessage(STRINGS.auth.signedOutNotice, 'info');
      });

      opCard.append(opHead, idleMeter, signOutBtn);
      footer.append(opCard);
    }

    const utilRow = el('div', 'sidebar-util-row');
    utilRow.append(this.makeThemeToggleBtn(false));
    footer.append(utilRow);
    sidebar.append(footer);

    // Right Pane (Topbar + Status Banner + Active View)
    const pane = el('div', 'workspace-pane');

    const topbar = el('header', 'topbar');
    const topLeft = el('div', 'topbar-left');
    const menuBtn = el('button', 'btn btn-ghost btn-sm btn-icon mobile-menu-btn');
    menuBtn.type = 'button';
    menuBtn.setAttribute('aria-label', STRINGS.app.openMenuLabel);
    menuBtn.append(makeSvgIcon('menu', 'icon-svg'));
    menuBtn.addEventListener('click', () => {
      this.sidebarOpen = true;
      this.shellEl?.classList.add('sidebar-open');
    });

    const headingMeta = this.getActiveHeadingMeta();
    const headingGroup = el('div', 'page-heading-group');
    headingGroup.append(
      el('h1', 'page-title', headingMeta.title),
      el('p', 'page-subtitle', headingMeta.subtitle),
    );
    topLeft.append(menuBtn, headingGroup);

    const topRight = el('div', 'topbar-right');
    const healthPill = el('div', 'health-pill');
    this.healthPillEl = healthPill;
    topRight.append(healthPill);

    if (isAuthenticated) {
      const fcm = this.store.getFcmConfigured();
      if (fcm === true) {
        topRight.append(makeBadge(STRINGS.app.fcmShortActive, 'ok', 'bell'));
      } else if (fcm === false) {
        topRight.append(makeBadge(STRINGS.app.fcmShortPolling, 'warn', 'warn'));
      }
      const syncedMs = this.store.getLastSyncedMs();
      const stamp = el(
        'span',
        'sync-stamp',
        syncedMs === null
          ? STRINGS.app.notSyncedYet
          : `${STRINGS.app.lastSyncedLabel}: ${formatTimestamp(syncedMs)}`,
      );
      topRight.append(stamp);

      const refreshBtn = el('button', 'btn btn-secondary btn-sm');
      refreshBtn.type = 'button';
      refreshBtn.append(
        makeSvgIcon('refresh', 'icon-svg icon-sm'),
        document.createTextNode(STRINGS.app.refreshAll),
      );
      refreshBtn.addEventListener('click', () => {
        void this.runAction(async () => {
          await this.refreshDashboard();
        });
      });
      topRight.append(refreshBtn);
    }

    topbar.append(topLeft, topRight);

    const main = el('main', 'main-content');
    main.id = 'main-content';
    if (this.wizardOpen) {
      main.append(this.renderSetupWizardView());
    } else {
      main.append(this.renderDashboardTabContent());
    }

    pane.append(topbar, this.makeStatusBannerEl(), main);
    shell.append(backdrop, sidebar, pane);
    return shell;
  }

  private getActiveHeadingMeta(): { title: string; subtitle: string } {
    if (this.wizardOpen) {
      return { title: STRINGS.wizard.title, subtitle: STRINGS.wizard.subtitle };
    }
    switch (this.activeTab) {
      case 'overview':
        return { title: STRINGS.app.navOverview, subtitle: STRINGS.controlPlane.overviewSubtitle };
      case 'invites':
        return {
          title: STRINGS.invites.sectionTitle,
          subtitle: STRINGS.controlPlane.invitesSubtitle,
        };
      case 'devices':
        return {
          title: STRINGS.devices.sectionTitle,
          subtitle: STRINGS.controlPlane.devicesSubtitle,
        };
      case 'routes':
        return {
          title: STRINGS.routes.sectionTitle,
          subtitle: STRINGS.controlPlane.routesSubtitle,
        };
      case 'audit':
        return { title: STRINGS.audit.sectionTitle, subtitle: STRINGS.controlPlane.auditSubtitle };
    }
  }

  private renderDashboardTabContent(): HTMLElement {
    switch (this.activeTab) {
      case 'overview':
        return this.renderOverviewTab();
      case 'invites':
        return this.renderInvitesTab();
      case 'devices':
        return this.renderDevicesTab();
      case 'routes':
        return this.renderRoutesTab();
      case 'audit':
        return this.renderAuditTab();
    }
  }

  /* ── Overview Tab ───────────────────────────────────────────────────────── */
  private renderOverviewTab(): HTMLElement {
    const wrap = el('div', 'view-stack');
    const installations = this.store.getInstallations();
    const routes = this.store.getRoutes();
    const auditEntries = this.store.getAuditEntries();
    const byId = new Map<string, Installation>(installations.map((d) => [d.id, d]));

    const activeRoutesCount = routes.filter(
      (r) => classifyRoute(r, byId).status === 'active',
    ).length;
    const attentionRoutes = routes.filter((r) => {
      const st = classifyRoute(r, byId).status;
      return st === 'ready' || st === 'mismatch';
    });
    const hasMismatch = attentionRoutes.some((r) => classifyRoute(r, byId).status === 'mismatch');
    const activeDevices = installations.filter((d) => !d.revoked);
    const pushReadyCount = activeDevices.filter((d) => d.has_push_token === true).length;
    const fcmState = this.store.getFcmConfigured();

    // Permanent pairing reassurance strip
    const pairingStrip = el('div', 'pairing-strip');
    const stripBody = el('div', 'pairing-strip-body');
    stripBody.append(makeSvgIcon('link', 'icon-svg icon-md pairing-strip-icon'));
    const stripText = el('div');
    stripText.append(
      el('strong', 'pairing-headline', STRINGS.controlPlane.permanentPairingHeadline),
      el('p', 'pairing-detail', STRINGS.controlPlane.permanentPairingDetail),
    );
    stripBody.append(stripText);

    const runDiagBtn = el('button', 'btn btn-secondary btn-sm');
    runDiagBtn.type = 'button';
    runDiagBtn.append(
      makeSvgIcon('check-circle', 'icon-svg icon-sm'),
      document.createTextNode(STRINGS.controlPlane.runDiagnosticsButton),
    );
    runDiagBtn.addEventListener('click', () => {
      this.wizardOpen = true;
      this.render();
      void this.runIntegrationCheck();
    });
    pairingStrip.append(stripBody, runDiagBtn);
    wrap.append(pairingStrip);

    // Single hairline-divided 4-column Operational Metric Strip
    const metrics = el('section', 'metric-strip');
    metrics.setAttribute('aria-label', STRINGS.app.navOverview);

    const addMetric = (
      label: string,
      value: string,
      sub: string,
      tone: '' | 'ok' | 'warn' | 'bad',
      onClick?: () => void,
    ): void => {
      const cell = onClick
        ? el('button', 'metric-cell metric-cell-interactive')
        : el('div', 'metric-cell');
      if (onClick) {
        (cell as HTMLButtonElement).type = 'button';
        cell.addEventListener('click', onClick);
      }
      cell.append(el('span', 'metric-label', label));
      const vRow = el('div', 'metric-value-row');
      vRow.append(el('span', tone ? `metric-value metric-value-${tone}` : 'metric-value', value));
      if (onClick) vRow.append(makeSvgIcon('chevron-right', 'icon-svg icon-sm'));
      cell.append(vRow, el('span', 'metric-sub', sub));
      metrics.append(cell);
    };

    addMetric(
      STRINGS.controlPlane.metricActiveRoutes,
      String(activeRoutesCount),
      STRINGS.controlPlane.metricActiveRoutesSub,
      activeRoutesCount > 0 ? 'ok' : '',
      () => {
        this.activeTab = 'routes';
        this.routeFilter = activeRoutesCount > 0 ? 'active' : 'all';
        this.render();
      },
    );
    addMetric(
      STRINGS.controlPlane.metricPendingRoutes,
      String(attentionRoutes.length),
      hasMismatch
        ? STRINGS.controlPlane.metricMismatchSub
        : STRINGS.controlPlane.metricPendingRoutesSub,
      hasMismatch ? 'bad' : attentionRoutes.length > 0 ? 'warn' : '',
      () => {
        this.activeTab = 'routes';
        this.routeFilter = hasMismatch ? 'mismatch' : attentionRoutes.length > 0 ? 'ready' : 'all';
        this.render();
      },
    );
    addMetric(
      STRINGS.controlPlane.metricPushReady,
      `${pushReadyCount}/${activeDevices.length}`,
      STRINGS.controlPlane.metricPushReadySub,
      activeDevices.length > 0 && pushReadyCount === activeDevices.length
        ? 'ok'
        : activeDevices.length > 0
          ? 'warn'
          : '',
      () => {
        this.activeTab = 'devices';
        this.deviceFilter = 'all';
        this.render();
      },
    );
    addMetric(
      STRINGS.controlPlane.metricFcmWake,
      fcmState === true
        ? STRINGS.controlPlane.metricFcmActiveValue
        : fcmState === false
          ? STRINGS.controlPlane.metricFcmPollingValue
          : STRINGS.controlPlane.metricFcmUnknownValue,
      fcmState === true
        ? STRINGS.controlPlane.metricFcmActiveSub
        : fcmState === false
          ? STRINGS.controlPlane.metricFcmPollingSub
          : STRINGS.controlPlane.metricFcmUnknownSub,
      fcmState === true ? 'ok' : fcmState === false ? 'warn' : '',
    );
    wrap.append(metrics);

    // Prominent Routes Requiring Attention (always surfaced above fold when ready/mismatch!)
    if (attentionRoutes.length > 0) {
      const attPanel = el(
        'section',
        hasMismatch ? 'panel panel-alert-bad' : 'panel panel-alert-warn',
      );
      const attHead = el('div', 'panel-head');
      const attTitleWrap = el('div', 'panel-title-wrap');
      const attTitle = el('h2', 'panel-title');
      attTitle.append(
        makeSvgIcon(hasMismatch ? 'fail' : 'fingerprint', 'icon-svg'),
        document.createTextNode(STRINGS.controlPlane.attentionTitle),
      );
      attTitleWrap.append(attTitle, el('p', 'panel-hint', STRINGS.controlPlane.attentionHint));

      const viewAllBtn = el(
        'button',
        'btn btn-ghost btn-sm',
        STRINGS.controlPlane.viewAllRoutesButton,
      );
      viewAllBtn.type = 'button';
      viewAllBtn.addEventListener('click', () => {
        this.activeTab = 'routes';
        this.routeFilter = 'all';
        this.render();
      });
      attHead.append(attTitleWrap, viewAllBtn);

      const list = el('div', 'route-cards-list');
      for (const route of attentionRoutes) {
        list.append(this.renderRouteVerificationRow(route, byId));
      }
      attPanel.append(attHead, list);
      wrap.append(attPanel);
    }

    // Balanced two-column overview grid
    const grid = el('div', 'overview-grid');

    // Left: Device Fleet Snapshot
    const devPanel = el('section', 'panel');
    const devHead = el('div', 'panel-head');
    const devTitleWrap = el('div', 'panel-title-wrap');
    devTitleWrap.append(el('h2', 'panel-title', STRINGS.controlPlane.recentDevicesTitle));
    const viewDevsBtn = el(
      'button',
      'btn btn-ghost btn-sm',
      STRINGS.controlPlane.viewAllDevicesButton,
    );
    viewDevsBtn.type = 'button';
    viewDevsBtn.addEventListener('click', () => {
      this.activeTab = 'devices';
      this.deviceFilter = 'all';
      this.render();
    });
    devHead.append(devTitleWrap, viewDevsBtn);
    devPanel.append(devHead);

    if (installations.length === 0) {
      devPanel.append(
        this.makeEmptyBlock('device', STRINGS.devices.empty, STRINGS.controlPlane.devicesEmptyHint),
      );
    } else {
      devPanel.append(this.buildDevicesTable(installations.slice(0, 5), routes, true));
    }

    // Right: Quick Invite Launcher + Recent Audit Feed
    const rightCol = el('div', 'view-stack');

    const quickInv = el('section', 'panel');
    const quickBody = el('div', 'panel-body');
    const quickTitle = el('h2', 'panel-title');
    quickTitle.append(
      makeSvgIcon('qr', 'icon-svg'),
      document.createTextNode(STRINGS.controlPlane.quickInviteTitle),
    );
    const openInvBtn = el('button', 'btn btn-primary btn-block');
    openInvBtn.type = 'button';
    openInvBtn.append(
      makeSvgIcon('plus', 'icon-svg'),
      document.createTextNode(STRINGS.controlPlane.openInvitesStudioButton),
    );
    openInvBtn.addEventListener('click', () => {
      this.activeTab = 'invites';
      this.render();
    });
    quickBody.append(
      quickTitle,
      el('p', 'card-hint', STRINGS.controlPlane.quickInviteHint),
      openInvBtn,
    );
    quickInv.append(quickBody);

    const auditPanel = el('section', 'panel');
    const auditHead = el('div', 'panel-head');
    auditHead.append(el('h2', 'panel-title', STRINGS.controlPlane.recentAuditTitle));
    const viewAuditBtn = el(
      'button',
      'btn btn-ghost btn-sm',
      STRINGS.controlPlane.viewAllAuditButton,
    );
    viewAuditBtn.type = 'button';
    viewAuditBtn.addEventListener('click', () => {
      this.activeTab = 'audit';
      this.render();
    });
    auditHead.append(viewAuditBtn);
    auditPanel.append(auditHead);
    if (auditEntries.length === 0) {
      auditPanel.append(
        this.makeEmptyBlock('audit', STRINGS.audit.empty, STRINGS.controlPlane.auditEmptyHint),
      );
    } else {
      auditPanel.append(this.buildAuditTable(auditEntries.slice(0, 5)));
    }

    rightCol.append(quickInv, auditPanel);
    grid.append(devPanel, rightCol);
    wrap.append(grid);
    return wrap;
  }

  /* ── Invites Studio Tab ─────────────────────────────────────────────────── */
  private renderInvitesTab(): HTMLElement {
    const wrap = el('div', 'view-stack');
    const studio = el('div', 'invite-studio-grid');

    // Left: Invite Builder Form
    const formPanel = el('section', 'panel');
    const formHead = el('div', 'panel-head');
    const formTitleWrap = el('div', 'panel-title-wrap');
    formTitleWrap.append(
      el('h2', 'panel-title', STRINGS.invites.sectionTitle),
      el('p', 'panel-hint', STRINGS.invites.sectionHint),
    );
    formHead.append(formTitleWrap);

    const formBody = el('div', 'panel-body');
    const form = el('form', 'stack-form');
    form.noValidate = true;

    // Segmented role picker
    const roleField = el('div', 'field-label');
    roleField.append(el('span', undefined, STRINGS.invites.roleLabel));
    const roleSeg = el('div', 'segmented-control');
    roleSeg.setAttribute('role', 'radiogroup');
    roleSeg.setAttribute('aria-label', STRINGS.invites.roleLabel);

    const roleSelectHidden = el('select', 'sr-only');
    roleSelectHidden.setAttribute('aria-hidden', 'true');
    roleSelectHidden.tabIndex = -1;
    const roleChoices: Array<[InviteRoleChoice, string]> = [
      ['sender', STRINGS.invites.roleBadgeSender],
      ['receiver', STRINGS.invites.roleBadgeReceiver],
      ['both', STRINGS.invites.roleBoth],
    ];
    for (const [val, txt] of roleChoices) {
      const opt = el('option', undefined, txt);
      opt.value = val;
      roleSelectHidden.append(opt);
    }
    roleSelectHidden.value = this.inviteRoleDraft;

    const segButtons = new Map<InviteRoleChoice, HTMLButtonElement>();
    const syncRoleSeg = (next: InviteRoleChoice): void => {
      this.inviteRoleDraft = next;
      roleSelectHidden.value = next;
      for (const [val, b] of segButtons.entries()) {
        const active = val === next;
        b.className = active ? 'segment-btn segment-btn-active' : 'segment-btn';
        b.setAttribute('aria-checked', active ? 'true' : 'false');
      }
    };
    for (const [val, label] of [
      ['sender', STRINGS.invites.roleBadgeSender],
      ['receiver', STRINGS.invites.roleBadgeReceiver],
      ['both', 'Both'],
    ] as Array<[InviteRoleChoice, string]>) {
      const b = el('button', 'segment-btn', label);
      b.type = 'button';
      b.setAttribute('role', 'radio');
      b.addEventListener('click', () => syncRoleSeg(val));
      segButtons.set(val, b);
      roleSeg.append(b);
    }
    syncRoleSeg(this.inviteRoleDraft);
    roleField.append(roleSeg, roleSelectHidden);

    // Device Label with live character counter
    const labelGroup = el('label', 'field-label');
    const labelHead = el('div', 'field-head-row');
    const charCountEl = el(
      'span',
      'char-counter',
      `${[...this.inviteLabelDraft].length}/32 ${STRINGS.controlPlane.charsRemainingUnit}`,
    );
    labelHead.append(el('span', undefined, STRINGS.invites.labelField), charCountEl);
    const labelInput = el('input', 'field-input');
    labelInput.type = 'text';
    labelInput.maxLength = 32;
    labelInput.autocomplete = 'off';
    labelInput.placeholder = STRINGS.invites.labelPlaceholder;
    labelInput.value = this.inviteLabelDraft;
    labelInput.required = true;
    labelInput.addEventListener('input', () => {
      this.inviteLabelDraft = labelInput.value;
      charCountEl.textContent = `${[...labelInput.value].length}/32 ${STRINGS.controlPlane.charsRemainingUnit}`;
    });
    labelGroup.append(labelHead, labelInput);

    // TTL numeric input + quick preset pills
    const ttlGroup = el('label', 'field-label', STRINGS.invites.ttlLabel);
    const ttlInput = el('input', 'field-input mono-input tabular-num');
    ttlInput.type = 'number';
    ttlInput.min = '0';
    ttlInput.max = '525600';
    ttlInput.value = this.inviteTtlDraft;
    ttlInput.required = true;
    ttlGroup.append(ttlInput);

    const presetRow = el('div', 'preset-row');
    presetRow.append(el('span', 'instance-chip-label', STRINGS.invites.ttlPresetsLabel));
    const presetButtonsWrap = el('div', 'preset-buttons');
    const presetButtons = new Map<number, HTMLButtonElement>();

    const syncPresetHighlight = (valStr: string): void => {
      this.inviteTtlDraft = valStr;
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
    presetRow.append(presetButtonsWrap);

    const submitBtn = el('button', 'btn btn-primary btn-block');
    submitBtn.type = 'submit';
    submitBtn.append(
      makeSvgIcon('key', 'icon-svg'),
      document.createTextNode(STRINGS.invites.createButton),
    );

    form.append(roleField, labelGroup, presetRow, ttlGroup, submitBtn);

    form.addEventListener('submit', (e) => {
      e.preventDefault();
      void this.runAction(async () => {
        const parsed = validateInviteInput(this.inviteRoleDraft, labelInput.value, ttlInput.value);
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
              if (err instanceof ApiError && err.status === 401) throw err;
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
            this.inviteLabelDraft = '';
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
            this.inviteLabelDraft = '';
            this.setStatus(STRINGS.invites.createdNotice, 'ok');
            await this.refreshDashboard();
          }
        } finally {
          submitBtn.disabled = false;
        }
      });
    });

    formBody.append(form);
    formPanel.append(formHead, formBody);

    // Right: One-Time QR & Token Studio
    const qrPanel = el(
      'section',
      this.store.getIssuedInvite() ? 'panel invite-reveal-panel' : 'panel',
    );
    const issued = this.store.getIssuedInvite();

    const qrHead = el('div', 'panel-head');
    const qrTitleWrap = el('div', 'panel-title-wrap');
    qrTitleWrap.append(
      el('h2', 'panel-title', issued ? STRINGS.invites.oneTimeTitle : STRINGS.invites.setupQrTitle),
      el(
        'p',
        'panel-hint',
        issued
          ? `${formatInviteRoleBadge(issued.role)} · ${issued.label} · ${formatInviteTtl(issued.ttlMinutes)}`
          : STRINGS.invites.setupQrHint,
      ),
    );
    qrHead.append(qrTitleWrap);
    if (issued) {
      const clearBtn = el('button', 'btn btn-danger-outline btn-sm');
      clearBtn.type = 'button';
      clearBtn.append(
        makeSvgIcon('trash', 'icon-svg icon-sm'),
        document.createTextNode(STRINGS.invites.clearButton),
      );
      clearBtn.addEventListener('click', () => {
        this.store.clearIssuedInvite();
        this.setStatus(STRINGS.invites.clearedNotice, 'info');
        this.render();
      });
      qrHead.append(clearBtn);
    }
    qrPanel.append(qrHead);

    if (!issued) {
      qrPanel.append(
        this.makeEmptyBlock('qr', STRINGS.invites.setupQrTitle, STRINGS.invites.sectionHint),
      );
    } else {
      const qrBody = el('div', 'panel-body');
      const bothPair =
        issued.role === 'both' && issued.senderInvite && issued.receiverInvite
          ? { sender: issued.senderInvite, receiver: issued.receiverInvite }
          : null;

      const bundle = bothPair
        ? buildSetupBundle(this.store.getConfig(), 'both', bothPair)
        : issued.role === 'both'
          ? null
          : buildSetupBundle(this.store.getConfig(), issued.role, issued.invite);

      if (bundle) {
        const plate = el('div', 'qr-plate');
        const frame = el('div', 'qr-frame');
        try {
          frame.append(makeQrSvg(bundle.json, STRINGS.invites.setupQrTitle, 'qr-svg setup-qr-svg'));
          plate.append(frame);
          qrBody.append(plate);
        } catch {
          // Setup link fallback still renders below.
        }
        qrBody.append(
          el('code', 'mono-block setup-link-block', bundle.uri),
          this.makeCopyButton(
            bundle.uri,
            STRINGS.invites.copySetupLinkButton,
            STRINGS.invites.copiedSetupLinkNotice,
            'btn btn-primary btn-block',
          ),
        );
      } else {
        const missingBox = el('div', 'target-instance-box');
        missingBox.append(el('p', 'meta-text', STRINGS.invites.setupQrMissingFirebase));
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
        missingBox.append(openWizBtn);
        qrBody.append(missingBox);
      }

      if (bothPair) {
        const sg = el('div', 'field-label', STRINGS.invites.senderTokenLabel);
        sg.append(el('code', 'mono-block', bothPair.sender));
        const rg = el('div', 'field-label', STRINGS.invites.receiverTokenLabel);
        rg.append(el('code', 'mono-block', bothPair.receiver));
        const copyRow = el('div', 'button-row');
        copyRow.append(
          this.makeCopyButton(
            bothPair.sender,
            STRINGS.invites.copySenderButton,
            STRINGS.invites.copiedSenderNotice,
          ),
          this.makeCopyButton(
            bothPair.receiver,
            STRINGS.invites.copyReceiverButton,
            STRINGS.invites.copiedReceiverNotice,
          ),
        );
        qrBody.append(sg, rg, copyRow);
      } else {
        qrBody.append(
          el('code', 'mono-block', issued.invite),
          this.makeCopyButton(
            issued.invite,
            STRINGS.invites.copyButton,
            STRINGS.invites.copiedNotice,
          ),
        );
      }
      qrPanel.append(qrBody);
    }

    studio.append(formPanel, qrPanel);
    wrap.append(studio);
    return wrap;
  }

  /* ── Devices Tab ────────────────────────────────────────────────────────── */
  private renderDevicesTab(): HTMLElement {
    const wrap = el('div', 'view-stack');
    const panel = el('section', 'panel');
    const installations = this.store.getInstallations();
    const routes = this.store.getRoutes();

    const filterBar = el('div', 'filter-bar');
    const searchWrap = el('div', 'search-wrap');
    searchWrap.append(makeSvgIcon('search', 'icon-svg icon-sm search-wrap-icon'));
    const searchInp = el('input', 'search-input');
    searchInp.type = 'search';
    searchInp.autocomplete = 'off';
    searchInp.placeholder = STRINGS.controlPlane.searchDevicesPlaceholder;
    searchInp.setAttribute('aria-label', STRINGS.controlPlane.searchDevicesPlaceholder);
    searchInp.value = this.deviceSearch;
    searchWrap.append(searchInp);

    const pillsWrap = el('div', 'filter-pills');
    const filters: Array<[DeviceFilter, string]> = [
      ['all', STRINGS.controlPlane.filterAll],
      ['active', STRINGS.controlPlane.filterActive],
      ['push_ready', STRINGS.controlPlane.filterPushReady],
      ['revoked', STRINGS.controlPlane.filterRevoked],
    ];
    for (const [id, lbl] of filters) {
      const btn = el(
        'button',
        this.deviceFilter === id ? 'filter-pill filter-pill-active' : 'filter-pill',
        lbl,
      );
      btn.type = 'button';
      btn.setAttribute('aria-pressed', this.deviceFilter === id ? 'true' : 'false');
      btn.addEventListener('click', () => {
        this.deviceFilter = id;
        this.render();
      });
      pillsWrap.append(btn);
    }
    filterBar.append(searchWrap, pillsWrap);
    panel.append(filterBar);

    const bodySlot = el('div');
    const renderRows = (): void => {
      const q = this.deviceSearch.trim().toLowerCase();
      const filtered = installations.filter((d) => {
        if (this.deviceFilter === 'active' && d.revoked) return false;
        if (this.deviceFilter === 'revoked' && !d.revoked) return false;
        if (this.deviceFilter === 'push_ready' && (d.revoked || d.has_push_token !== true))
          return false;
        if (q && !d.label.toLowerCase().includes(q) && !d.id.toLowerCase().includes(q))
          return false;
        return true;
      });
      if (installations.length === 0) {
        bodySlot.replaceChildren(
          this.makeEmptyBlock(
            'device',
            STRINGS.devices.empty,
            STRINGS.controlPlane.devicesEmptyHint,
          ),
        );
      } else if (filtered.length === 0) {
        bodySlot.replaceChildren(
          this.makeEmptyBlock('search', STRINGS.controlPlane.noFilterMatches, ''),
        );
      } else {
        bodySlot.replaceChildren(this.buildDevicesTable(filtered, routes, false));
      }
    };

    searchInp.addEventListener('input', () => {
      this.deviceSearch = searchInp.value;
      renderRows();
    });
    renderRows();
    panel.append(bodySlot);
    wrap.append(panel);
    return wrap;
  }

  private buildDevicesTable(
    installations: readonly Installation[],
    routes: readonly Route[],
    compact: boolean,
  ): HTMLElement {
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
    const table = el('table', 'data-table');
    const thead = el('thead');
    const headRow = el('tr');
    const cols = compact
      ? [
          STRINGS.devices.colLabel,
          STRINGS.devices.colRole,
          STRINGS.devices.colStatus,
          STRINGS.devices.colLastSeen,
        ]
      : [
          STRINGS.devices.colLabel,
          STRINGS.devices.colId,
          STRINGS.devices.colRole,
          STRINGS.devices.colStatus,
          STRINGS.devices.colLastSeen,
          STRINGS.devices.colActions,
        ];
    for (const col of cols) headRow.append(el('th', undefined, col));
    thead.append(headRow);

    const tbody = el('tbody');
    for (const dev of installations) {
      const tr = el('tr');

      const tdLabel = el('td');
      tdLabel.dataset.label = STRINGS.devices.colLabel;
      tdLabel.append(el('div', 'peer-name', dev.label));
      if (compact) {
        tdLabel.append(el('div', 'mono-sub', shortHex(dev.id)));
      }
      tr.append(tdLabel);

      if (!compact) {
        const tdId = el('td', 'mono-cell');
        tdId.dataset.label = STRINGS.devices.colId;
        tdId.title = dev.id;
        const idWrap = el('div', 'id-copy-wrap');
        idWrap.append(
          el('span', undefined, shortHex(dev.id)),
          this.makeCopyButton(
            dev.id,
            STRINGS.controlPlane.copyIdLabel,
            STRINGS.controlPlane.copiedIdNotice,
            'copy-inline-btn',
            true,
          ),
        );
        tdId.append(idWrap);
        tr.append(tdId);
      }

      const tdRole = el('td');
      tdRole.dataset.label = STRINGS.devices.colRole;
      tdRole.append(makeBadge(dev.role, 'neutral'));
      tr.append(tdRole);

      const tdStatus = el('td');
      tdStatus.dataset.label = STRINGS.devices.colStatus;
      const statusWrap = el('div');
      const badgeRow = el('div', 'badge-row');
      const lifecycle = classifyDeviceLifecycle(dev, routes);
      const [lifeText, lifeTone] = lifecycleBadgeInfo(lifecycle);
      badgeRow.append(makeBadge(lifeText, lifeTone));
      if (!dev.revoked && typeof dev.has_push_token === 'boolean') {
        badgeRow.append(
          makeBadge(
            dev.has_push_token ? STRINGS.devices.pushBadgeReady : STRINGS.devices.pushBadgeMissing,
            dev.has_push_token ? 'ok' : 'warn',
          ),
        );
      }
      statusWrap.append(badgeRow, makeLifecycleDots(lifecycle));
      tdStatus.append(statusWrap);
      tr.append(tdStatus);

      const tdLastSeen = el('td', 'tabular-num meta-text', formatTimestamp(dev.last_seen_ms));
      tdLastSeen.dataset.label = STRINGS.devices.colLastSeen;
      tr.append(tdLastSeen);

      if (!compact) {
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
                void showConfirmDialog({
                  title: STRINGS.controlPlane.modalCloseAllTitle,
                  body: `${STRINGS.devices.confirmCloseAllPrefix} ${activeRoutes.length} ${STRINGS.devices.confirmCloseAllSuffix} “${dev.label}” (${shortHex(dev.id)})?`,
                  confirmLabel: STRINGS.controlPlane.modalConfirmCloseAll,
                  cancelLabel: STRINGS.controlPlane.modalCancel,
                  tone: 'warn',
                  details: [
                    { label: STRINGS.controlPlane.modalDeviceLabel, value: dev.label },
                    {
                      label: STRINGS.controlPlane.modalRoutesAffectedLabel,
                      value: String(activeRoutes.length),
                      mono: true,
                    },
                  ],
                }).then((ok) => {
                  if (!ok) return;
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
              });
              actionsWrap.append(closeAllBtn);
            }
          }

          const revokeBtn = el(
            'button',
            'btn btn-danger-outline btn-sm',
            STRINGS.devices.revokeButton,
          );
          revokeBtn.type = 'button';
          revokeBtn.addEventListener('click', () => {
            void showConfirmDialog({
              title: STRINGS.controlPlane.modalRevokeTitle,
              body: `${STRINGS.devices.confirmRevokePrefix} “${dev.label}”? ${STRINGS.devices.confirmRevokeSuffix}`,
              confirmLabel: STRINGS.controlPlane.modalConfirmRevoke,
              cancelLabel: STRINGS.controlPlane.modalCancel,
              tone: 'danger',
              details: [
                { label: STRINGS.controlPlane.modalDeviceLabel, value: dev.label },
                { label: STRINGS.controlPlane.modalDeviceIdLabel, value: dev.id, mono: true },
              ],
            }).then((ok) => {
              if (!ok) return;
              void this.runAction(async () => {
                const token = this.store.getAccessToken();
                if (!token) return;
                await this.api.revokeInstallation(token, dev.id);
                this.setStatus(STRINGS.devices.revokeSuccess, 'ok');
                await this.refreshDashboard();
              });
            });
          });
          actionsWrap.append(revokeBtn);
        }
        tdActions.append(actionsWrap);
        tr.append(tdActions);
      }

      tbody.append(tr);
    }

    table.append(thead, tbody);
    tableWrap.append(table);
    return tableWrap;
  }

  /* ── Routes & Cryptographic Verification Tab ────────────────────────────── */
  private renderRoutesTab(): HTMLElement {
    const wrap = el('div', 'view-stack');
    const panel = el('section', 'panel');
    const routes = this.store.getRoutes();
    const byId = new Map<string, Installation>(this.store.getInstallations().map((d) => [d.id, d]));

    const filterBar = el('div', 'filter-bar');
    const pillsWrap = el('div', 'filter-pills');
    const filters: Array<[RouteFilter, string]> = [
      ['all', STRINGS.controlPlane.filterAll],
      ['ready', STRINGS.controlPlane.filterReady],
      ['active', STRINGS.controlPlane.filterActive],
      ['awaiting_peer', STRINGS.controlPlane.filterAwaiting],
      ['mismatch', STRINGS.controlPlane.filterMismatch],
      ['revoked_peer', STRINGS.controlPlane.filterRevoked],
    ];
    for (const [id, lbl] of filters) {
      const btn = el(
        'button',
        this.routeFilter === id ? 'filter-pill filter-pill-active' : 'filter-pill',
        lbl,
      );
      btn.type = 'button';
      btn.setAttribute('aria-pressed', this.routeFilter === id ? 'true' : 'false');
      btn.addEventListener('click', () => {
        this.routeFilter = id;
        this.render();
      });
      pillsWrap.append(btn);
    }
    filterBar.append(pillsWrap);
    panel.append(filterBar);

    const filtered = routes.filter((r) => {
      if (this.routeFilter === 'all') return true;
      return classifyRoute(r, byId).status === this.routeFilter;
    });

    if (routes.length === 0) {
      panel.append(
        this.makeEmptyBlock('route', STRINGS.routes.empty, STRINGS.controlPlane.routesEmptyHint),
      );
    } else if (filtered.length === 0) {
      panel.append(this.makeEmptyBlock('search', STRINGS.controlPlane.noFilterMatches, ''));
    } else {
      const list = el('div', 'route-cards-list');
      for (const route of filtered) {
        list.append(this.renderRouteVerificationRow(route, byId));
      }
      panel.append(list);
    }

    wrap.append(panel);
    return wrap;
  }

  private renderRouteVerificationRow(
    route: Route,
    byId: ReadonlyMap<string, Installation>,
  ): HTMLElement {
    const senderDev = byId.get(route.sender);
    const receiverDev = byId.get(route.receiver);
    const cls = classifyRoute(route, byId);
    const row = el('article', 'route-verify-row');

    const statusBadgeInfo = (kind: RouteStatusKind): [string, BadgeTone, IconKind] => {
      switch (kind) {
        case 'active':
          return [STRINGS.routes.statusActive, 'ok', 'check-circle'];
        case 'ready':
          return [STRINGS.routes.statusReady, 'warn', 'clock'];
        case 'awaiting_peer':
          return [STRINGS.routes.statusAwaitingPeer, 'neutral', 'clock'];
        case 'mismatch':
          return [STRINGS.routes.statusMismatch, 'bad', 'fail'];
        case 'revoked_peer':
          return [STRINGS.routes.statusRevokedPeer, 'bad', 'warn'];
        case 'inactive':
          return [STRINGS.routes.statusInactive, 'neutral', 'info'];
      }
    };

    const flowHead = el('div', 'route-flow-head');
    const topology = el('div', 'route-topology');

    const senderPill = el('div', 'endpoint-pill');
    senderPill.append(
      makeSvgIcon('device', 'icon-svg icon-sm'),
      el('span', 'endpoint-name', senderDev ? senderDev.label : shortHex(route.sender)),
      el('span', 'endpoint-role', 'Sender'),
    );

    const bridgeClass =
      cls.status === 'active'
        ? 'route-bridge-line bridge-active'
        : cls.status === 'ready'
          ? 'route-bridge-line bridge-ready'
          : cls.status === 'mismatch'
            ? 'route-bridge-line bridge-mismatch'
            : 'route-bridge-line';
    const bridge = el('span', bridgeClass);
    bridge.append(
      document.createTextNode(STRINGS.controlPlane.routeFlowRelayLabel),
      makeSvgIcon('arrow-right', 'icon-svg icon-sm'),
    );

    const receiverPill = el('div', 'endpoint-pill');
    receiverPill.append(
      makeSvgIcon('device', 'icon-svg icon-sm'),
      el('span', 'endpoint-name', receiverDev ? receiverDev.label : shortHex(route.receiver)),
      el('span', 'endpoint-role', 'Receiver'),
    );

    topology.append(senderPill, bridge, receiverPill);
    const [badgeText, badgeTone, badgeIcon] = statusBadgeInfo(cls.status);
    const headBadges = el('div', 'badge-row');
    if (cls.confirmationsMatch) {
      headBadges.append(makeBadge(STRINGS.controlPlane.matchVerifiedBadge, 'ok', 'shield'));
    }
    headBadges.append(makeBadge(badgeText, badgeTone, badgeIcon));
    flowHead.append(topology, headBadges);
    row.append(flowHead);

    // 3-Column Cryptographic Fingerprint Verification Matrix
    const senderFp = route.sender_confirmation?.self_fp ?? route.receiver_confirmation?.peer_fp;
    const receiverFp = route.receiver_confirmation?.self_fp ?? route.sender_confirmation?.peer_fp;
    const nonceHash =
      route.sender_confirmation?.nonce_hash ?? route.receiver_confirmation?.nonce_hash;

    if (senderFp || receiverFp || nonceHash) {
      const matrix = el('div', 'fp-matrix');

      const sCell = el('div', 'fp-cell');
      const sHead = el('div', 'fp-cell-head');
      sHead.append(
        el('span', 'fp-label', STRINGS.routes.senderFpLabel.replace(':', '')),
        cls.confirmationsMatch
          ? makeBadge(STRINGS.controlPlane.matchBadgeShort, 'ok')
          : makeBadge(
              route.sender_confirmation
                ? STRINGS.routes.senderConfirmedYes
                : STRINGS.routes.senderConfirmedNo,
              route.sender_confirmation ? 'ok' : 'neutral',
            ),
      );
      sCell.append(
        sHead,
        el('div', 'fp-value', senderFp ? formatHexGroups(senderFp).toUpperCase() : '—'),
        el('div', 'fp-peer-meta', shortHex(route.sender)),
      );

      const rCell = el('div', 'fp-cell');
      const rHead = el('div', 'fp-cell-head');
      rHead.append(
        el('span', 'fp-label', STRINGS.routes.receiverFpLabel.replace(':', '')),
        cls.confirmationsMatch
          ? makeBadge(STRINGS.controlPlane.matchBadgeShort, 'ok')
          : makeBadge(
              route.receiver_confirmation
                ? STRINGS.routes.receiverConfirmedYes
                : STRINGS.routes.receiverConfirmedNo,
              route.receiver_confirmation ? 'ok' : 'neutral',
            ),
      );
      rCell.append(
        rHead,
        el('div', 'fp-value', receiverFp ? formatHexGroups(receiverFp).toUpperCase() : '—'),
        el('div', 'fp-peer-meta', shortHex(route.receiver)),
      );

      const nCell = el('div', 'fp-cell');
      const nHead = el('div', 'fp-cell-head');
      nHead.append(
        el('span', 'fp-label', STRINGS.routes.nonceHashLabel.replace(':', '')),
        el('span', 'endpoint-role', 'SHA-256'),
      );
      nCell.append(
        nHead,
        el('div', 'fp-value', nonceHash ? shortHex(nonceHash).toUpperCase() : '—'),
      );

      matrix.append(sCell, rCell, nCell);
      row.append(matrix);
    }

    const footerRow = el('div', 'route-footer-row');
    const noteWrap = el('div');
    if (cls.status === 'mismatch') {
      noteWrap.append(el('span', 'warn-text', STRINGS.routes.mismatchWarning));
    } else {
      noteWrap.append(
        el(
          'span',
          'meta-text mono-text',
          `${shortHex(route.sender)} → ${shortHex(route.receiver)}`,
        ),
      );
    }

    const actions = el('div', 'actions-cell');
    if (cls.canApprove && route.sender_confirmation && route.receiver_confirmation) {
      const sc = route.sender_confirmation;
      const rc = route.receiver_confirmation;
      const approveBtn = el('button', 'btn btn-primary btn-sm');
      approveBtn.type = 'button';
      approveBtn.append(
        makeSvgIcon('check-circle', 'icon-svg icon-sm'),
        document.createTextNode(STRINGS.routes.approveButton),
      );
      approveBtn.addEventListener('click', () => {
        void showConfirmDialog({
          title: STRINGS.controlPlane.modalApproveTitle,
          body: STRINGS.routes.confirmApprove,
          confirmLabel: STRINGS.controlPlane.modalConfirmApprove,
          cancelLabel: STRINGS.controlPlane.modalCancel,
          tone: 'primary',
          icon: 'fingerprint',
          details: [
            {
              label: STRINGS.routes.senderFpLabel.replace(':', ''),
              value: formatHexGroups(sc.self_fp).toUpperCase(),
              mono: true,
            },
            {
              label: STRINGS.routes.receiverFpLabel.replace(':', ''),
              value: formatHexGroups(rc.self_fp).toUpperCase(),
              mono: true,
            },
            {
              label: STRINGS.routes.nonceHashLabel.replace(':', ''),
              value: shortHex(sc.nonce_hash).toUpperCase(),
              mono: true,
            },
          ],
        }).then((ok) => {
          if (!ok) return;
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
      });
      actions.append(approveBtn);
    }

    if (cls.canCloseWindow) {
      const closeBtn = el('button', 'btn btn-secondary btn-sm', STRINGS.routes.closeWindowButton);
      closeBtn.type = 'button';
      closeBtn.addEventListener('click', () => {
        void showConfirmDialog({
          title: STRINGS.controlPlane.modalCloseWindowTitle,
          body: STRINGS.routes.confirmCloseWindow,
          confirmLabel: STRINGS.controlPlane.modalConfirmClose,
          cancelLabel: STRINGS.controlPlane.modalCancel,
          tone: 'warn',
        }).then((ok) => {
          if (!ok) return;
          void this.runAction(async () => {
            const token = this.store.getAccessToken();
            if (!token) return;
            await this.api.closeWindow(token, route.sender, route.receiver);
            this.setStatus(STRINGS.routes.closeWindowSuccess, 'ok');
            await this.refreshDashboard();
          });
        });
      });
      actions.append(closeBtn);
    }

    if (cls.canUnpair) {
      const unpairBtn = el('button', 'btn btn-danger-outline btn-sm', STRINGS.routes.unpairButton);
      unpairBtn.type = 'button';
      unpairBtn.addEventListener('click', () => {
        void showConfirmDialog({
          title: STRINGS.controlPlane.modalUnpairTitle,
          body: STRINGS.routes.confirmUnpair,
          confirmLabel: STRINGS.controlPlane.modalConfirmUnpair,
          cancelLabel: STRINGS.controlPlane.modalCancel,
          tone: 'danger',
        }).then((ok) => {
          if (!ok) return;
          void this.runAction(async () => {
            const token = this.store.getAccessToken();
            if (!token) return;
            await this.api.unpair(token, route.sender, route.receiver);
            this.setStatus(STRINGS.routes.unpairSuccess, 'ok');
            await this.refreshDashboard();
          });
        });
      });
      actions.append(unpairBtn);
    }

    footerRow.append(noteWrap, actions);
    row.append(footerRow);
    return row;
  }

  /* ── Audit Log Tab ──────────────────────────────────────────────────────── */
  private renderAuditTab(): HTMLElement {
    const wrap = el('div', 'view-stack');
    const panel = el('section', 'panel');
    const entries = this.store.getAuditEntries();

    const filterBar = el('div', 'filter-bar');
    const pillsWrap = el('div', 'filter-pills');
    const actionKeys = [
      'all',
      'create-invite',
      'approve-route',
      'close-window',
      'unpair',
      'revoke-installation',
    ];
    for (const key of actionKeys) {
      const label =
        key === 'all' ? STRINGS.controlPlane.auditFilterAll : (STRINGS.audit.actions[key] ?? key);
      const btn = el(
        'button',
        this.auditFilter === key ? 'filter-pill filter-pill-active' : 'filter-pill',
        label,
      );
      btn.type = 'button';
      btn.setAttribute('aria-pressed', this.auditFilter === key ? 'true' : 'false');
      btn.addEventListener('click', () => {
        this.auditFilter = key;
        this.render();
      });
      pillsWrap.append(btn);
    }
    filterBar.append(pillsWrap, el('span', 'meta-text', STRINGS.audit.sectionHint));
    panel.append(filterBar);

    const filtered = entries.filter(
      (e) => this.auditFilter === 'all' || e.action === this.auditFilter,
    );
    if (entries.length === 0) {
      panel.append(
        this.makeEmptyBlock('audit', STRINGS.audit.empty, STRINGS.controlPlane.auditEmptyHint),
      );
    } else if (filtered.length === 0) {
      panel.append(this.makeEmptyBlock('search', STRINGS.controlPlane.noFilterMatches, ''));
    } else {
      panel.append(this.buildAuditTable(filtered));
    }

    wrap.append(panel);
    return wrap;
  }

  private buildAuditTable(entries: ReadonlyArray<{ action: string; at_ms: number }>): HTMLElement {
    const toneFor = (action: string): BadgeTone => {
      if (action === 'approve-route') return 'ok';
      if (action === 'revoke-installation' || action === 'unpair') return 'bad';
      if (action === 'close-window') return 'warn';
      return 'neutral';
    };

    const tableWrap = el('div', 'table-wrap');
    const table = el('table', 'data-table');
    const thead = el('thead');
    const hr = el('tr');
    hr.append(
      el('th', undefined, STRINGS.audit.colTime),
      el('th', undefined, STRINGS.audit.colAction),
    );
    thead.append(hr);

    const tbody = el('tbody');
    for (const entry of entries) {
      const tr = el('tr');
      const tdTime = el('td', 'tabular-num mono-cell', formatTimestamp(entry.at_ms));
      tdTime.dataset.label = STRINGS.audit.colTime;
      tdTime.title = new Date(entry.at_ms).toISOString();

      const tdAction = el('td');
      tdAction.dataset.label = STRINGS.audit.colAction;
      tdAction.append(
        makeBadge(STRINGS.audit.actions[entry.action] ?? entry.action, toneFor(entry.action)),
      );
      tr.append(tdTime, tdAction);
      tbody.append(tr);
    }
    table.append(thead, tbody);
    tableWrap.append(table);
    return tableWrap;
  }

  /* ── 4-Step Asymmetric Setup Wizard ─────────────────────────────────────── */
  private renderSetupWizardView(): HTMLElement {
    const wrap = el('div', 'view-stack');
    const cfg = this.store.getConfig();
    const initialDraft = this.wizardDraft ?? this.configToWizardDraft(cfg);
    let lastObservedSupabaseUrl = initialDraft.supabaseUrl;
    const isAuthenticated = this.store.getStage() === 'authenticated';
    const report = this.store.getDiagnostics();

    // Compute live stepper states
    const step1Done = Boolean(
      validateHttpsProjectUrl(initialDraft.supabaseUrl) &&
      validatePublishableKeyInput(initialDraft.publishableKey).ok,
    );
    const step2Done = Boolean(
      initialDraft.firebase.projectId &&
      initialDraft.firebase.senderId &&
      initialDraft.firebase.apiKey &&
      (initialDraft.firebase.appId ||
        (initialDraft.firebase.senderAppId && initialDraft.firebase.receiverAppId)),
    );
    const hasDiagFail = Boolean(report?.checks.some((c) => c.status === 'fail'));
    const allDiagPass = Boolean(report && report.checks.every((c) => c.status === 'pass'));

    const stepper = el('nav', 'wizard-stepper');
    stepper.setAttribute('aria-label', STRINGS.wizard.stepperLabel);
    const makeStepPill = (
      num: string,
      title: string,
      stateLabel: string,
      stateClass: '' | 'done' | 'active' | 'warn' | 'fail',
      targetId: string,
    ): HTMLButtonElement => {
      const btn = el(
        'button',
        stateClass ? `stepper-item stepper-item-${stateClass}` : 'stepper-item',
      );
      btn.type = 'button';
      const numEl = el('span', 'stepper-num');
      if (stateClass === 'done') numEl.append(makeSvgIcon('check', 'icon-svg icon-sm'));
      else numEl.textContent = num;
      const copy = el('div', 'stepper-copy');
      copy.append(
        el('span', 'stepper-state', `STEP ${num} · ${stateLabel}`),
        el('span', 'stepper-title', title),
      );
      btn.append(numEl, copy);
      btn.addEventListener('click', () => {
        document.getElementById(targetId)?.scrollIntoView({ behavior: 'smooth', block: 'start' });
      });
      return btn;
    };

    stepper.append(
      makeStepPill(
        '1',
        STRINGS.wizard.stepLabelConnection,
        step1Done ? STRINGS.wizard.stepStateDone : STRINGS.wizard.stepStateActive,
        step1Done ? 'done' : 'active',
        'wizard-step-1',
      ),
      makeStepPill(
        '2',
        STRINGS.wizard.stepLabelFirebase,
        step2Done
          ? STRINGS.wizard.stepStateDone
          : step1Done
            ? STRINGS.wizard.stepStateActive
            : STRINGS.wizard.stepStateNext,
        step2Done ? 'done' : step1Done ? 'active' : '',
        'wizard-step-2',
      ),
      makeStepPill(
        '3',
        STRINGS.wizard.stepLabelDeploy,
        step1Done && step2Done ? STRINGS.wizard.stepStateActive : STRINGS.wizard.stepStateNext,
        step1Done && step2Done ? 'active' : '',
        'wizard-step-3',
      ),
      makeStepPill(
        '4',
        STRINGS.wizard.stepLabelVerify,
        hasDiagFail
          ? STRINGS.wizard.stepStateFail
          : allDiagPass
            ? STRINGS.wizard.stepStateDone
            : report
              ? STRINGS.wizard.stepStateWarn
              : STRINGS.wizard.stepStateNext,
        hasDiagFail ? 'fail' : allDiagPass ? 'done' : report ? 'warn' : '',
        'wizard-step-4',
      ),
    );
    const wizardTop = el('div', 'wizard-top-row');
    const actionBar = el('div', 'wizard-top-actions');
    const proceedBtn = el(
      'button',
      'btn btn-primary btn-sm',
      isAuthenticated ? STRINGS.wizard.backToControlPlane : STRINGS.wizard.backToSignIn,
    );
    proceedBtn.type = 'button';
    proceedBtn.addEventListener('click', () => {
      this.wizardOpen = false;
      this.render();
    });
    actionBar.append(proceedBtn);
    if (this.store.hasConfig()) {
      const forgetBtn = el('button', 'btn btn-secondary btn-sm', STRINGS.app.forgetSavedConfig);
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
      actionBar.append(forgetBtn);
    }
    wizardTop.append(stepper, actionBar);
    wrap.append(wizardTop);

    const grid = el('div', 'wizard-grid');
    const leftCol = el('div', 'wizard-steps-col');

    // Step 1: Supabase Connection
    const step1 = el('section', 'panel');
    step1.id = 'wizard-step-1';
    const s1Head = el('div', 'panel-head');
    const s1Copy = el('div', 'panel-title-wrap');
    s1Copy.append(
      el('h2', 'panel-title', STRINGS.wizard.step1Title),
      el('p', 'panel-hint', STRINGS.wizard.step1Hint),
    );
    const initLinks = buildSupabaseDashboardLinks(initialDraft.supabaseUrl);
    const refBadge = makeBadge(
      initLinks.ref
        ? `${STRINGS.wizard.step1RefDetectedPrefix} ${initLinks.ref}`
        : STRINGS.wizard.step1RefPending,
      initLinks.ref ? 'ok' : 'neutral',
    );
    s1Head.append(s1Copy, refBadge);

    const s1Body = el('div', 'panel-body');
    const linksRow = el('div', 'shortcut-bar');
    linksRow.append(el('span', 'shortcut-label', STRINGS.wizard.step1LinksLabel));
    const linkHome = makeExternalAnchor(initLinks.home, STRINGS.wizard.linkSupabaseDashboard);
    const linkApiKeys = makeExternalAnchor(initLinks.apiKeys, STRINGS.wizard.linkSupabaseApiKeys);
    const linkAuthEmail = makeExternalAnchor(
      initLinks.authProviders,
      STRINGS.wizard.linkSupabaseAuthProviders,
    );
    const linkAuthMfa = makeExternalAnchor(initLinks.authMfa, STRINGS.wizard.linkSupabaseAuthMfa);
    linksRow.append(linkHome, linkApiKeys, linkAuthEmail, linkAuthMfa);

    const s1Grid = el('div', 'form-grid-2');
    const urlGroup = el('label', 'field-label', STRINGS.config.supabaseUrlLabel);
    const urlInput = el('input', 'field-input mono-input');
    urlInput.type = 'url';
    urlInput.spellcheck = false;
    urlInput.placeholder = STRINGS.config.supabaseUrlPlaceholder;
    urlInput.value = initialDraft.supabaseUrl;
    urlInput.required = true;
    const urlStatusEl = el('span', 'field-validation');
    urlGroup.append(urlInput, urlStatusEl);

    const keyGroup = el('label', 'field-label', STRINGS.config.publishableKeyLabel);
    const keyInput = el('input', 'field-input mono-input');
    keyInput.type = 'text';
    keyInput.autocomplete = 'off';
    keyInput.spellcheck = false;
    keyInput.placeholder = STRINGS.config.publishableKeyPlaceholder;
    keyInput.value = initialDraft.publishableKey;
    keyInput.required = true;
    const keyStatusEl = el('span', 'field-validation');
    keyGroup.append(keyInput, keyStatusEl);
    s1Grid.append(urlGroup, keyGroup);

    const relayDetails = el('details', 'config-details');
    relayDetails.open = this.wizardRelayDetailsOpen || Boolean(initialDraft.relayUrl);
    relayDetails.addEventListener('toggle', () => {
      this.wizardRelayDetailsOpen = relayDetails.open;
    });
    relayDetails.append(el('summary', undefined, STRINGS.config.relayUrlLabel));
    const relayInput = el('input', 'field-input mono-input');
    relayInput.type = 'url';
    relayInput.spellcheck = false;
    relayInput.placeholder =
      deriveDefaultRelayUrl(initialDraft.supabaseUrl) || STRINGS.config.relayUrlPlaceholder;
    relayInput.value = initialDraft.relayUrl;
    relayDetails.append(relayInput);

    const step1Footer = el('div', 'step-action-row');
    const testHealthBtn = el(
      'button',
      'btn btn-secondary btn-sm',
      STRINGS.wizard.step1TestHealthButton,
    );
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
    s1Body.append(linksRow, s1Grid, relayDetails, step1Footer);
    step1.append(s1Head, s1Body);

    // Step 2: Firebase Config (RAM-only dropzone)
    const step2 = el('section', 'panel');
    step2.id = 'wizard-step-2';
    const s2Head = el('div', 'panel-head');
    const s2Copy = el('div', 'panel-title-wrap');
    s2Copy.append(
      el('h2', 'panel-title', STRINGS.wizard.step2Title),
      el('p', 'panel-hint', STRINGS.wizard.step2Hint),
    );
    s2Head.append(
      s2Copy,
      makeExternalAnchor(
        'https://console.firebase.google.com',
        STRINGS.wizard.linkFirebaseConsole,
        'btn btn-secondary btn-sm',
      ),
    );

    const s2Body = el('div', 'panel-body');
    const dropzone = el('div', 'dropzone');
    dropzone.setAttribute('role', 'region');
    dropzone.setAttribute('aria-label', STRINGS.wizard.dropzoneTitle);
    const dropFileInput = el('input', 'sr-only');
    dropFileInput.type = 'file';
    dropFileInput.accept = '.json,application/json';
    dropFileInput.hidden = true;
    const dropIconWrap = el('div', 'dropzone-icon-wrap');
    dropIconWrap.append(makeSvgIcon('upload', 'icon-svg icon-md'));
    const dropTitle = el('div', 'dropzone-title', STRINGS.wizard.dropzoneTitle);
    const dropHint = el('p', 'meta-text', STRINGS.wizard.dropzoneHint);
    const dropBtn = el('button', 'btn btn-secondary btn-sm', STRINGS.wizard.dropzoneButton);
    dropBtn.type = 'button';
    dropBtn.addEventListener('click', () => dropFileInput.click());
    const dropStatusEl = el('p', 'field-validation');
    dropStatusEl.hidden = true;
    dropzone.append(dropIconWrap, dropTitle, dropHint, dropBtn, dropFileInput, dropStatusEl);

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
    legacyFbDetails.append(el('summary', undefined, STRINGS.config.firebaseLegacyHeading));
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
    s2Body.append(dropzone, fbGrid, legacyFbDetails, step2Actions);
    step2.append(s2Head, s2Body);

    // Step 3: One-Command Deploy CLI Plate
    const step3 = el('section', 'panel');
    step3.id = 'wizard-step-3';
    const s3Head = el('div', 'panel-head');
    const s3Copy = el('div', 'panel-title-wrap');
    s3Copy.append(
      el('h2', 'panel-title', STRINGS.wizard.step3Title),
      el('p', 'panel-hint', STRINGS.wizard.step3Hint),
    );
    s3Head.append(s3Copy);

    const s3Body = el('div', 'panel-body');
    const currentOrigin = getBrowserOrigin();
    const initialCmd = buildSetupWizardCommand(initialDraft.supabaseUrl, currentOrigin);
    const cliPlate = el('div', 'cli-plate');
    const cliHead = el('div', 'cli-plate-head');
    const cliTitle = el('span', 'cli-plate-title');
    cliTitle.append(
      makeSvgIcon('terminal', 'icon-svg icon-sm'),
      document.createTextNode(STRINGS.wizard.cliCommandLabel),
    );
    const cliCodeEl = el('div', 'cli-plate-code', initialCmd);
    const copyCliBtn = el('button', 'btn btn-secondary btn-sm');
    copyCliBtn.type = 'button';
    copyCliBtn.append(
      makeSvgIcon('copy', 'icon-svg icon-sm'),
      el('span', undefined, STRINGS.wizard.copyCommandButton),
    );
    copyCliBtn.addEventListener('click', () => {
      void this.copyToClipboard(
        cliCodeEl.textContent ?? '',
        STRINGS.wizard.copiedCommandNotice,
      ).then((ok) => {
        if (!ok) return;
        copyCliBtn.replaceChildren(
          makeSvgIcon('check', 'icon-svg icon-sm'),
          el('span', undefined, STRINGS.app.copySuccessShort),
        );
        window.setTimeout(() => {
          copyCliBtn.replaceChildren(
            makeSvgIcon('copy', 'icon-svg icon-sm'),
            el('span', undefined, STRINGS.wizard.copyCommandButton),
          );
        }, 1600);
      });
    });
    cliHead.append(cliTitle, copyCliBtn);
    cliPlate.append(cliHead, cliCodeEl);

    const cliBullets = el('ul', 'bullet-list');
    cliBullets.append(
      el('li', undefined, STRINGS.wizard.cliBullet1),
      el('li', undefined, STRINGS.wizard.cliBullet2),
      el('li', undefined, STRINGS.wizard.cliBullet3),
    );
    s3Body.append(cliPlate, el('p', 'meta-text', STRINGS.wizard.cliStepNote), cliBullets);
    step3.append(s3Head, s3Body);

    leftCol.append(step1, step2, step3);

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

    // Right Sticky Column: Step 4 Live Integration Self-Check
    const rightCol = el('div', 'wizard-diag-sticky');
    const step4 = this.renderDiagnosticsCard(() => captureWizardDraft());
    step4.id = 'wizard-step-4';
    rightCol.append(step4);

    // Live reactive bindings (no full DOM replacement while typing!)
    const syncLiveWizardBindings = (persistDraft = true): void => {
      const nextRelay = syncRelayOverrideOnUrlChange(
        lastObservedSupabaseUrl,
        urlInput.value,
        relayInput.value,
      );
      if (nextRelay !== relayInput.value) relayInput.value = nextRelay;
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

      refBadge.className = nextLinks.ref ? 'badge badge-ok' : 'badge badge-neutral';
      refBadge.textContent = nextLinks.ref
        ? `${STRINGS.wizard.step1RefDetectedPrefix} ${nextLinks.ref}`
        : STRINGS.wizard.step1RefPending;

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
      if (keyValidation.ok) {
        keyStatusEl.className = 'field-validation field-validation-ok';
        keyStatusEl.textContent = STRINGS.wizard.step1KeyValid;
      } else if (keyValidation.reason === 'empty' && !persistDraft) {
        keyStatusEl.className = 'field-validation';
        keyStatusEl.textContent = STRINGS.wizard.step1KeyEmpty;
      } else {
        keyStatusEl.className = 'field-validation field-validation-bad';
        keyStatusEl.textContent = keyValidation.error;
      }

      cliCodeEl.textContent = buildSetupWizardCommand(rawUrl, currentOrigin);
      if (persistDraft) captureWizardDraft();
    };
    syncLiveWizardBindings(false);
    urlInput.addEventListener('input', () => syncLiveWizardBindings(true));
    keyInput.addEventListener('input', () => syncLiveWizardBindings(true));
    for (const inp of [relayInput, iProj, iSend, iKey, iUnifiedApp, iSApp, iRApp]) {
      inp.addEventListener('input', () => captureWizardDraft());
    }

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
          this.syncHealthIndicators(health);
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
        dropStatusEl.textContent = `${STRINGS.wizard.firebaseLoadedTitle}: ${parsedFb.projectId}`;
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
        .catch(() => this.setStatus(STRINGS.config.firebaseImportFailed, 'error'));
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
        .catch(() => this.setStatus(STRINGS.config.firebaseImportFailed, 'error'));
    });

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

    grid.append(leftCol, rightCol);
    wrap.append(grid);
    return wrap;
  }

  private renderDiagnosticsCard(getDraftSnapshot?: () => WizardDraftConfig): HTMLElement {
    const card = el('section', 'panel');
    const head = el('div', 'panel-head');
    const headCopy = el('div', 'panel-title-wrap');
    headCopy.append(
      el('h2', 'panel-title', STRINGS.wizard.step4Title),
      el('p', 'panel-hint', STRINGS.wizard.step4Hint),
    );
    head.append(headCopy);

    const body = el('div', 'panel-body');
    const controls = el('div', 'button-row');
    const runBtn = el('button', 'btn btn-primary btn-block');
    runBtn.type = 'button';
    runBtn.disabled = this.diagnosticsRunning;
    runBtn.append(
      makeSvgIcon('radio', 'icon-svg'),
      document.createTextNode(
        this.diagnosticsRunning ? STRINGS.wizard.runningCheckButton : STRINGS.wizard.runCheckButton,
      ),
    );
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
      const signInShortcut = el(
        'button',
        'btn btn-secondary btn-block',
        STRINGS.wizard.goToSignInButton,
      );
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

    body.append(controls);

    const report: IntegrationDiagnosticReport | null = this.store.getDiagnostics();
    if (!report) {
      body.append(el('p', 'empty-state', STRINGS.wizard.checkIdleHint));
      card.append(head, body);
      return card;
    }

    const passCount = report.checks.filter((c) => c.status === 'pass').length;
    const warnCount = report.checks.filter((c) => c.status === 'warn').length;
    const failCount = report.checks.filter((c) => c.status === 'fail').length;
    const pendCount = report.checks.filter((c) => c.status === 'pending').length;

    const summaryStrip = el('div', 'diag-summary-strip');
    summaryStrip.append(
      makeBadge(`${passCount} ${STRINGS.wizard.checksSummaryPassedSuffix}`, 'ok'),
    );
    if (warnCount > 0) {
      summaryStrip.append(
        makeBadge(`${warnCount} ${STRINGS.wizard.checksSummaryWarnSuffix}`, 'warn'),
      );
    }
    if (failCount > 0) {
      summaryStrip.append(
        makeBadge(`${failCount} ${STRINGS.wizard.checksSummaryFailSuffix}`, 'bad'),
      );
    }
    if (pendCount > 0) {
      summaryStrip.append(
        makeBadge(`${pendCount} ${STRINGS.wizard.checksSummaryPendingSuffix}`, 'neutral'),
      );
    }
    body.append(
      summaryStrip,
      el(
        'p',
        'meta-text tabular-num',
        `${STRINGS.wizard.lastCheckedPrefix} ${formatTimestamp(report.checkedAtMs)}`,
      ),
    );

    const list = el('ul', 'diag-list');
    const statusIconMap: Record<DiagnosticStatus, [IconKind, BadgeTone]> = {
      pass: ['check-circle', 'ok'],
      warn: ['warn', 'warn'],
      fail: ['fail', 'bad'],
      pending: ['clock', 'neutral'],
    };

    for (const item of report.checks) {
      const li = el('li', `diag-item diag-${item.status}`);
      const [iconKind, badgeTone] = statusIconMap[item.status];
      const topLine = el('div', 'diag-item-head');
      const labelWrap = el('div', 'diag-label-wrap');
      labelWrap.append(
        makeSvgIcon(iconKind, `icon-svg diag-icon-${item.status}`),
        el('span', 'diag-label', item.label),
      );
      topLine.append(labelWrap, makeBadge(STRINGS.wizard.statusLabels[item.status], badgeTone));
      li.append(topLine, el('p', 'diag-summary', item.summary));
      if (item.detail) li.append(el('p', 'mono-sub', item.detail));
      list.append(li);
    }
    body.append(list);
    card.append(head, body);
    return card;
  }

  private makeEmptyBlock(icon: IconKind, title: string, hint: string): HTMLElement {
    const box = el('div', 'empty-block');
    const iconWrap = el('div', 'empty-icon-wrap');
    iconWrap.append(makeSvgIcon(icon, 'icon-svg icon-md'));
    box.append(iconWrap, el('p', 'empty-title', title));
    if (hint) box.append(el('p', 'empty-state', hint));
    return box;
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

  private async copyToClipboard(text: string, successMessage: string): Promise<boolean> {
    try {
      await navigator.clipboard.writeText(text);
      this.setStatus(successMessage, 'ok');
      return true;
    } catch {
      this.setStatus(STRINGS.invites.copyFailed, 'error');
      return false;
    }
  }
}

export type { DeviceRole, InviteRoleChoice };
