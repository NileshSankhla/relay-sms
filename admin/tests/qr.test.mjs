import test from 'node:test';
import assert from 'node:assert/strict';
import { loadAdminModules } from './_load_src.mjs';

const loaded = await loadAdminModules(['qr']);
const { encodeQrCode, qrSvgPath } = loaded.mods.qr;

test.after(() => loaded.cleanup());

// Independent ISO/IEC 18004 QR Decoder + Reed-Solomon Syndrome Verifier
const SPEC_M = {
  1: { ecc: 10, g1B: 1, g1D: 16, g2B: 0, g2D: 0, align: [] },
  2: { ecc: 16, g1B: 1, g1D: 28, g2B: 0, g2D: 0, align: [6, 18] },
  3: { ecc: 26, g1B: 1, g1D: 44, g2B: 0, g2D: 0, align: [6, 22] },
  4: { ecc: 18, g1B: 2, g1D: 32, g2B: 0, g2D: 0, align: [6, 26] },
  5: { ecc: 24, g1B: 2, g1D: 43, g2B: 0, g2D: 0, align: [6, 30] },
  6: { ecc: 16, g1B: 4, g1D: 27, g2B: 0, g2D: 0, align: [6, 34] },
  7: { ecc: 18, g1B: 4, g1D: 31, g2B: 0, g2D: 0, align: [6, 22, 38] },
  8: { ecc: 22, g1B: 2, g1D: 38, g2B: 2, g2D: 39, align: [6, 24, 42] },
  9: { ecc: 22, g1B: 3, g1D: 36, g2B: 2, g2D: 37, align: [6, 26, 46] },
  10: { ecc: 26, g1B: 4, g1D: 43, g2B: 1, g2D: 44, align: [6, 28, 50] },
  11: { ecc: 30, g1B: 1, g1D: 50, g2B: 4, g2D: 51, align: [6, 30, 54] },
  12: { ecc: 22, g1B: 6, g1D: 36, g2B: 2, g2D: 37, align: [6, 32, 58] },
  13: { ecc: 22, g1B: 8, g1D: 37, g2B: 1, g2D: 38, align: [6, 34, 62] },
  14: { ecc: 24, g1B: 4, g1D: 40, g2B: 5, g2D: 41, align: [6, 26, 46, 66] },
  15: { ecc: 24, g1B: 5, g1D: 41, g2B: 5, g2D: 42, align: [6, 26, 48, 70] },
  16: { ecc: 28, g1B: 7, g1D: 45, g2B: 3, g2D: 46, align: [6, 26, 50, 74] },
  17: { ecc: 28, g1B: 10, g1D: 46, g2B: 1, g2D: 47, align: [6, 30, 54, 78] },
  18: { ecc: 26, g1B: 9, g1D: 43, g2B: 4, g2D: 44, align: [6, 30, 56, 82] },
  19: { ecc: 26, g1B: 3, g1D: 44, g2B: 11, g2D: 45, align: [6, 30, 58, 86] },
  20: { ecc: 26, g1B: 3, g1D: 41, g2B: 13, g2D: 42, align: [6, 34, 62, 90] },
  21: { ecc: 26, g1B: 17, g1D: 42, g2B: 0, g2D: 0, align: [6, 28, 50, 72, 94] },
  22: { ecc: 28, g1B: 17, g1D: 46, g2B: 0, g2D: 0, align: [6, 26, 50, 74, 98] },
  23: { ecc: 28, g1B: 4, g1D: 47, g2B: 14, g2D: 48, align: [6, 30, 54, 78, 102] },
  24: { ecc: 28, g1B: 6, g1D: 45, g2B: 14, g2D: 46, align: [6, 28, 54, 80, 106] },
  25: { ecc: 28, g1B: 8, g1D: 47, g2B: 13, g2D: 48, align: [6, 32, 58, 84, 110] },
};

const EXP = new Uint8Array(512);
const LOG = new Uint8Array(256);
(() => {
  let x = 1;
  for (let i = 0; i < 255; i++) {
    EXP[i] = x;
    EXP[i + 255] = x;
    LOG[x] = i;
    x <<= 1;
    if (x & 0x100) x ^= 0x11d;
  }
})();

function gfMul(a, b) {
  if (a === 0 || b === 0) return 0;
  return EXP[(LOG[a] + LOG[b]) % 255];
}

function evalPoly(coeffs, x) {
  let y = 0;
  for (const c of coeffs) {
    y = gfMul(y, x) ^ c;
  }
  return y;
}

function bchDecodeFormat(fmtBits) {
  const unmasked = fmtBits ^ 0x5412;
  let rem = unmasked;
  for (let bit = 14; bit >= 10; bit--) {
    if ((rem >>> bit) & 1) rem ^= 0x537 << (bit - 10);
  }
  assert.equal(rem, 0, 'BCH(15,5) format syndrome must be 0');
  const data = unmasked >>> 10;
  return { ecLevel: (data >>> 3) & 3, mask: data & 7 };
}

function maskFn(mask, r, c) {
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
      throw new Error(`Bad mask ${mask}`);
  }
}

function decodeAndVerifyQrFromSvg(text) {
  const matrix = encodeQrCode(text);
  const { viewBoxSize, pathData } = qrSvgPath(matrix, 4);
  const n = matrix.size;
  assert.equal(viewBoxSize, n + 8);

  // Reconstruct padded grid purely from SVG pathData
  const padded = new Uint8Array(viewBoxSize * viewBoxSize);
  const re = /M(\d+),(\d+)h1v1h-1z/g;
  let m;
  while ((m = re.exec(pathData)) !== null) {
    const x = Number(m[1]);
    const y = Number(m[2]);
    padded[y * viewBoxSize + x] = 1;
  }

  // Verify 4-module quiet zone is completely empty
  for (let r = 0; r < viewBoxSize; r++) {
    for (let c = 0; c < viewBoxSize; c++) {
      if (r < 4 || r >= viewBoxSize - 4 || c < 4 || c >= viewBoxSize - 4) {
        assert.equal(padded[r * viewBoxSize + c], 0, `Quiet zone violated at (${r},${c})`);
      }
    }
  }

  // Extract inner grid from SVG
  const grid = new Uint8Array(n * n);
  for (let r = 0; r < n; r++) {
    for (let c = 0; c < n; c++) {
      grid[r * n + c] = padded[(r + 4) * viewBoxSize + (c + 4)];
      assert.equal(grid[r * n + c], matrix.modules[r * n + c]);
    }
  }

  const version = (n - 17) / 4;
  assert.equal(version, matrix.version);
  const spec = SPEC_M[version];
  assert(spec, `Unsupported version ${version}`);

  // Read both copies of format info and verify equality + BCH
  let fmt1 = 0;
  for (let i = 0; i <= 5; i++) fmt1 = (fmt1 << 1) | grid[8 * n + i];
  fmt1 = (fmt1 << 1) | grid[8 * n + 7];
  fmt1 = (fmt1 << 1) | grid[8 * n + 8];
  fmt1 = (fmt1 << 1) | grid[7 * n + 8];
  for (let i = 5; i >= 0; i--) fmt1 = (fmt1 << 1) | grid[i * n + 8];

  let fmt2 = 0;
  for (let k = 0; k < 7; k++) fmt2 = (fmt2 << 1) | grid[(n - 1 - k) * n + 8];
  for (let k = 0; k < 8; k++) fmt2 = (fmt2 << 1) | grid[8 * n + (n - 8 + k)];

  assert.equal(fmt1, fmt2, 'Format info copies must match');
  const { ecLevel, mask } = bchDecodeFormat(fmt1);
  assert.equal(ecLevel, 0, 'EC Level M must be 0b00');

  // Verify dark module
  assert.equal(grid[(n - 8) * n + 8], 1, 'Dark module must be 1');

  // Verify version info if version >= 7
  if (version >= 7) {
    let v1 = 0;
    let v2 = 0;
    for (let i = 17; i >= 0; i--) {
      const a = n - 11 + (i % 3);
      const b = Math.floor(i / 3);
      v1 = (v1 << 1) | grid[a * n + b];
      v2 = (v2 << 1) | grid[b * n + a];
    }
    assert.equal(v1, v2);
    assert.equal(v1 >>> 12, version);
    let vrem = v1;
    for (let bit = 17; bit >= 12; bit--) {
      if ((vrem >>> bit) & 1) vrem ^= 0x1f25 << (bit - 12);
    }
    assert.equal(vrem, 0, 'Version info Golay syndrome must be 0');
  }

  // Reconstruct function mask to read unmasked data bits
  const isFunc = new Uint8Array(n * n);
  const markFinder = (top, left) => {
    for (let dr = -1; dr <= 7; dr++) {
      for (let dc = -1; dc <= 7; dc++) {
        const r = top + dr;
        const c = left + dc;
        if (r >= 0 && r < n && c >= 0 && c < n) isFunc[r * n + c] = 1;
      }
    }
  };
  markFinder(0, 0);
  markFinder(0, n - 7);
  markFinder(n - 7, 0);
  for (const cy of spec.align) {
    for (const cx of spec.align) {
      if ((cy <= 8 && cx <= 8) || (cy <= 8 && cx >= n - 9) || (cy >= n - 9 && cx <= 8)) continue;
      for (let dr = -2; dr <= 2; dr++) {
        for (let dc = -2; dc <= 2; dc++) isFunc[(cy + dr) * n + (cx + dc)] = 1;
      }
    }
  }
  for (let i = 8; i <= n - 9; i++) {
    isFunc[6 * n + i] = 1;
    isFunc[i * n + 6] = 1;
  }
  isFunc[(n - 8) * n + 8] = 1;
  for (let i = 0; i <= 8; i++) {
    if (i !== 6) {
      isFunc[8 * n + i] = 1;
      isFunc[i * n + 8] = 1;
    }
  }
  for (let i = n - 8; i < n; i++) isFunc[8 * n + i] = 1;
  for (let i = n - 7; i < n; i++) isFunc[i * n + 8] = 1;
  if (version >= 7) {
    for (let i = 0; i < 18; i++) {
      const a = n - 11 + (i % 3);
      const b = Math.floor(i / 3);
      isFunc[a * n + b] = 1;
      isFunc[b * n + a] = 1;
    }
  }

  // Extract bits in zigzag
  const bits = [];
  let col = n - 1;
  let dir = -1;
  while (col > 0) {
    if (col === 6) col--;
    let row = dir === -1 ? n - 1 : 0;
    while (row >= 0 && row < n) {
      for (const c of [col, col - 1]) {
        if (!isFunc[row * n + c]) {
          const val = grid[row * n + c] ^ (maskFn(mask, row, c) ? 1 : 0);
          bits.push(val);
        }
      }
      row += dir;
    }
    dir = -dir;
    col -= 2;
  }

  const totalCodewords = spec.g1B * (spec.g1D + spec.ecc) + spec.g2B * (spec.g2D + spec.ecc);
  const codewords = new Uint8Array(totalCodewords);
  for (let i = 0; i < totalCodewords; i++) {
    let v = 0;
    for (let b = 0; b < 8; b++) v = (v << 1) | bits[i * 8 + b];
    codewords[i] = v;
  }

  // De-interleave blocks
  const totalBlocks = spec.g1B + spec.g2B;
  const blocks = [];
  for (let b = 0; b < totalBlocks; b++) {
    const dLen = b < spec.g1B ? spec.g1D : spec.g2D;
    blocks.push({ data: new Uint8Array(dLen), ecc: new Uint8Array(spec.ecc) });
  }
  let idx = 0;
  const maxD = Math.max(spec.g1D, spec.g2D);
  for (let i = 0; i < maxD; i++) {
    for (let b = 0; b < totalBlocks; b++) {
      if (i < blocks[b].data.length) blocks[b].data[i] = codewords[idx++];
    }
  }
  for (let i = 0; i < spec.ecc; i++) {
    for (let b = 0; b < totalBlocks; b++) {
      blocks[b].ecc[i] = codewords[idx++];
    }
  }

  // Verify RS syndrome == 0 for every block
  for (let b = 0; b < totalBlocks; b++) {
    const full = new Uint8Array(blocks[b].data.length + spec.ecc);
    full.set(blocks[b].data);
    full.set(blocks[b].ecc, blocks[b].data.length);
    for (let j = 0; j < spec.ecc; j++) {
      assert.equal(evalPoly(full, EXP[j]), 0, `RS syndrome non-zero on block ${b} root ${j}`);
    }
  }

  // Reconstruct data bitstream and decode Byte mode
  const dataBits = [];
  for (const blk of blocks) {
    for (const byte of blk.data) {
      for (let b = 7; b >= 0; b--) dataBits.push((byte >>> b) & 1);
    }
  }
  const readBits = (pos, len) => {
    let v = 0;
    for (let i = 0; i < len; i++) v = (v << 1) | dataBits[pos + i];
    return v;
  };
  const mode = readBits(0, 4);
  assert.equal(mode, 0b0100, 'Expected Byte mode');
  const countWidth = version <= 9 ? 8 : 16;
  const charCount = readBits(4, countWidth);
  const out = new Uint8Array(charCount);
  let bitPos = 4 + countWidth;
  for (let i = 0; i < charCount; i++) {
    out[i] = readBits(bitPos, 8);
    bitPos += 8;
  }
  return new TextDecoder().decode(out);
}

test('pure TypeScript QR generator encodes and mathematically verifies round-trip across versions 1..11', () => {
  const cases = [
    'hello',
    'otpauth://totp/RelaySMS:admin%40example.com?secret=JBSWY3DPEHPK3PXPJBSWY3DPEHPK3PXP&issuer=RelaySMS',
    // Version >= 7 (with Golay version info + multiple alignment centers)
    'otpauth://totp/RelaySMS%20Staging:operator%2Badmin%40family-relay.example.org?secret=ABCDEFGHIJKLMNOPQRSTUVWXYZ234567ABCDEFGHIJKLMNOPQRSTUVWXYZ234567&issuer=Relay%20SMS%20v2&algorithm=SHA1&digits=6&period=30',
    // Version >= 10 (16-bit byte length header)
    'otpauth://totp/VeryLongAccountLabelForTestingVersionTenAndSixteenBitByteLengthHeaderInIso18004:operator@example.org?secret=' +
      'A'.repeat(120) +
      '&issuer=RelaySMS',
    // UTF-8 multi-byte characters
    'otpauth://totp/Relay%20%E2%9C%93:user@example.com?secret=JBSWY3DPEHPK3PXP',
    // Version >= 18 setup JSON payload (~520 bytes)
    JSON.stringify({
      v: 1,
      role: 'receiver',
      relayUrl: 'https://example.supabase.co/functions/v1/relay/',
      supabaseUrl: 'https://example.supabase.co',
      supabasePublishableKey: 'sb_publishable_example_public_key_for_qr_test_123456',
      firebaseApiKey: 'AIzaSyExamplePublicFirebaseKey1234567890',
      firebaseAppId: '1:123456789012:android:0123456789abcdef',
      firebaseSenderId: '123456789012',
      firebaseProjectId: 'example-project-12345',
      inviteToken: 'ab'.repeat(32),
    }),
    // Version 24..25 payload (~900 bytes)
    '{"v":1,"pad":"' + 'R'.repeat(880) + '"}',
  ];

  for (const payload of cases) {
    const decoded = decodeAndVerifyQrFromSvg(payload);
    assert.equal(decoded, payload);
  }
});

test('QR generator rejects payloads beyond Version 25-M capacity', () => {
  assert.throws(() => encodeQrCode('x'.repeat(1100)), /capacity/i);
});
