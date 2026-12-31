import { Segmented, Select, Space, Switch, Typography } from 'antd';
import { forwardRef, useEffect, useImperativeHandle, useMemo, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { peaks, type Segment, speakerColor, speakerLanes, timecode } from './model';
import { colorFor, computeSpectrogram, downmix, intensity, probe, type Spectrogram } from './spectrogram';

/** 波形 / 频谱的选择，保存在本机。 */
const VIEW_KEY = 'basira.audio.view';
type View = 'wave' | 'spec';
const readView = (): View => {
  try {
    return localStorage.getItem(VIEW_KEY) === 'spec' ? 'spec' : 'wave';
  } catch {
    return 'wave';
  }
};

export interface AudioHandle {
  seek: (ms: number, play?: boolean) => void;
}

/** 波形只对不太大的文件计算（整段解码在浏览器内存中）。 */
const WAVEFORM_MAX_BYTES = 40 * 1024 * 1024;

/**
 * 音频播放、波形和说话人时间轨。点击波形或时间轨跳到对应时间；当前播放位置以竖线标出。
 * 波形在浏览器中解码音频得到；文件过大或对象存储不允许跨域读取时不显示波形，播放不受影响。
 */
export const AudioPanel = forwardRef<AudioHandle, {
  url: string;
  sizeBytes?: number | null;
  durationMs?: number | null;
  segments: Segment[];
  /** 已确认身份的说话人：标签 → 实体名称 */
  names?: ReadonlyMap<string, string>;
  onTime: (ms: number) => void;
  follow: boolean;
  onFollow: (v: boolean) => void;
}>(function AudioPanel({ url, sizeBytes, durationMs, segments, names, onTime, follow, onFollow }, ref) {
  const { t } = useTranslation('wb');
  const audio = useRef<HTMLAudioElement>(null);
  const canvas = useRef<HTMLCanvasElement>(null);
  const [now, setNow] = useState(0);
  const [duration, setDuration] = useState<number>(durationMs ?? 0);
  const [wave, setWave] = useState<number[] | null>(null);
  const [waveState, setWaveState] = useState<'loading' | 'ok' | 'unavailable'>('loading');
  const [rate, setRate] = useState(1);
  const [spec, setSpec] = useState<Spectrogram | null>(null);
  const [view, setViewState] = useState<View>(readView);
  const setView = (v: View) => {
    setViewState(v);
    try {
      localStorage.setItem(VIEW_KEY, v);
    } catch {
      // 本机存储不可用时只在本次有效
    }
  };
  const lanes = useMemo(() => speakerLanes(segments), [segments]);
  const speakers = lanes.map((l) => l.speaker);
  const total = duration || Math.max(0, ...segments.map((s) => s.end_ms ?? 0));

  useImperativeHandle(ref, () => ({
    seek: (ms, play = true) => {
      if (!audio.current) return;
      audio.current.currentTime = ms / 1000;
      if (play) void audio.current.play();
    },
  }));

  useEffect(() => {
    if (audio.current) audio.current.playbackRate = rate;
  }, [rate]);

  // 波形
  useEffect(() => {
    let cancelled = false;
    setWave(null);
    setSpec(null);
    if (sizeBytes && sizeBytes > WAVEFORM_MAX_BYTES) {
      setWaveState('unavailable');
      return;
    }
    setWaveState('loading');
    (async () => {
      try {
        const res = await fetch(url, { credentials: 'omit' });
        if (!res.ok) throw new Error(String(res.status));
        const buf = await res.arrayBuffer();
        const Ctx = window.AudioContext ?? (window as unknown as { webkitAudioContext: typeof AudioContext }).webkitAudioContext;
        const ctx = new Ctx();
        const decoded = await ctx.decodeAudioData(buf);
        void ctx.close();
        if (cancelled) return;
        setWave(peaks(decoded.getChannelData(0), 600));
        // 频谱用同一次解码的结果计算（doc/音频频谱图设计.md）；不保留整段样本
        const chans = Array.from({ length: decoded.numberOfChannels }, (_, i) => decoded.getChannelData(i));
        setSpec(computeSpectrogram(downmix(chans), decoded.sampleRate));
        if (!durationMs) setDuration(decoded.duration * 1000);
        setWaveState('ok');
      } catch {
        if (!cancelled) setWaveState('unavailable');
      }
    })();
    return () => {
      cancelled = true;
    };
  }, [url, sizeBytes, durationMs]);

  useEffect(() => {
    const c = canvas.current;
    if (!c || !wave) return;
    const dpr = window.devicePixelRatio || 1;
    const w = c.clientWidth;
    const h = c.clientHeight;
    c.width = w * dpr;
    c.height = h * dpr;
    const g = c.getContext('2d');
    if (!g) return;
    g.scale(dpr, dpr);
    g.clearRect(0, 0, w, h);
    const css = getComputedStyle(document.documentElement);
    const played = css.getPropertyValue('--ant-color-primary').trim() || '#4e9c74';
    const rest = css.getPropertyValue('--basira-text-muted').trim() || '#6f8180';
    const bar = w / wave.length;
    const pos = total > 0 ? (now / total) * w : 0;
    wave.forEach((p, i) => {
      const x = i * bar;
      const bh = Math.max(1, p * (h - 4));
      g.fillStyle = x < pos ? played : rest;
      g.fillRect(x, (h - bh) / 2, Math.max(1, bar - 0.5), bh);
    });
  }, [wave, now, total, view]);

  const seekFromEvent = (e: React.MouseEvent<HTMLElement>) => {
    if (!audio.current || total <= 0) return;
    const r = e.currentTarget.getBoundingClientRect();
    const rtl = getComputedStyle(e.currentTarget).direction === 'rtl';
    const x = rtl ? r.right - e.clientX : e.clientX - r.left;
    audio.current.currentTime = ((x / r.width) * total) / 1000;
  };
  const pct = (ms: number) => (total > 0 ? `${(ms / total) * 100}%` : '0');

  return (
    <div className="basira-audio" dir="ltr">
      <audio
        ref={audio}
        controls
        src={url}
        style={{ width: '100%' }}
        onLoadedMetadata={(e) => !durationMs && setDuration((e.target as HTMLAudioElement).duration * 1000)}
        onTimeUpdate={(e) => {
          const ms = (e.target as HTMLAudioElement).currentTime * 1000;
          setNow(ms);
          onTime(ms);
        }}
      />
      {waveState === 'ok' && spec && (
        <Segmented size="small" style={{ marginBlockStart: 8 }} value={view} onChange={(v) => setView(v as View)} aria-label={t('analysis.audio.view')}
          options={[{ value: 'wave', label: t('analysis.audio.viewWave') }, { value: 'spec', label: t('analysis.audio.viewSpec') }]} />
      )}
      {waveState === 'ok' && (view === 'wave' || !spec) && (
        <div className="basira-wave" onClick={seekFromEvent} role="presentation">
          <canvas ref={canvas} aria-label={t('analysis.audio.waveform')} />
        </div>
      )}
      {waveState === 'ok' && view === 'spec' && spec && (
        <SpectrogramView spec={spec} now={now} total={total} onSeek={seekFromEvent} />
      )}
      {lanes.length > 0 && total > 0 && (
        <div className="basira-lanes" aria-label={t('analysis.audio.lanes')}>
          {lanes.map((l) => (
            <div key={l.speaker} className="basira-lane">
              <span className="basira-lane-label" title={names?.has(l.speaker) ? t('analysis.audio.confirmedSpeaker', { label: l.speaker }) : undefined}>
                {names?.get(l.speaker) ?? (l.speaker || t('analysis.audio.unknownSpeaker'))}
              </span>
              <div className="basira-lane-track" onClick={seekFromEvent} role="presentation">
                {l.spans.map((s) => (
                  <span key={s.segmentId} className="basira-lane-span"
                    style={{ insetInlineStart: pct(s.start), width: pct(s.end - s.start), background: speakerColor(l.speaker, speakers) }} />
                ))}
                <span className="basira-lane-cursor" style={{ insetInlineStart: pct(now) }} />
              </div>
            </div>
          ))}
        </div>
      )}
      <Space wrap style={{ marginBlockStart: 8 }} size="middle">
        <Typography.Text type="secondary">{timecode(now)} / {timecode(total)}</Typography.Text>
        <Select size="small" aria-label={t('analysis.audio.rate')} value={rate} onChange={setRate} style={{ width: 90 }}
          options={[0.5, 0.75, 1, 1.25, 1.5, 2].map((r) => ({ value: r, label: `${r}×` }))} />
        <Space size={4}>
          <Switch size="small" checked={follow} onChange={onFollow} aria-label={t('analysis.audio.follow')} />
          <span>{t('analysis.audio.follow')}</span>
        </Space>
        {waveState === 'unavailable' && <Typography.Text type="secondary">{t('analysis.audio.noWaveform')}</Typography.Text>}
      </Space>
    </div>
  );
});

/** 频谱视图：先把整幅频谱画到离屏位图（列 × 频点），再缩放到画布；播放位置用竖线标出。 */
function SpectrogramView({ spec, now, total, onSeek }: {
  spec: Spectrogram;
  now: number;
  total: number;
  onSeek: (e: React.MouseEvent<HTMLElement>) => void;
}) {
  const { t } = useTranslation('wb');
  const canvas = useRef<HTMLCanvasElement>(null);
  const [hover, setHover] = useState<{ x: number; y: number; flip: boolean; timeSec: number; hz: number; db: number } | null>(null);
  const image = useMemo(() => {
    const off = document.createElement('canvas');
    off.width = spec.columns;
    off.height = spec.bins;
    const g = off.getContext('2d');
    if (!g) return null;
    const img = g.createImageData(spec.columns, spec.bins);
    for (let c = 0; c < spec.columns; c++) {
      for (let b = 0; b < spec.bins; b++) {
        const [r, gr, bl] = colorFor(intensity(spec.db[c * spec.bins + b]));
        const o = ((spec.bins - 1 - b) * spec.columns + c) * 4;
        img.data[o] = r;
        img.data[o + 1] = gr;
        img.data[o + 2] = bl;
        img.data[o + 3] = 255;
      }
    }
    g.putImageData(img, 0, 0);
    return off;
  }, [spec]);

  useEffect(() => {
    const c = canvas.current;
    if (!c || !image) return;
    const dpr = window.devicePixelRatio || 1;
    const w = c.clientWidth;
    const h = c.clientHeight;
    c.width = w * dpr;
    c.height = h * dpr;
    const g = c.getContext('2d');
    if (!g) return;
    g.scale(dpr, dpr);
    g.imageSmoothingEnabled = true;
    g.drawImage(image, 0, 0, w, h);
    if (total > 0) {
      const x = (now / total) * w;
      g.fillStyle = 'rgba(255, 255, 255, 0.9)';
      g.fillRect(x - 0.5, 0, 1, h);
    }
  }, [image, now, total]);

  const ticks = [0, 2000, 4000, 6000, 8000].filter((hz) => hz <= spec.maxHz);
  return (
    <div className="basira-spec">
      <div className="basira-spec-axis" aria-hidden="true">
        {ticks.map((hz) => (
          <span key={hz} style={{ insetBlockEnd: `${(hz / spec.maxHz) * 100}%` }}>{hz === 0 ? '0' : `${hz / 1000}k`}</span>
        ))}
      </div>
      <div className="basira-spec-plot" onClick={onSeek} role="presentation"
        onMouseMove={(e) => {
          const r = e.currentTarget.getBoundingClientRect();
          const x = (e.clientX - r.left) / r.width;
          const y = (e.clientY - r.top) / r.height;
          setHover({ x: e.clientX - r.left, y: e.clientY - r.top, flip: x > 0.65, ...probe(spec, x, y) });
        }}
        onMouseLeave={() => setHover(null)}>
        <canvas ref={canvas} role="img" aria-label={t('analysis.audio.spectrogram', { hz: Math.round(spec.maxHz) })} />
        {hover && (
          <span className="basira-spec-tip" style={{ insetBlockStart: Math.max(0, hover.y - 28), ...(hover.flip ? { right: `calc(100% - ${hover.x - 8}px)` } : { left: hover.x + 8 }) }}>
            {timecode(hover.timeSec * 1000)} · {Math.round(hover.hz)} Hz · {hover.db.toFixed(0)} dB
          </span>
        )}
      </div>
    </div>
  );
}
