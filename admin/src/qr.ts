export interface QrMatrix {
  version: number;
  size: number;
  modules: Uint8Array; // 1 = dark, 0 = light, row-major
}

interface VersionSpec {
  version: number;
  totalBytes: number;
  eccPerBlock: number;
  g1Blocks: number;
  g1Data: number;
  g2Blocks: number;
  g2Data: number;
  alignments: readonly number[];
}

// ISO/IEC 18004 EC Level M specifications for Versions 1..25
const VERSION_SPECS_M: readonly VersionSpec[] = [
  {
    version: 1,
    totalBytes: 26,
    eccPerBlock: 10,
    g1Blocks: 1,
    g1Data: 16,
    g2Blocks: 0,
    g2Data: 0,
    alignments: [],
  },
  {
    version: 2,
    totalBytes: 44,
    eccPerBlock: 16,
    g1Blocks: 1,
    g1Data: 28,
    g2Blocks: 0,
    g2Data: 0,
    alignments: [6, 18],
  },
  {
    version: 3,
    totalBytes: 70,
    eccPerBlock: 26,
    g1Blocks: 1,
    g1Data: 44,
    g2Blocks: 0,
    g2Data: 0,
    alignments: [6, 22],
  },
  {
    version: 4,
    totalBytes: 100,
    eccPerBlock: 18,
    g1Blocks: 2,
    g1Data: 32,
    g2Blocks: 0,
    g2Data: 0,
    alignments: [6, 26],
  },
  {
    version: 5,
    totalBytes: 134,
    eccPerBlock: 24,
    g1Blocks: 2,
    g1Data: 43,
    g2Blocks: 0,
    g2Data: 0,
    alignments: [6, 30],
  },
  {
    version: 6,
    totalBytes: 172,
    eccPerBlock: 16,
    g1Blocks: 4,
    g1Data: 27,
    g2Blocks: 0,
    g2Data: 0,
    alignments: [6, 34],
  },
  {
    version: 7,
    totalBytes: 196,
    eccPerBlock: 18,
    g1Blocks: 4,
    g1Data: 31,
    g2Blocks: 0,
    g2Data: 0,
    alignments: [6, 22, 38],
  },
  {
    version: 8,
    totalBytes: 242,
    eccPerBlock: 22,
    g1Blocks: 2,
    g1Data: 38,
    g2Blocks: 2,
    g2Data: 39,
    alignments: [6, 24, 42],
  },
  {
    version: 9,
    totalBytes: 292,
    eccPerBlock: 22,
    g1Blocks: 3,
    g1Data: 36,
    g2Blocks: 2,
    g2Data: 37,
    alignments: [6, 26, 46],
  },
  {
    version: 10,
    totalBytes: 346,
    eccPerBlock: 26,
    g1Blocks: 4,
    g1Data: 43,
    g2Blocks: 1,
    g2Data: 44,
    alignments: [6, 28, 50],
  },
  {
    version: 11,
    totalBytes: 404,
    eccPerBlock: 30,
    g1Blocks: 1,
    g1Data: 50,
    g2Blocks: 4,
    g2Data: 51,
    alignments: [6, 30, 54],
  },
  {
    version: 12,
    totalBytes: 466,
    eccPerBlock: 22,
    g1Blocks: 6,
    g1Data: 36,
    g2Blocks: 2,
    g2Data: 37,
    alignments: [6, 32, 58],
  },
  {
    version: 13,
    totalBytes: 532,
    eccPerBlock: 22,
    g1Blocks: 8,
    g1Data: 37,
    g2Blocks: 1,
    g2Data: 38,
    alignments: [6, 34, 62],
  },
  {
    version: 14,
    totalBytes: 581,
    eccPerBlock: 24,
    g1Blocks: 4,
    g1Data: 40,
    g2Blocks: 5,
    g2Data: 41,
    alignments: [6, 26, 46, 66],
  },
  {
    version: 15,
    totalBytes: 655,
    eccPerBlock: 24,
    g1Blocks: 5,
    g1Data: 41,
    g2Blocks: 5,
    g2Data: 42,
    alignments: [6, 26, 48, 70],
  },
  {
    version: 16,
    totalBytes: 733,
    eccPerBlock: 28,
    g1Blocks: 7,
    g1Data: 45,
    g2Blocks: 3,
    g2Data: 46,
    alignments: [6, 26, 50, 74],
  },
  {
    version: 17,
    totalBytes: 815,
    eccPerBlock: 28,
    g1Blocks: 10,
    g1Data: 46,
    g2Blocks: 1,
    g2Data: 47,
    alignments: [6, 30, 54, 78],
  },
  {
    version: 18,
    totalBytes: 901,
    eccPerBlock: 26,
    g1Blocks: 9,
    g1Data: 43,
    g2Blocks: 4,
    g2Data: 44,
    alignments: [6, 30, 56, 82],
  },
  {
    version: 19,
    totalBytes: 991,
    eccPerBlock: 26,
    g1Blocks: 3,
    g1Data: 44,
    g2Blocks: 11,
    g2Data: 45,
    alignments: [6, 30, 58, 86],
  },
  {
    version: 20,
    totalBytes: 1085,
    eccPerBlock: 26,
    g1Blocks: 3,
    g1Data: 41,
    g2Blocks: 13,
    g2Data: 42,
    alignments: [6, 34, 62, 90],
  },
  {
    version: 21,
    totalBytes: 1156,
    eccPerBlock: 26,
    g1Blocks: 17,
    g1Data: 42,
    g2Blocks: 0,
    g2Data: 0,
    alignments: [6, 28, 50, 72, 94],
  },
  {
    version: 22,
    totalBytes: 1258,
    eccPerBlock: 28,
    g1Blocks: 17,
    g1Data: 46,
    g2Blocks: 0,
    g2Data: 0,
    alignments: [6, 26, 50, 74, 98],
  },
  {
    version: 23,
    totalBytes: 1364,
    eccPerBlock: 28,
    g1Blocks: 4,
    g1Data: 47,
    g2Blocks: 14,
    g2Data: 48,
    alignments: [6, 30, 54, 78, 102],
  },
  {
    version: 24,
    totalBytes: 1474,
    eccPerBlock: 28,
    g1Blocks: 6,
    g1Data: 45,
    g2Blocks: 14,
    g2Data: 46,
    alignments: [6, 28, 54, 80, 106],
  },
  {
    version: 25,
    totalBytes: 1588,
    eccPerBlock: 28,
    g1Blocks: 8,
    g1Data: 47,
    g2Blocks: 13,
    g2Data: 48,
    alignments: [6, 32, 58, 84, 110],
  },
];

const GF_EXP = new Uint8Array(512);
const GF_LOG = new Uint8Array(256);
(() => {
  let x = 1;
  for (let i = 0; i < 255; i++) {
    GF_EXP[i] = x;
    GF_EXP[i + 255] = x;
    GF_LOG[x] = i;
    x <<= 1;
    if (x & 0x100) x ^= 0x11d;
  }
})();

function gfMul(a: number, b: number): number {
  if (a === 0 || b === 0) return 0;
  return GF_EXP[(GF_LOG[a]! + GF_LOG[b]!) % 255]!;
}

function rsGenerator(degree: number): Uint8Array {
  let poly = new Uint8Array([1]);
  for (let i = 0; i < degree; i++) {
    const next = new Uint8Array(poly.length + 1);
    const root = GF_EXP[i]!;
    for (let j = 0; j < poly.length; j++) {
      next[j] = (next[j]! ^ poly[j]!) & 0xff;
      next[j + 1] = (next[j + 1]! ^ gfMul(poly[j]!, root)) & 0xff;
    }
    poly = next;
  }
  return poly;
}

function rsEcc(data: Uint8Array, eccLen: number): Uint8Array {
  const gen = rsGenerator(eccLen);
  const rem = new Uint8Array(eccLen);
  for (let i = 0; i < data.length; i++) {
    const factor = data[i]! ^ rem[0]!;
    rem.copyWithin(0, 1);
    rem[eccLen - 1] = 0;
    if (factor !== 0) {
      for (let j = 0; j < eccLen; j++) {
        rem[j] = (rem[j]! ^ gfMul(gen[j + 1]!, factor)) & 0xff;
      }
    }
  }
  return rem;
}

function encodeFormatInfoM(mask: number): number {
  // EC Level M = 0b00
  const data = (0b00 << 3) | (mask & 7);
  let rem = data << 10;
  for (let bit = 14; bit >= 10; bit--) {
    if ((rem >>> bit) & 1) {
      rem ^= 0x537 << (bit - 10);
    }
  }
  return ((data << 10) | rem) ^ 0x5412;
}

function encodeVersionInfo(version: number): number {
  let rem = version << 12;
  for (let bit = 17; bit >= 12; bit--) {
    if ((rem >>> bit) & 1) {
      rem ^= 0x1f25 << (bit - 12);
    }
  }
  return (version << 12) | rem;
}

function maskPredicate(mask: number, r: number, c: number): boolean {
  switch (mask) {
    case 0:
      return (r + c) % 2 === 0;
    case 1:
      return r % 2 === 0;
    case 2:
      return c % 3 === 0;
    case 3:
      return (r + c) % 3 === 0;
    case 4:
      return (Math.floor(r / 2) + Math.floor(c / 3)) % 2 === 0;
    case 5:
      return ((r * c) % 2) + ((r * c) % 3) === 0;
    case 6:
      return (((r * c) % 2) + ((r * c) % 3)) % 2 === 0;
    case 7:
      return (((r + c) % 2) + ((r * c) % 3)) % 2 === 0;
    default:
      return false;
  }
}

function penaltyScore(grid: Uint8Array, n: number): number {
  let score = 0;

  // Rule 1: runs of >= 5 same-color modules in rows & cols
  for (let r = 0; r < n; r++) {
    let runColor = grid[r * n]!;
    let runLen = 1;
    for (let c = 1; c < n; c++) {
      const val = grid[r * n + c]!;
      if (val === runColor) {
        runLen++;
      } else {
        if (runLen >= 5) score += 3 + (runLen - 5);
        runColor = val;
        runLen = 1;
      }
    }
    if (runLen >= 5) score += 3 + (runLen - 5);
  }
  for (let c = 0; c < n; c++) {
    let runColor = grid[c]!;
    let runLen = 1;
    for (let r = 1; r < n; r++) {
      const val = grid[r * n + c]!;
      if (val === runColor) {
        runLen++;
      } else {
        if (runLen >= 5) score += 3 + (runLen - 5);
        runColor = val;
        runLen = 1;
      }
    }
    if (runLen >= 5) score += 3 + (runLen - 5);
  }

  // Rule 2: 2x2 blocks of same color
  for (let r = 0; r < n - 1; r++) {
    for (let c = 0; c < n - 1; c++) {
      const v = grid[r * n + c]!;
      if (
        v === grid[r * n + c + 1]! &&
        v === grid[(r + 1) * n + c]! &&
        v === grid[(r + 1) * n + c + 1]!
      ) {
        score += 3;
      }
    }
  }

  // Rule 3: finder-like patterns 1:1:3:1:1 with 4 light modules on either side
  const patA = [1, 0, 1, 1, 1, 0, 1, 0, 0, 0, 0];
  const patB = [0, 0, 0, 0, 1, 0, 1, 1, 1, 0, 1];
  for (let r = 0; r < n; r++) {
    for (let c = 0; c <= n - 11; c++) {
      let matchA = true;
      let matchB = true;
      for (let k = 0; k < 11; k++) {
        const v = grid[r * n + c + k]!;
        if (v !== patA[k]!) matchA = false;
        if (v !== patB[k]!) matchB = false;
      }
      if (matchA) score += 40;
      if (matchB) score += 40;
    }
  }
  for (let c = 0; c < n; c++) {
    for (let r = 0; r <= n - 11; r++) {
      let matchA = true;
      let matchB = true;
      for (let k = 0; k < 11; k++) {
        const v = grid[(r + k) * n + c]!;
        if (v !== patA[k]!) matchA = false;
        if (v !== patB[k]!) matchB = false;
      }
      if (matchA) score += 40;
      if (matchB) score += 40;
    }
  }

  // Rule 4: dark module balance around 50%
  let dark = 0;
  const total = n * n;
  for (let i = 0; i < total; i++) dark += grid[i]!;
  const k = Math.floor(Math.abs(dark * 20 - total * 10) / total);
  score += k * 10;

  return score;
}

export function encodeQrCode(text: string): QrMatrix {
  const payload = new TextEncoder().encode(text);
  let spec: VersionSpec | null = null;
  for (const candidate of VERSION_SPECS_M) {
    const dataBytesCap =
      candidate.g1Blocks * candidate.g1Data + candidate.g2Blocks * candidate.g2Data;
    const countBits = candidate.version <= 9 ? 8 : 16;
    const neededBits = 4 + countBits + payload.length * 8;
    if (neededBits <= dataBytesCap * 8) {
      spec = candidate;
      break;
    }
  }
  if (!spec) {
    throw new Error('QR payload exceeds supported Version 25-M capacity.');
  }

  const dataBytesCap = spec.g1Blocks * spec.g1Data + spec.g2Blocks * spec.g2Data;
  const bits: number[] = [];
  const pushBits = (value: number, width: number): void => {
    for (let b = width - 1; b >= 0; b--) {
      bits.push((value >>> b) & 1);
    }
  };

  // Byte mode (0100)
  pushBits(0b0100, 4);
  pushBits(payload.length, spec.version <= 9 ? 8 : 16);
  for (const byte of payload) {
    pushBits(byte, 8);
  }
  const maxBits = dataBytesCap * 8;
  const terminatorLen = Math.min(4, maxBits - bits.length);
  for (let i = 0; i < terminatorLen; i++) bits.push(0);
  while (bits.length % 8 !== 0) bits.push(0);

  const dataBytes = new Uint8Array(dataBytesCap);
  let byteIdx = 0;
  for (let i = 0; i < bits.length; i += 8) {
    let val = 0;
    for (let b = 0; b < 8; b++) val = (val << 1) | bits[i + b]!;
    dataBytes[byteIdx++] = val;
  }
  let padToggle = false;
  while (byteIdx < dataBytesCap) {
    dataBytes[byteIdx++] = padToggle ? 0x11 : 0xec;
    padToggle = !padToggle;
  }

  // Split into RS blocks & compute ECC
  const dataBlocks: Uint8Array[] = [];
  const eccBlocks: Uint8Array[] = [];
  let offset = 0;
  for (let b = 0; b < spec.g1Blocks; b++) {
    const slice = dataBytes.subarray(offset, offset + spec.g1Data);
    dataBlocks.push(slice);
    eccBlocks.push(rsEcc(slice, spec.eccPerBlock));
    offset += spec.g1Data;
  }
  for (let b = 0; b < spec.g2Blocks; b++) {
    const slice = dataBytes.subarray(offset, offset + spec.g2Data);
    dataBlocks.push(slice);
    eccBlocks.push(rsEcc(slice, spec.eccPerBlock));
    offset += spec.g2Data;
  }

  // Interleave codewords
  const codewords: number[] = [];
  const maxDataLen = Math.max(spec.g1Data, spec.g2Data);
  for (let i = 0; i < maxDataLen; i++) {
    for (const blk of dataBlocks) {
      if (i < blk.length) codewords.push(blk[i]!);
    }
  }
  for (let i = 0; i < spec.eccPerBlock; i++) {
    for (const ecc of eccBlocks) {
      codewords.push(ecc[i]!);
    }
  }

  const n = spec.version * 4 + 17;
  const base = new Uint8Array(n * n);
  const isFunc = new Uint8Array(n * n);
  const setFunc = (r: number, c: number, dark: number): void => {
    if (r < 0 || r >= n || c < 0 || c >= n) return;
    base[r * n + c] = dark;
    isFunc[r * n + c] = 1;
  };

  // Finder patterns + separators
  const drawFinder = (top: number, left: number): void => {
    for (let dr = -1; dr <= 7; dr++) {
      for (let dc = -1; dc <= 7; dc++) {
        const r = top + dr;
        const c = left + dc;
        if (r < 0 || r >= n || c < 0 || c >= n) continue;
        const dist = Math.max(Math.abs(dr - 3), Math.abs(dc - 3));
        const dark = dist === 0 || dist === 1 || dist === 3 ? 1 : 0;
        setFunc(r, c, dark);
      }
    }
  };
  drawFinder(0, 0);
  drawFinder(0, n - 7);
  drawFinder(n - 7, 0);

  // Alignment patterns
  for (const cy of spec.alignments) {
    for (const cx of spec.alignments) {
      const overlapsFinder =
        (cy <= 8 && cx <= 8) || (cy <= 8 && cx >= n - 9) || (cy >= n - 9 && cx <= 8);
      if (overlapsFinder) continue;
      for (let dr = -2; dr <= 2; dr++) {
        for (let dc = -2; dc <= 2; dc++) {
          const dist = Math.max(Math.abs(dr), Math.abs(dc));
          setFunc(cy + dr, cx + dc, dist === 1 ? 0 : 1);
        }
      }
    }
  }

  // Timing patterns
  for (let i = 8; i <= n - 9; i++) {
    const dark = i % 2 === 0 ? 1 : 0;
    if (!isFunc[6 * n + i]) setFunc(6, i, dark);
    if (!isFunc[i * n + 6]) setFunc(i, 6, dark);
  }

  // Dark module
  setFunc(n - 8, 8, 1);

  // Reserve format info modules
  for (let i = 0; i <= 8; i++) {
    if (i !== 6) {
      isFunc[8 * n + i] = 1;
      isFunc[i * n + 8] = 1;
    }
  }
  for (let i = n - 8; i < n; i++) {
    isFunc[8 * n + i] = 1;
  }
  for (let i = n - 7; i < n; i++) {
    isFunc[i * n + 8] = 1;
  }

  // Version info for >= 7
  if (spec.version >= 7) {
    const verBits = encodeVersionInfo(spec.version);
    for (let i = 0; i < 18; i++) {
      const bit = (verBits >>> i) & 1;
      const a = n - 11 + (i % 3);
      const b = Math.floor(i / 3);
      setFunc(a, b, bit);
      setFunc(b, a, bit);
    }
  }

  // Place data bits in zigzag
  let cwIdx = 0;
  let bitPos = 7;
  const nextDataBit = (): number => {
    if (cwIdx >= codewords.length) return 0;
    const bit = (codewords[cwIdx]! >>> bitPos) & 1;
    bitPos--;
    if (bitPos < 0) {
      bitPos = 7;
      cwIdx++;
    }
    return bit;
  };

  let col = n - 1;
  let dir = -1;
  while (col > 0) {
    if (col === 6) col--;
    let row = dir === -1 ? n - 1 : 0;
    while (row >= 0 && row < n) {
      for (const c of [col, col - 1]) {
        if (!isFunc[row * n + c]) {
          base[row * n + c] = nextDataBit();
        }
      }
      row += dir;
    }
    dir = -dir;
    col -= 2;
  }

  const writeFormat = (grid: Uint8Array, mask: number): void => {
    const fmt = encodeFormatInfoM(mask);
    // Copy 1 (top-left)
    for (let i = 0; i <= 5; i++) grid[8 * n + i] = (fmt >>> (14 - i)) & 1;
    grid[8 * n + 7] = (fmt >>> 8) & 1;
    grid[8 * n + 8] = (fmt >>> 7) & 1;
    grid[7 * n + 8] = (fmt >>> 6) & 1;
    for (let i = 0; i <= 5; i++) grid[(5 - i) * n + 8] = (fmt >>> (5 - i)) & 1;

    // Copy 2 (bottom-left and top-right)
    for (let k = 0; k < 7; k++) {
      grid[(n - 1 - k) * n + 8] = (fmt >>> (14 - k)) & 1;
    }
    for (let k = 0; k < 8; k++) {
      grid[8 * n + (n - 8 + k)] = (fmt >>> (7 - k)) & 1;
    }
  };

  // Evaluate all 8 masks and choose lowest penalty
  let bestModules = new Uint8Array(n * n);
  let bestScore = Number.POSITIVE_INFINITY;
  for (let mask = 0; mask < 8; mask++) {
    const candidate = new Uint8Array(base);
    for (let r = 0; r < n; r++) {
      for (let c = 0; c < n; c++) {
        if (!isFunc[r * n + c] && maskPredicate(mask, r, c)) {
          candidate[r * n + c] = candidate[r * n + c]! ^ 1;
        }
      }
    }
    writeFormat(candidate, mask);
    const score = penaltyScore(candidate, n);
    if (score < bestScore) {
      bestScore = score;
      bestModules = candidate;
    }
  }

  return { version: spec.version, size: n, modules: bestModules };
}

export function qrSvgPath(
  matrix: QrMatrix,
  quietZone = 4,
): { viewBoxSize: number; pathData: string } {
  const parts: string[] = [];
  const n = matrix.size;
  for (let r = 0; r < n; r++) {
    for (let c = 0; c < n; c++) {
      if (matrix.modules[r * n + c] === 1) {
        parts.push(`M${c + quietZone},${r + quietZone}h1v1h-1z`);
      }
    }
  }
  return {
    viewBoxSize: n + quietZone * 2,
    pathData: parts.join(''),
  };
}
