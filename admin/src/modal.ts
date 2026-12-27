import { makeSvgIcon, type IconKind } from './icons.js';

export type ConfirmTone = 'primary' | 'danger' | 'warn';

export interface ConfirmDialogOptions {
  title: string;
  body: string;
  confirmLabel: string;
  cancelLabel: string;
  tone: ConfirmTone;
  icon?: IconKind;
  details?: ReadonlyArray<{ label: string; value: string; mono?: boolean }>;
}

/**
 * Accessible native <dialog> confirmation modal that replaces browser window.confirm().
 * Falls back cleanly to window.confirm() only if <dialog>.showModal is unavailable (e.g. non-browser test env).
 */
export function showConfirmDialog(opts: ConfirmDialogOptions): Promise<boolean> {
  if (typeof document === 'undefined' || typeof HTMLDialogElement === 'undefined') {
    return Promise.resolve(false);
  }

  const opener = document.activeElement instanceof HTMLElement ? document.activeElement : null;

  return new Promise<boolean>((resolve) => {
    const dialog = document.createElement('dialog');
    dialog.className = `modal-dialog modal-${opts.tone}`;

    const titleId = `modal-title-${Math.random().toString(36).slice(2, 9)}`;
    const descId = `modal-desc-${Math.random().toString(36).slice(2, 9)}`;
    dialog.setAttribute('aria-labelledby', titleId);
    dialog.setAttribute('aria-describedby', descId);

    const surface = document.createElement('div');
    surface.className = 'modal-surface';

    const head = document.createElement('div');
    head.className = 'modal-head';

    const iconWrap = document.createElement('div');
    iconWrap.className = `modal-icon modal-icon-${opts.tone}`;
    iconWrap.append(
      makeSvgIcon(
        opts.icon ??
          (opts.tone === 'danger' ? 'warn' : opts.tone === 'warn' ? 'clock' : 'fingerprint'),
        'icon-svg icon-md',
      ),
    );

    const titleEl = document.createElement('h3');
    titleEl.id = titleId;
    titleEl.className = 'modal-title';
    titleEl.textContent = opts.title;

    const closeBtn = document.createElement('button');
    closeBtn.type = 'button';
    closeBtn.className = 'modal-close-btn';
    closeBtn.setAttribute('aria-label', opts.cancelLabel);
    closeBtn.append(makeSvgIcon('x', 'icon-svg'));

    head.append(iconWrap, titleEl, closeBtn);

    const bodyEl = document.createElement('p');
    bodyEl.id = descId;
    bodyEl.className = 'modal-body';
    bodyEl.textContent = opts.body;

    surface.append(head, bodyEl);

    if (opts.details && opts.details.length > 0) {
      const list = document.createElement('dl');
      list.className = 'modal-details';
      for (const item of opts.details) {
        const dt = document.createElement('dt');
        dt.textContent = item.label;
        const dd = document.createElement('dd');
        if (item.mono) dd.className = 'mono-text';
        dd.textContent = item.value;
        list.append(dt, dd);
      }
      surface.append(list);
    }

    const actions = document.createElement('div');
    actions.className = 'modal-actions';

    const cancelBtn = document.createElement('button');
    cancelBtn.type = 'button';
    cancelBtn.className = 'btn btn-secondary';
    cancelBtn.textContent = opts.cancelLabel;

    const confirmBtn = document.createElement('button');
    confirmBtn.type = 'button';
    confirmBtn.className = opts.tone === 'danger' ? 'btn btn-danger' : 'btn btn-primary';
    confirmBtn.textContent = opts.confirmLabel;

    actions.append(cancelBtn, confirmBtn);
    surface.append(actions);
    dialog.append(surface);

    let settled = false;
    const finish = (accepted: boolean): void => {
      if (settled) return;
      settled = true;
      if (dialog.open) dialog.close();
      dialog.remove();
      opener?.focus?.();
      resolve(accepted);
    };

    cancelBtn.addEventListener('click', () => finish(false));
    closeBtn.addEventListener('click', () => finish(false));
    confirmBtn.addEventListener('click', () => finish(true));
    dialog.addEventListener('cancel', (e) => {
      e.preventDefault();
      finish(false);
    });
    dialog.addEventListener('click', (e) => {
      if (e.target === dialog) finish(false);
    });

    document.body.append(dialog);
    if (typeof dialog.showModal === 'function') {
      dialog.showModal();
      // For destructive confirmations, focus Cancel first to prevent accidental Enter confirmation.
      if (opts.tone === 'danger') {
        cancelBtn.focus();
      } else {
        confirmBtn.focus();
      }
    } else {
      dialog.setAttribute('open', '');
      cancelBtn.focus();
    }
  });
}
