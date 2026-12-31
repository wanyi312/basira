import { describe, expect, it } from 'vitest';
import { colorFor, computeSpectrogram, downmix, fft, intensity, probe } from './spectrogram';

const tone = (hz: number, sr: number, sec: number) => Float32Array.from({ length: sr * sec }, (_, i) => Math.sin((2 * Math.PI * hz * i) / sr));

describe('fft', () => {
  it('puts a pure cosine into its bin', () => {
    const n = 64;
    const re = Float64Array.from({ length: n }, (_, i) => Math.cos((2 * Math.PI * 5 * i) / n));
    const im = new Float64Array(n);
    fft(re, im);
    const mag = Array.from(re, (r, i) => Math.hypot(r, im[i]));
    expect(mag[5]).toBeCloseTo(n / 2, 6);
    expect(mag[59]).toBeCloseTo(n / 2, 6);
    expect(mag[4]).toBeLessThan(1e-9);
  });
});

describe('computeSpectrogram', () => {
  it('finds a 1 kHz tone and limits the range to 8 kHz', () => {
    const s = computeSpectrogram(tone(1000, 48000, 2), 48000)!;
    expect(s.binHz).toBeCloseTo(46.875);
    expect(s.bins).toBe(170);
    expect(s.columns).toBeLessThanOrEqual(600);
    expect(s.durationSec).toBeCloseTo(2);
    const col = Array.from(s.db.subarray(10 * s.bins, 11 * s.bins));
    const peak = col.indexOf(Math.max(...col));
    expect(peak * s.binHz).toBeGreaterThan(950);
    expect(peak * s.binHz).toBeLessThan(1050);
    expect(probe(s, 0.5, 1 - (peak + 0.5) / s.bins).hz).toBeCloseTo((peak + 0.5) * s.binHz);
  });
  it('uses half the sample rate when it is below 8 kHz, and needs at least one window', () => {
    expect(computeSpectrogram(tone(300, 8000, 1), 8000)!.maxHz).toBe(4000);
    expect(computeSpectrogram(new Float32Array(100), 8000)).toBeNull();
  });
  it('caps the number of columns for long audio', () => {
    expect(computeSpectrogram(new Float32Array(16000 * 600), 16000)!.columns).toBe(600);
  });
});

describe('helpers', () => {
  it('maps dB to intensity and colour', () => {
    expect(intensity(0)).toBe(1);
    expect(intensity(-70)).toBe(0);
    expect(intensity(-200)).toBe(0);
    expect(colorFor(0)).toEqual([0, 0, 4]);
    expect(colorFor(1)).toEqual([252, 255, 164]);
    expect(downmix([Float32Array.of(1, 0), Float32Array.of(0, 1)])).toEqual(Float32Array.of(0.5, 0.5));
  });
});
