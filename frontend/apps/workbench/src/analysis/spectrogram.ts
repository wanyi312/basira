/**
 * 音频频谱图（doc/音频频谱图设计.md）：在浏览器中由解码后的样本计算。
 * 基 2 FFT，Hann 窗；列数封顶，每列取若干子窗平均，使每一列代表它覆盖的那段时间。
 */

export interface Spectrogram {
  columns: number;
  bins: number;
  /** 每个频点的宽度（Hz） */
  binHz: number;
  /** 显示的最高频率（Hz） */
  maxHz: number;
  durationSec: number;
  /** 相对参考峰值的 dB（≤ 0 多数情况下；列优先：第 c 列第 b 个频点在 c * bins + b） */
  db: Float32Array;
}

export const FFT_SIZE = 1024;
export const MAX_COLUMNS = 600;
export const SUB_WINDOWS = 4;
export const MAX_HZ = 8000;
export const DYNAMIC_RANGE_DB = 70;

/** 原地基 2 FFT；长度必须是 2 的幂。 */
export function fft(re: Float64Array, im: Float64Array): void {
  const n = re.length;
  for (let i = 1, j = 0; i < n; i++) {
    let bit = n >> 1;
    for (; j & bit; bit >>= 1) j ^= bit;
    j ^= bit;
    if (i < j) {
      [re[i], re[j]] = [re[j], re[i]];
      [im[i], im[j]] = [im[j], im[i]];
    }
  }
  for (let len = 2; len <= n; len <<= 1) {
    const ang = (-2 * Math.PI) / len;
    const wr = Math.cos(ang);
    const wi = Math.sin(ang);
    for (let i = 0; i < n; i += len) {
      let cr = 1;
      let ci = 0;
      for (let k = 0; k < len / 2; k++) {
        const a = i + k;
        const b = a + len / 2;
        const tr = re[b] * cr - im[b] * ci;
        const ti = re[b] * ci + im[b] * cr;
        re[b] = re[a] - tr;
        im[b] = im[a] - ti;
        re[a] += tr;
        im[a] += ti;
        const ncr = cr * wr - ci * wi;
        ci = cr * wi + ci * wr;
        cr = ncr;
      }
    }
  }
}

/** 多声道取平均。 */
export function downmix(channels: Float32Array[]): Float32Array {
  if (channels.length === 1) return channels[0];
  const out = new Float32Array(channels[0].length);
  for (const ch of channels) for (let i = 0; i < out.length; i++) out[i] += ch[i] / channels.length;
  return out;
}

export function computeSpectrogram(samples: Float32Array, sampleRate: number, fftSize = FFT_SIZE, maxColumns = MAX_COLUMNS): Spectrogram | null {
  const usable = samples.length - fftSize;
  if (usable < 0 || sampleRate <= 0) return null;
  const binHz = sampleRate / fftSize;
  const maxHz = Math.min(MAX_HZ, sampleRate / 2);
  const bins = Math.max(1, Math.floor(maxHz / binHz));
  const columns = Math.max(1, Math.min(maxColumns, Math.floor(usable / (fftSize / 2)) + 1));
  const span = usable / columns;
  const window = new Float64Array(fftSize);
  for (let i = 0; i < fftSize; i++) window[i] = 0.5 - 0.5 * Math.cos((2 * Math.PI * i) / (fftSize - 1));
  const re = new Float64Array(fftSize);
  const im = new Float64Array(fftSize);
  const power = new Float64Array(columns * bins);
  for (let c = 0; c < columns; c++) {
    for (let s = 0; s < SUB_WINDOWS; s++) {
      const start = Math.min(usable, Math.round(c * span + (s * span) / SUB_WINDOWS));
      for (let i = 0; i < fftSize; i++) {
        re[i] = samples[start + i] * window[i];
        im[i] = 0;
      }
      fft(re, im);
      for (let b = 0; b < bins; b++) power[c * bins + b] += (re[b] * re[b] + im[b] * im[b]) / SUB_WINDOWS;
    }
  }
  // 参考峰值取 99.5 百分位：个别爆音不会把整幅图压暗
  const sorted = Float64Array.from(power).sort();
  const ref = sorted[Math.min(sorted.length - 1, Math.floor(sorted.length * 0.995))] || sorted[sorted.length - 1];
  const db = new Float32Array(columns * bins);
  for (let i = 0; i < power.length; i++) db[i] = ref > 0 ? 10 * Math.log10(Math.max(power[i], ref * 1e-12) / ref) : -DYNAMIC_RANGE_DB;
  return { columns, bins, binHz, maxHz, durationSec: samples.length / sampleRate, db };
}

/** dB → 0–1 强度（铺开 DYNAMIC_RANGE_DB）。 */
export function intensity(db: number): number {
  return Math.min(1, Math.max(0, 1 + db / DYNAMIC_RANGE_DB));
}

/** 色标：黑 → 深紫 → 洋红 → 橙 → 黄白，亮度单调上升。 */
const STOPS: [number, number, number][] = [
  [0, 0, 4], [40, 11, 84], [101, 21, 110], [159, 42, 99], [212, 72, 66], [245, 125, 21], [250, 193, 39], [252, 255, 164],
];

export function colorFor(v: number): [number, number, number] {
  const p = Math.min(1, Math.max(0, v)) * (STOPS.length - 1);
  const i = Math.min(STOPS.length - 2, Math.floor(p));
  const r = p - i;
  const a = STOPS[i];
  const b = STOPS[i + 1];
  return [Math.round(a[0] + (b[0] - a[0]) * r), Math.round(a[1] + (b[1] - a[1]) * r), Math.round(a[2] + (b[2] - a[2]) * r)];
}

/** 悬停位置对应的时间（秒）、频率（Hz）和 dB；x、y 为 0–1（y 自上而下）。 */
export function probe(s: Spectrogram, x: number, y: number): { timeSec: number; hz: number; db: number } {
  const c = Math.min(s.columns - 1, Math.max(0, Math.floor(x * s.columns)));
  const b = Math.min(s.bins - 1, Math.max(0, s.bins - 1 - Math.floor(y * s.bins)));
  return { timeSec: x * s.durationSec, hz: (b + 0.5) * s.binHz, db: s.db[c * s.bins + b] };
}
