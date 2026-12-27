const SVG_NS = 'http://www.w3.org/2000/svg';

// Exact 180-degree symmetric geometry for the Relay SMS "Aperture Bolt" emblem on a 64x64 grid.
const PATH_UPPER_BRACKET =
  'M20.50 12 H38.85 L35.77 19 H20.50 A3.5 3.5 0 0 0 17 22.50 V41.50 A3.5 3.5 0 0 0 20.50 45 H24.33 L21.25 52 H20.50 A10.5 10.5 0 0 1 10 41.50 V22.50 A10.5 10.5 0 0 1 20.50 12 Z';
const PATH_LOWER_BRACKET =
  'M43.50 52 H25.15 L28.23 45 H43.50 A3.5 3.5 0 0 0 47 41.50 V22.50 A3.5 3.5 0 0 0 43.50 19 H39.67 L42.75 12 H43.50 A10.5 10.5 0 0 1 54 22.50 V41.50 A10.5 10.5 0 0 1 43.50 52 Z';
const PATH_BLADE_TOP = 'M35.07 21.5 L21.0 34.0 H29.57 Z';
const PATH_BLADE_BOT = 'M28.93 42.5 L43.0 30.0 H34.43 Z';

function svgNode<K extends keyof SVGElementTagNameMap>(
  tag: K,
  attrs: Record<string, string>,
): SVGElementTagNameMap[K] {
  const el = document.createElementNS(SVG_NS, tag);
  for (const [k, v] of Object.entries(attrs)) {
    el.setAttribute(k, v);
  }
  return el;
}

/**
 * Renders the Relay SMS Aperture Bolt vector emblem using theme-aware CSS classes.
 * Always sharp from 16px favicon to 64px+ identity plates with zero network requests.
 */
export function makeBrandMarkSvg(className = 'brand-mark-svg', includeTile = true): SVGSVGElement {
  const svg = svgNode('svg', {
    viewBox: '0 0 64 64',
    class: className,
    'aria-hidden': 'true',
    focusable: 'false',
  });

  if (includeTile) {
    svg.append(
      svgNode('rect', { width: '64', height: '64', rx: '15', class: 'brand-tile-bg' }),
      svgNode('rect', {
        x: '0.85',
        y: '0.85',
        width: '62.3',
        height: '62.3',
        rx: '14.15',
        fill: 'none',
        class: 'brand-tile-stroke',
        'stroke-width': '1.7',
      }),
    );
  }

  svg.append(
    svgNode('path', { d: PATH_UPPER_BRACKET, class: 'brand-glyph-ink' }),
    svgNode('path', { d: PATH_LOWER_BRACKET, class: 'brand-glyph-ink' }),
    svgNode('path', { d: PATH_BLADE_TOP, class: 'brand-glyph-ink' }),
    svgNode('path', { d: PATH_BLADE_BOT, class: 'brand-glyph-accent' }),
  );
  return svg;
}

/**
 * Subtle geometric architectural relay trace used strictly as a quiet low-contrast background
 * on the left split-plane identity panel of the Auth screen (zero neon, zero clutter).
 */
export function makeAuthTopologySvg(): SVGSVGElement {
  const svg = svgNode('svg', {
    viewBox: '0 0 640 900',
    class: 'auth-topology-svg',
    preserveAspectRatio: 'xMidYMid slice',
    'aria-hidden': 'true',
    focusable: 'false',
  });

  // Subtle blueprint grid lines
  const grid = svgNode('g', { class: 'topo-grid', 'stroke-width': '1', fill: 'none' });
  for (let x = 80; x < 640; x += 80) {
    grid.append(svgNode('line', { x1: String(x), y1: '0', x2: String(x), y2: '900' }));
  }
  for (let y = 90; y < 900; y += 90) {
    grid.append(svgNode('line', { x1: '0', y1: String(y), x2: '640', y2: String(y) }));
  }
  svg.append(grid);

  // Abstract precision relay bridge path framing the right/lower edge so headline stays completely clear
  const trace = svgNode('g', { fill: 'none', 'stroke-linecap': 'round' });
  trace.append(
    svgNode('path', {
      d: 'M -20 720 H 240 V 630 H 480 V 180 H 560 V 90 H 660',
      class: 'topo-trace',
      'stroke-width': '1.5',
    }),
    svgNode('path', {
      d: 'M 400 900 V 720 H 560 V 360 H 660',
      class: 'topo-trace-muted',
      'stroke-width': '1',
      'stroke-dasharray': '4 6',
    }),
    svgNode('circle', { cx: '240', cy: '720', r: '4', class: 'topo-node' }),
    svgNode('circle', {
      cx: '480',
      cy: '630',
      r: '6',
      class: 'topo-node-ring',
      'stroke-width': '1.5',
    }),
    svgNode('circle', { cx: '480', cy: '180', r: '4', class: 'topo-node-accent' }),
    svgNode('circle', {
      cx: '560',
      cy: '90',
      r: '6',
      class: 'topo-node-ring',
      'stroke-width': '1.5',
    }),
  );
  svg.append(trace);

  return svg;
}
