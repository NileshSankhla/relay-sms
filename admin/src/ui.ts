import { ApiError, RelayAdminApi } from './api.js';
import {
  clearSavedPublicConfig,
  deriveDefaultRelayUrl,
  normalizeRelayMountUrl,
  parseGoogleServicesJson,
  savePublicConfig,
} from './instance_store.js';
import {
  classifyRoute,
  formatCountdownMs,
  formatHexGroups,
  formatTimestamp,
  getActiveRoutesForReceiver,
  isValidTotpCode,
  shortHex,
  validateHttpsProjectUrl,
  validateInviteInput,
} from './logic.js';
import { encodeQrCode, qrSvgPath } from './qr.js';
import { AdminSessionStore } from './session.js';
import { buildSetupBundle } from './setup_payload.js';
import { STRINGS } from './strings.js';
import type {
  DeviceRole,
  FirebasePublicConfig,
  HealthState,
  Installation,
  RouteStatusKind,
  RuntimeConfig,
} from './types.js';

const SVG_NS = 'http://www.w3.org/2000/svg';

type StatusTone = 'info' | 'ok' | 'error';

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

function makeBadge(text: string, tone: 'neutral' | 'ok' | 'warn' | 'bad'): HTMLSpanElement {
  return el('span', `badge badge-${tone}`, text);
}

function randomFriendlySuffix(): string {
  const bytes = new Uint8Array(4);
  crypto.getRandomValues(bytes);
  return Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('');
}

export class AdminPanelController {
  private readonly root: HTMLElement;
  private readonly store: AdminSessionStore;
  private readonly api: RelayAdminApi;

  private busy = false;
  private configOverrideOpen = false;
  private statusMessage = '';
  private statusTone: StatusTone = 'info';

  private healthEl!: HTMLDivElement;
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

  private buildShell(): void {
    const shell = el('div', 'shell');

    const header = el('header', 'top-header');
    const brand = el('div', 'brand');
    brand.append(
      el('h1', 'app-title', STRINGS.app.title),
      el('p', 'app-subtitle', STRINGS.app.subtitle),
    );

    const headerControls = el('div', 'header-controls');
    this.healthEl = el('div', 'health-pill', STRINGS.health.checking);
    this.sessionMetaEl = el('div', 'session-meta');
    this.idleTimerEl = el('span', 'idle-badge');
    this.refreshHeaderBtn = el('button', 'btn btn-secondary', STRINGS.app.refreshAll);
    this.refreshHeaderBtn.type = 'button';
    this.refreshHeaderBtn.addEventListener('click', () => {
      void this.runAction(async () => {
        await this.refreshDashboard();
      });
    });

    this.signOutBtn = el('button', 'btn btn-danger-outline', STRINGS.app.signOut);
    this.signOutBtn.type = 'button';
    this.signOutBtn.addEventListener('click', () => {
      void this.signOutWithMessage(STRINGS.auth.signedOutNotice, 'info');
    });

    this.sessionMetaEl.append(this.idleTimerEl, this.refreshHeaderBtn, this.signOutBtn);
    headerControls.append(this.healthEl, this.sessionMetaEl);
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

  async signOutWithMessage(message: string, tone: StatusTone): Promise<void> {
    const token = this.store.getAccessToken();
    this.store.clearSession();
    this.clearMainSensitiveDom();
    await this.api.logoutBestEffort(token);
    this.setStatus(message, tone);
    this.render();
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
    this.store.setDashboardData(registry.installations, registry.routes, audit.entries);
    await this.refreshHealth(true);
    this.render();
  }

  render(): void {
    this.renderStatusBanner();
    this.renderHealth(this.store.getHealth());
    this.updateIdleCountdown();

    const stage = this.store.getStage();
    if (stage === 'signed_out') {
      this.mainContainerEl.replaceChildren(this.renderSignInView());
      return;
    }
    if (stage === 'mfa_verify') {
      this.mainContainerEl.replaceChildren(this.renderMfaVerifyView());
      return;
    }
    if (stage === 'mfa_enroll') {
      this.mainContainerEl.replaceChildren(this.renderMfaEnrollView());
      return;
    }
    this.mainContainerEl.replaceChildren(this.renderDashboardView());
  }

  private renderSignInView(): HTMLElement {
    const card = el('section', 'card auth-card');
    card.append(
      el('h2', 'card-title', STRINGS.auth.signInTitle),
      el('p', 'card-hint', STRINGS.auth.signInHint),
    );

    const cfg = this.store.getConfig();
    const showInputs = !this.store.isPreconfigured() || !this.store.hasConfig() || this.configOverrideOpen;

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
    if (this.store.hasConfig()) {
      const toggleBtn = el(
        'button',
        'btn btn-link',
        this.configOverrideOpen ? STRINGS.app.hideConfigOverride : STRINGS.app.toggleConfigOverride,
      );
      toggleBtn.type = 'button';
      toggleBtn.addEventListener('click', () => {
        this.configOverrideOpen = !this.configOverrideOpen;
        this.render();
      });
      const forgetBtn = el('button', 'btn btn-link', STRINGS.app.forgetSavedConfig);
      forgetBtn.type = 'button';
      forgetBtn.addEventListener('click', () => {
        clearSavedPublicConfig();
        this.store.setConfig({ supabaseUrl: '', publishableKey: '' }, false);
        this.configOverrideOpen = true;
        this.setStatus(STRINGS.app.savedConfigCleared, 'info');
        this.render();
      });
      configInfo.append(toggleBtn, forgetBtn);
    }
    card.append(configInfo);

    const form = el('form', 'stack-form');
    form.noValidate = true;

    let urlInput: HTMLInputElement | null = null;
    let keyInput: HTMLInputElement | null = null;
    let relayInput: HTMLInputElement | null = null;
    let fbProjInput: HTMLInputElement | null = null;
    let fbSenderInput: HTMLInputElement | null = null;
    let fbApiKeyInput: HTMLInputElement | null = null;
    let fbSenderAppInput: HTMLInputElement | null = null;
    let fbReceiverAppInput: HTMLInputElement | null = null;

    if (showInputs) {
      const urlGroup = el('label', 'field-label', STRINGS.config.supabaseUrlLabel);
      urlInput = el('input', 'field-input');
      urlInput.type = 'url';
      urlInput.placeholder = STRINGS.config.supabaseUrlPlaceholder;
      urlInput.value = cfg.supabaseUrl;
      urlInput.required = true;
      urlGroup.append(urlInput);

      const keyGroup = el('label', 'field-label', STRINGS.config.publishableKeyLabel);
      keyInput = el('input', 'field-input');
      keyInput.type = 'text';
      keyInput.placeholder = STRINGS.config.publishableKeyPlaceholder;
      keyInput.value = cfg.publishableKey;
      keyInput.required = true;
      keyInput.autocomplete = 'off';
      keyInput.spellcheck = false;
      keyGroup.append(keyInput);

      const relayGroup = el('label', 'field-label', STRINGS.config.relayUrlLabel);
      relayInput = el('input', 'field-input');
      relayInput.type = 'url';
      relayInput.placeholder = STRINGS.config.relayUrlPlaceholder;
      relayInput.value = cfg.relayUrl ?? (cfg.supabaseUrl ? deriveDefaultRelayUrl(cfg.supabaseUrl) : '');
      relayGroup.append(relayInput);

      const fbBox = el('details', 'config-details');
      fbBox.open = !cfg.firebase?.projectId || !cfg.firebase?.apiKey;
      const fbSummary = el('summary', 'field-label', STRINGS.config.firebaseHeading);
      fbBox.append(fbSummary);

      const fileRow = el('div', 'button-row');
      const fileInput = el('input', 'sr-file-input');
      fileInput.type = 'file';
      fileInput.accept = '.json,application/json';
      fileInput.hidden = true;
      const importBtn = el('button', 'btn btn-secondary', STRINGS.config.firebaseImportButton);
      importBtn.type = 'button';
      importBtn.addEventListener('click', () => fileInput.click());
      fileRow.append(importBtn, fileInput);
      fbBox.append(fileRow);

      const makeField = (labelText: string, val: string): [HTMLLabelElement, HTMLInputElement] => {
        const lbl = el('label', 'field-label', labelText);
        const inp = el('input', 'field-input');
        inp.type = 'text';
        inp.value = val;
        inp.autocomplete = 'off';
        inp.spellcheck = false;
        lbl.append(inp);
        return [lbl, inp];
      };
      const [gProj, iProj] = makeField(STRINGS.config.firebaseProjectIdLabel, cfg.firebase?.projectId ?? '');
      const [gSend, iSend] = makeField(STRINGS.config.firebaseSenderIdLabel, cfg.firebase?.senderId ?? '');
      const [gKey, iKey] = makeField(STRINGS.config.firebaseApiKeyLabel, cfg.firebase?.apiKey ?? '');
      const [gSApp, iSApp] = makeField(STRINGS.config.firebaseSenderAppIdLabel, cfg.firebase?.senderAppId ?? '');
      const [gRApp, iRApp] = makeField(STRINGS.config.firebaseReceiverAppIdLabel, cfg.firebase?.receiverAppId ?? '');
      fbProjInput = iProj;
      fbSenderInput = iSend;
      fbApiKeyInput = iKey;
      fbSenderAppInput = iSApp;
      fbReceiverAppInput = iRApp;
      fbBox.append(gProj, gSend, gKey, gSApp, gRApp);

      fileInput.addEventListener('change', () => {
        const picked = fileInput.files?.[0];
        if (!picked) return;
        void picked
          .text()
          .then((txt) => {
            const parsedFb = parseGoogleServicesJson(txt, {
              projectId: iProj.value.trim(),
              senderId: iSend.value.trim(),
              apiKey: iKey.value.trim(),
              senderAppId: iSApp.value.trim(),
              receiverAppId: iRApp.value.trim(),
            });
            iProj.value = parsedFb.projectId;
            iSend.value = parsedFb.senderId;
            iKey.value = parsedFb.apiKey;
            iSApp.value = parsedFb.senderAppId;
            iRApp.value = parsedFb.receiverAppId;
            this.setStatus(STRINGS.config.firebaseImportLoaded, 'ok');
          })
          .catch(() => {
            this.setStatus(STRINGS.config.firebaseImportFailed, 'error');
          });
      });

      const saveLocalBtn = el('button', 'btn btn-secondary', STRINGS.config.savePublicConfigButton);
      saveLocalBtn.type = 'button';
      saveLocalBtn.addEventListener('click', () => {
        const nextCfg = this.collectInputsConfig(
          urlInput?.value ?? '',
          keyInput?.value ?? '',
          relayInput?.value ?? '',
          {
            projectId: fbProjInput?.value ?? '',
            senderId: fbSenderInput?.value ?? '',
            apiKey: fbApiKeyInput?.value ?? '',
            senderAppId: fbSenderAppInput?.value ?? '',
            receiverAppId: fbReceiverAppInput?.value ?? '',
          },
        );
        if (!nextCfg) return;
        savePublicConfig(nextCfg);
        this.store.setConfig(nextCfg, true);
        this.configOverrideOpen = false;
        this.setStatus(STRINGS.app.savedConfigStored, 'ok');
        this.render();
        void this.refreshHealth(null);
      });

      form.append(urlGroup, keyGroup, relayGroup, fbBox, saveLocalBtn);
    }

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

    form.append(emailGroup, passGroup, submitBtn);

    form.addEventListener('submit', (e) => {
      e.preventDefault();
      void this.runAction(async () => {
        if (urlInput && keyInput) {
          const collected = this.collectInputsConfig(
            urlInput.value,
            keyInput.value,
            relayInput?.value ?? '',
            {
              projectId: fbProjInput?.value ?? '',
              senderId: fbSenderInput?.value ?? '',
              apiKey: fbApiKeyInput?.value ?? '',
              senderAppId: fbSenderAppInput?.value ?? '',
              receiverAppId: fbReceiverAppInput?.value ?? '',
            },
          );
          if (!collected) return;
          savePublicConfig(collected);
          this.store.setConfig(collected, true);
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
        const nextEnroll = await this.api.enrollTotp(
          aal1,
          `relay-admin-${randomFriendlySuffix()}`,
        );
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
          const upgraded = await this.api.challengeAndVerifyTotp(
            aal1,
            enrollment.factorId,
            code,
          );
          this.store.completeAuthentication(upgraded.accessToken, upgraded.claims);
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
    const lastSynced = this.store.getLastSyncedMs();
    const syncedText =
      lastSynced === null
        ? STRINGS.app.notSyncedYet
        : `${STRINGS.app.lastSyncedLabel}: ${formatTimestamp(lastSynced)}`;
    toolbar.append(el('span', 'meta-text', syncedText));
    wrap.append(toolbar);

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

    const form = el('form', 'inline-form');
    form.noValidate = true;

    const roleGroup = el('label', 'field-label', STRINGS.invites.roleLabel);
    const roleSelect = el('select', 'field-input');
    const optSender = el('option', undefined, STRINGS.invites.roleSender);
    optSender.value = 'sender';
    const optReceiver = el('option', undefined, STRINGS.invites.roleReceiver);
    optReceiver.value = 'receiver';
    roleSelect.append(optSender, optReceiver);
    roleGroup.append(roleSelect);

    const labelGroup = el('label', 'field-label', STRINGS.invites.labelField);
    const labelInput = el('input', 'field-input');
    labelInput.type = 'text';
    labelInput.maxLength = 32;
    labelInput.placeholder = STRINGS.invites.labelPlaceholder;
    labelInput.required = true;
    labelGroup.append(labelInput);

    const ttlGroup = el('label', 'field-label', STRINGS.invites.ttlLabel);
    const ttlInput = el('input', 'field-input');
    ttlInput.type = 'number';
    ttlInput.min = '1';
    ttlInput.max = '1440';
    ttlInput.value = '1440';
    ttlInput.required = true;
    ttlGroup.append(ttlInput);

    const submitBtn = el('button', 'btn btn-primary', STRINGS.invites.createButton);
    submitBtn.type = 'submit';

    form.append(roleGroup, labelGroup, ttlGroup, submitBtn);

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
        } finally {
          submitBtn.disabled = false;
        }
      });
    });

    card.append(form);

    const issued = this.store.getIssuedInvite();
    if (issued) {
      const box = el('div', 'invite-reveal');
      box.append(
        el('div', 'invite-reveal-title', STRINGS.invites.oneTimeTitle),
        el(
          'p',
          'meta-text',
          `${issued.role} · ${issued.label} · ${issued.ttlMinutes} ${STRINGS.invites.ttlUnit}`,
        ),
        el('code', 'mono-block', issued.invite),
      );

      const bundle = buildSetupBundle(this.store.getConfig(), issued.role, issued.invite);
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
          bg.setAttribute('width', String(viewBoxSize));
          bg.setAttribute('height', String(viewBoxSize));
          bg.setAttribute('fill', '#ffffff');
          const pathEl = document.createElementNS(SVG_NS, 'path');
          pathEl.setAttribute('d', pathData);
          pathEl.setAttribute('fill', '#000000');
          svg.append(bg, pathEl);
          setupCard.append(svg);
        } catch {
          // Setup link fallback still renders cleanly below.
        }
        setupCard.append(el('code', 'mono-block setup-link-block', bundle.uri));
        box.append(setupCard);
      } else {
        box.append(el('p', 'meta-text', STRINGS.invites.setupQrMissingFirebase));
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
      const copyBtn = el('button', 'btn btn-secondary', STRINGS.invites.copyButton);
      copyBtn.type = 'button';
      copyBtn.addEventListener('click', () => {
        void this.copyToClipboard(issued.invite, STRINGS.invites.copiedNotice);
      });

      const clearBtn = el('button', 'btn btn-danger-outline', STRINGS.invites.clearButton);
      clearBtn.type = 'button';
      clearBtn.addEventListener('click', () => {
        this.store.clearIssuedInvite();
        this.setStatus(STRINGS.invites.clearedNotice, 'info');
        this.render();
      });

      btns.append(copyBtn, clearBtn);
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
  ): RuntimeConfig | null {
    const validOrigin = validateHttpsProjectUrl(supabaseRaw);
    const pubKey = publishableRaw.trim();
    if (!validOrigin) {
      this.setStatus(STRINGS.config.urlRequiredError, 'error');
      return null;
    }
    if (!pubKey) {
      this.setStatus(STRINGS.config.keyRequiredError, 'error');
      return null;
    }
    const relayUrl = relayRaw.trim()
      ? normalizeRelayMountUrl(relayRaw)
      : deriveDefaultRelayUrl(validOrigin);
    if (!relayUrl) {
      this.setStatus(STRINGS.config.urlRequiredError, 'error');
      return null;
    }
    const fb: FirebasePublicConfig = {
      projectId: fbRaw.projectId.trim(),
      senderId: fbRaw.senderId.trim(),
      apiKey: fbRaw.apiKey.trim(),
      senderAppId: fbRaw.senderAppId.trim(),
      receiverAppId: fbRaw.receiverAppId.trim(),
    };
    const out: RuntimeConfig = { supabaseUrl: validOrigin, publishableKey: pubKey, relayUrl };
    if (fb.projectId || fb.senderId || fb.apiKey || fb.senderAppId || fb.receiverAppId) {
      out.firebase = fb;
    }
    return out;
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

      const tdLabel = el('td', undefined, dev.label);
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
      tdStatus.append(
        makeBadge(
          dev.revoked ? STRINGS.devices.statusRevoked : STRINGS.devices.statusActive,
          dev.revoked ? 'bad' : 'ok',
        ),
      );

      const tdLastSeen = el('td', undefined, formatTimestamp(dev.last_seen_ms));
      tdLastSeen.dataset.label = STRINGS.devices.colLastSeen;

      const tdActions = el('td', 'actions-cell');
      tdActions.dataset.label = STRINGS.devices.colActions;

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
            tdActions.append(closeAllBtn);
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
        tdActions.append(revokeBtn);
      }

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

    const byId = new Map<string, Installation>(
      this.store.getInstallations().map((d) => [d.id, d]),
    );

    const statusBadgeInfo = (kind: RouteStatusKind): [string, 'neutral' | 'ok' | 'warn' | 'bad'] => {
      switch (kind) {
        case 'active': return [STRINGS.routes.statusActive, 'ok'];
        case 'ready': return [STRINGS.routes.statusReady, 'warn'];
        case 'awaiting_peer': return [STRINGS.routes.statusAwaitingPeer, 'neutral'];
        case 'mismatch': return [STRINGS.routes.statusMismatch, 'bad'];
        case 'revoked_peer': return [STRINGS.routes.statusRevokedPeer, 'bad'];
        case 'inactive': return [STRINGS.routes.statusInactive, 'neutral'];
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

      const tdTranscript = el('td', 'transcript-cell');
      tdTranscript.dataset.label = STRINGS.routes.colTranscript;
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
      tdTranscript.append(confirmBadges);

      const senderFp = route.sender_confirmation?.self_fp ?? route.receiver_confirmation?.peer_fp;
      const receiverFp = route.receiver_confirmation?.self_fp ?? route.sender_confirmation?.peer_fp;
      const nonceHash = route.sender_confirmation?.nonce_hash ?? route.receiver_confirmation?.nonce_hash;

      if (senderFp) {
        tdTranscript.append(
          el('div', 'fp-line', `${STRINGS.routes.senderFpLabel} ${formatHexGroups(senderFp)}`),
        );
      }
      if (receiverFp) {
        tdTranscript.append(
          el('div', 'fp-line', `${STRINGS.routes.receiverFpLabel} ${formatHexGroups(receiverFp)}`),
        );
      }
      if (nonceHash) {
        tdTranscript.append(
          el('div', 'fp-line', `${STRINGS.routes.nonceHashLabel} ${shortHex(nonceHash)}`),
        );
      }
      if (cls.status === 'mismatch') {
        tdTranscript.append(el('div', 'warn-text', STRINGS.routes.mismatchWarning));
      }

      const tdActions = el('td', 'actions-cell');
      tdActions.dataset.label = STRINGS.routes.colActions;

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
        tdActions.append(approveBtn);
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
        tdActions.append(closeBtn);
      }

      if (cls.canUnpair) {
        const unpairBtn = el('button', 'btn btn-danger-outline btn-sm', STRINGS.routes.unpairButton);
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
        tdActions.append(unpairBtn);
      }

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
      const tdTime = el('td', undefined, formatTimestamp(entry.at_ms));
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

export type { DeviceRole };
