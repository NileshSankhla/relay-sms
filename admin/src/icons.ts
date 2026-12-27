const SVG_NS = 'http://www.w3.org/2000/svg';

export type IconKind =
  | 'overview'
  | 'invite'
  | 'device'
  | 'route'
  | 'audit'
  | 'wizard'
  | 'shield'
  | 'lock'
  | 'check'
  | 'check-circle'
  | 'warn'
  | 'fail'
  | 'clock'
  | 'upload'
  | 'external'
  | 'link'
  | 'copy'
  | 'refresh'
  | 'logout'
  | 'sun'
  | 'moon'
  | 'eye'
  | 'eye-off'
  | 'menu'
  | 'x'
  | 'search'
  | 'arrow-right'
  | 'chevron-right'
  | 'chevron-down'
  | 'terminal'
  | 'qr'
  | 'radio'
  | 'trash'
  | 'plus'
  | 'info'
  | 'fingerprint'
  | 'bell'
  | 'key'
  | 'settings';

function svgEl<K extends keyof SVGElementTagNameMap>(
  tag: K,
  attrs: Record<string, string>,
): SVGElementTagNameMap[K] {
  const node = document.createElementNS(SVG_NS, tag);
  for (const [k, v] of Object.entries(attrs)) {
    node.setAttribute(k, v);
  }
  return node;
}

/**
 * Renders a crisp 16x16 / 20x20 / 24x24 UI icon using a unified 1.65px stroke on a 24x24 grid.
 * Zero emoji or Unicode stand-ins; always marked aria-hidden so buttons/labels own accessible names.
 */
export function makeSvgIcon(kind: IconKind, className = 'icon-svg'): SVGSVGElement {
  const svg = svgEl('svg', {
    viewBox: '0 0 24 24',
    class: className,
    'aria-hidden': 'true',
    fill: 'none',
    stroke: 'currentColor',
    'stroke-width': '1.75',
    'stroke-linecap': 'round',
    'stroke-linejoin': 'round',
  });

  const p = (d: string): void => {
    svg.append(svgEl('path', { d }));
  };
  const c = (cx: number, cy: number, r: number): void => {
    svg.append(svgEl('circle', { cx: String(cx), cy: String(cy), r: String(r) }));
  };
  const r = (x: number, y: number, w: number, h: number, rx = '0'): void => {
    svg.append(
      svgEl('rect', {
        x: String(x),
        y: String(y),
        width: String(w),
        height: String(h),
        rx,
      }),
    );
  };
  const l = (x1: number, y1: number, x2: number, y2: number): void => {
    svg.append(svgEl('line', { x1: String(x1), y1: String(y1), x2: String(x2), y2: String(y2) }));
  };

  switch (kind) {
    case 'overview':
      r(3, 3, 7, 7, '1.5');
      r(14, 3, 7, 7, '1.5');
      r(14, 14, 7, 7, '1.5');
      r(3, 14, 7, 7, '1.5');
      break;
    case 'invite':
      r(3, 5, 18, 14, '2.2');
      p('m3.5 7 7.6 5.2a1.6 1.6 0 0 0 1.8 0L20.5 7');
      break;
    case 'device':
      r(6, 2.5, 12, 19, '2.5');
      l(10, 18, 14, 18);
      break;
    case 'route':
      c(5.5, 12, 2.5);
      c(18.5, 12, 2.5);
      p('M8 12h8');
      p('m13.5 9.5 2.5 2.5-2.5 2.5');
      p('M8.5 7a5.5 5.5 0 0 1 7 0');
      break;
    case 'audit':
      p(
        'M7 3.5h8.5L19 7v13.5a1.5 1.5 0 0 1-1.5 1.5h-10A1.5 1.5 0 0 1 6 20.5V5A1.5 1.5 0 0 1 7.5 3.5Z',
      );
      p('M15 3.5V7.5h4');
      l(9.5, 12, 15.5, 12);
      l(9.5, 16, 13.5, 16);
      break;
    case 'wizard':
      c(12, 12, 9);
      p('m15.8 8.2-2.1 5.5-5.5 2.1 2.1-5.5 5.5-2.1Z');
      break;
    case 'shield':
      p('M12 2.5 19.5 5.5v5.6c0 4.6-3.1 8.4-7.5 9.9-4.4-1.5-7.5-5.3-7.5-9.9V5.5L12 2.5Z');
      p('m9 12.2 2 2 4-4.2');
      break;
    case 'lock':
      r(5, 11, 14, 10, '2.2');
      p('M8 11V7.8a4 4 0 0 1 8 0V11');
      c(12, 15.8, 1);
      break;
    case 'check':
      p('m5 12.5 4.5 4.5L19 7.5');
      break;
    case 'check-circle':
      c(12, 12, 9);
      p('m8.4 12.3 2.5 2.5 4.9-5.1');
      break;
    case 'warn':
      p(
        'M10.4 4.2 3.1 17.5a1.8 1.8 0 0 0 1.6 2.7h14.6a1.8 1.8 0 0 0 1.6-2.7L13.6 4.2a1.8 1.8 0 0 0-3.2 0Z',
      );
      l(12, 9.5, 12, 13.5);
      p('M12 16.8h.01');
      break;
    case 'fail':
      c(12, 12, 9);
      l(9, 9, 15, 15);
      l(15, 9, 9, 15);
      break;
    case 'clock':
      c(12, 12, 9);
      p('M12 7v5.2l3.4 2');
      break;
    case 'upload':
      p('M12 15.5V4');
      p('m7.5 8.5 4.5-4.5 4.5 4.5');
      p('M4 16.5V19a1.5 1.5 0 0 0 1.5 1.5h13A1.5 1.5 0 0 0 20 19v-2.5');
      break;
    case 'external':
      p('M14 4h6v6');
      p('M20 4l-9.5 9.5');
      p('M18 13.5V19a1.5 1.5 0 0 1-1.5 1.5h-11A1.5 1.5 0 0 1 4 19V7.5A1.5 1.5 0 0 1 5.5 6H11');
      break;
    case 'link':
      p('M9.8 14.2 14.2 9.8');
      p('M8.5 10.5 6.4 12.6a3.5 3.5 0 0 0 5 5l2.1-2.1');
      p('m15.5 13.5 2.1-2.1a3.5 3.5 0 0 0-5-5l-2.1 2.1');
      break;
    case 'copy':
      r(9, 9, 11, 11, '2');
      p('M5.5 15H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h8a2 2 0 0 1 2 2v.5');
      break;
    case 'refresh':
      p('M20 12a8 8 0 1 1-2.3-5.6L20 8.8');
      p('M20 4v4.8h-4.8');
      break;
    case 'logout':
      p('M9 20.5H5.5A1.5 1.5 0 0 1 4 19V5a1.5 1.5 0 0 1 1.5-1.5H9');
      p('m15.5 16.5 4.5-4.5-4.5-4.5');
      l(20, 12, 9.5, 12);
      break;
    case 'sun':
      c(12, 12, 4);
      l(12, 2.5, 12, 5);
      l(12, 19, 12, 21.5);
      l(2.5, 12, 5, 12);
      l(19, 12, 21.5, 12);
      l(5.3, 5.3, 7, 7);
      l(17, 17, 18.7, 18.7);
      l(18.7, 5.3, 17, 7);
      l(7, 17, 5.3, 18.7);
      break;
    case 'moon':
      p('M20.2 14.5A8.5 8.5 0 0 1 9.5 3.8a8.5 8.5 0 1 0 10.7 10.7Z');
      break;
    case 'eye':
      p('M2.5 12s3.5-6.5 9.5-6.5 9.5 6.5 9.5 6.5-3.5 6.5-9.5 6.5-9.5-6.5-9.5-6.5Z');
      c(12, 12, 2.7);
      break;
    case 'eye-off':
      p('M10.6 5.6A9.8 9.8 0 0 1 12 5.5c6 0 9.5 6.5 9.5 6.5a16.4 16.4 0 0 1-3.1 3.9');
      p('M6.6 6.6A16.5 16.5 0 0 0 2.5 12s3.5 6.5 9.5 6.5a9.7 9.7 0 0 0 4.3-1');
      p('M9.9 9.9a3 3 0 0 0 4.2 4.2');
      l(3.5, 3.5, 20.5, 20.5);
      break;
    case 'menu':
      l(4, 7, 20, 7);
      l(4, 12, 20, 12);
      l(4, 17, 20, 17);
      break;
    case 'x':
      l(6, 6, 18, 18);
      l(18, 6, 6, 18);
      break;
    case 'search':
      c(11, 11, 6.8);
      l(16, 16, 20.2, 20.2);
      break;
    case 'arrow-right':
      l(4.5, 12, 19, 12);
      p('m13.5 6.5 5.5 5.5-5.5 5.5');
      break;
    case 'chevron-right':
      p('m9 6 6 6-6 6');
      break;
    case 'chevron-down':
      p('m6 9 6 6 6-6');
      break;
    case 'terminal':
      r(3, 4.5, 18, 15, '2.2');
      p('m7.5 10 3 2.2-3 2.2');
      l(12.5, 14.5, 16.5, 14.5);
      break;
    case 'qr':
      r(3.5, 3.5, 6.5, 6.5, '1');
      r(14, 3.5, 6.5, 6.5, '1');
      r(3.5, 14, 6.5, 6.5, '1');
      p('M14 14h2.5v2.5H14zM18 14h2.5v2.5H18zM14 18h2.5v2.5H14zM18 18h2.5v2.5H18z');
      break;
    case 'radio':
      c(12, 12, 2);
      p('M8.5 15.5a5 5 0 0 1 0-7');
      p('M15.5 8.5a5 5 0 0 1 0 7');
      p('M5.6 18.4a9 9 0 0 1 0-12.8');
      p('M18.4 5.6a9 9 0 0 1 0 12.8');
      break;
    case 'trash':
      l(4, 7, 20, 7);
      p('M9.5 7V4.5a1 1 0 0 1 1-1h3a1 1 0 0 1 1 1V7');
      p('M6.5 7 7.3 19a1.5 1.5 0 0 0 1.5 1.4h6.4a1.5 1.5 0 0 0 1.5-1.4L17.5 7');
      l(10.5, 11, 10.5, 16.5);
      l(13.5, 11, 13.5, 16.5);
      break;
    case 'plus':
      l(12, 5, 12, 19);
      l(5, 12, 19, 12);
      break;
    case 'info':
      c(12, 12, 9);
      l(12, 11, 12, 16);
      p('M12 8h.01');
      break;
    case 'fingerprint':
      p('M12 3.5a7.5 7.5 0 0 0-7.5 7.5v2');
      p('M19.5 11a7.5 7.5 0 0 0-3-6');
      p('M8 15.5V11a4 4 0 0 1 8 0v2.5c0 2.5-.8 4.8-2 6.5');
      p('M12 10.5V14c0 2.4-.9 4.5-2.4 6');
      p('M5.5 17.5c.6-1 1-2.5 1-4.5');
      break;
    case 'bell':
      p('M6 16.5v-5a6 6 0 1 1 12 0v5l1.5 2h-15L6 16.5Z');
      p('M10 18.5a2 2 0 0 0 4 0');
      break;
    case 'key':
      c(8, 15, 3.8);
      p('m10.8 12.2 8.7-8.7');
      p('m16 7 2.5 2.5');
      p('m18.5 4.5 2 2');
      break;
    case 'settings':
      c(12, 12, 3);
      p(
        'M19.4 15a1.6 1.6 0 0 0 .3 1.8l.1.1a2 2 0 1 1-2.8 2.8l-.1-.1a1.6 1.6 0 0 0-1.8-.3 1.6 1.6 0 0 0-1 1.5V21a2 2 0 1 1-4 0v-.1a1.6 1.6 0 0 0-1-1.5 1.6 1.6 0 0 0-1.8.3l-.1.1a2 2 0 1 1-2.8-2.8l.1-.1a1.6 1.6 0 0 0 .3-1.8 1.6 1.6 0 0 0-1.5-1H3a2 2 0 1 1 0-4h.1a1.6 1.6 0 0 0 1.5-1 1.6 1.6 0 0 0-.3-1.8l-.1-.1a2 2 0 1 1 2.8-2.8l.1.1a1.6 1.6 0 0 0 1.8.3h.1a1.6 1.6 0 0 0 1-1.5V3a2 2 0 1 1 4 0v.1a1.6 1.6 0 0 0 1 1.5 1.6 1.6 0 0 0 1.8-.3l.1-.1a2 2 0 1 1 2.8 2.8l-.1.1a1.6 1.6 0 0 0-.3 1.8v.1a1.6 1.6 0 0 0 1.5 1H21a2 2 0 1 1 0 4h-.1a1.6 1.6 0 0 0-1.5 1Z',
      );
      break;
  }
  return svg;
}
