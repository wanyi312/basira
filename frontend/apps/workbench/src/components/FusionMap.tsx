import { PauseOutlined, CaretRightOutlined } from '@ant-design/icons';
import { useFormat } from '@basira/ui';
import { useQueries } from '@tanstack/react-query';
import { Alert, Button, Slider, Space, Typography } from 'antd';
import { useEffect, useMemo, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { biz } from '../biz';
import { clipTrack, TRACK_COLORS, windowChunks, type TimeWindow, type TrackPoint, type TrackRef } from '../fusion';
import { SituationMap, type MapTrack } from '../situation/SituationMap';

/** 航迹的颜色：按范围中的顺序取色。 */
export function trackColor(tracks: TrackRef[], key: string): string {
  const i = tracks.findIndex((t) => t.track_key === key);
  return TRACK_COLORS[(i < 0 ? 0 : i) % TRACK_COLORS.length];
}

/** 时间窗内各航迹的点：按 24 小时分段读取（与详情页签共用缓存）。 */
export function useTrackPoints(tracks: TrackRef[], window: TimeWindow, enabled = true) {
  const chunks = useMemo(() => windowChunks(window), [window]);
  const queries = useQueries({
    queries: tracks.flatMap((tr) =>
      chunks.map((c) => ({
        queryKey: ['track-points', tr.track_key, c.from, c.to],
        queryFn: () => biz.get<{ points: TrackPoint[]; truncated?: boolean }>(`/tracks/${encodeURIComponent(tr.track_key)}/points`, { from: c.from, to: c.to }),
        enabled,
        retry: false,
        staleTime: 5 * 60_000,
      })),
    ),
  });
  const data = queries.map((q) => q.data);
  const byKey = useMemo(() => {
    const m = new Map<string, TrackPoint[]>();
    tracks.forEach((tr, i) => {
      const pts: TrackPoint[] = [];
      chunks.forEach((_, j) => pts.push(...(data[i * chunks.length + j]?.points ?? [])));
      m.set(tr.track_key, pts);
    });
    return m;
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [tracks, chunks, ...data]);
  return {
    byKey,
    loading: queries.some((q) => q.isLoading),
    failed: queries.some((q) => q.isError),
    truncated: data.some((d) => d?.truncated),
  };
}

/**
 * 融合研判的地图（设计 11.1）：态势地图的底图和公开图层，叠加范围内的航迹；时刻滑块在时间窗内移动，
 * 航迹只画到该时刻，位置点为该时刻的最新位置。公开图层是实时数据，不随滑块变化。
 */
export function FusionMap({
  tracks,
  window,
  selected,
  onSelect,
  height = 520,
}: {
  tracks: TrackRef[];
  window: TimeWindow;
  selected: string | null;
  onSelect: (key: string) => void;
  height?: number;
}) {
  const { t } = useTranslation('wb');
  const f = useFormat();
  const { byKey, loading, failed, truncated } = useTrackPoints(tracks, window);
  const start = Date.parse(window.from);
  const end = Date.parse(window.to);
  const [at, setAt] = useState(end);
  const [playing, setPlaying] = useState(false);
  useEffect(() => {
    setAt(end);
    setPlaying(false);
  }, [start, end]);

  // 播放：约 30 秒走完整个时间窗
  const timer = useRef<number | null>(null);
  useEffect(() => {
    if (!playing) return;
    const step = Math.max(60_000, (end - start) / 300);
    timer.current = window_setInterval(() => {
      setAt((x) => {
        const next = x + step;
        if (next >= end) {
          setPlaying(false);
          return end;
        }
        return next;
      });
    }, 100);
    return () => {
      if (timer.current != null) clearInterval(timer.current);
    };
  }, [playing, start, end]);

  const mapTracks = useMemo<MapTrack[]>(
    () =>
      tracks.flatMap((tr) => {
        const { line, segments, head } = clipTrack(byKey.get(tr.track_key) ?? [], at, tr.kind);
        if (!line.length) return [];
        return [{
          key: tr.track_key,
          severity: 'low',
          color: trackColor(tracks, tr.track_key),
          selected: tr.track_key === selected,
          line: line.length === 1 ? [line[0], line[0]] : line,
          segments,
          head: head ? [head.lng, head.lat] : null,
        }];
      }),
    [tracks, byKey, at, selected],
  );
  const total = [...byKey.values()].reduce((a, p) => a + p.length, 0);
  const fitKey = `${window.from}|${window.to}|${tracks.map((x) => x.track_key).join(',')}|${loading ? 0 : total > 0 ? 1 : 0}`;

  return (
    <div>
      <SituationMap tracks={mapTracks} height={height} onTrack={onSelect} fitKey={fitKey} />
      <div dir="ltr" style={{ padding: '8px 12px' }}>
        <Space style={{ width: '100%' }} align="center">
          <Button
            size="small"
            icon={playing ? <PauseOutlined /> : <CaretRightOutlined />}
            aria-label={playing ? t('fusionWb.map.pause') : t('fusionWb.map.play')}
            onClick={() => {
              if (!playing && at >= end) setAt(start);
              setPlaying((p) => !p);
            }}
            disabled={total === 0}
          />
          <Typography.Text style={{ minWidth: 150, fontVariantNumeric: 'tabular-nums' }}>{f.dateTime(new Date(at).toISOString())}</Typography.Text>
        </Space>
        <Slider
          min={start}
          max={end}
          step={Math.max(1000, Math.round((end - start) / 1000))}
          value={at}
          onChange={(v: number) => {
            setPlaying(false);
            setAt(v);
          }}
          tooltip={{ formatter: (v) => (v == null ? '' : f.dateTime(new Date(v).toISOString())) }}
          aria-label={t('fusionWb.map.moment')}
        />
        <Space size={[12, 4]} wrap>
          {tracks.map((tr) => (
            <a key={tr.track_key} onClick={() => onSelect(tr.track_key)} style={{ fontWeight: tr.track_key === selected ? 600 : undefined }}>
              <span style={{ display: 'inline-block', width: 10, height: 10, borderRadius: 5, background: trackColor(tracks, tr.track_key), marginInlineEnd: 4 }} />
              <bdi>{tr.label || tr.track_key}</bdi>
              <Typography.Text type="secondary" style={{ fontSize: 12 }}> {t('fusionWb.map.points', { count: byKey.get(tr.track_key)?.length ?? 0 })}</Typography.Text>
            </a>
          ))}
        </Space>
        <div>
          <Typography.Text type="secondary" style={{ fontSize: 12 }}>
            {t('fusionWb.map.window', { from: f.dateTime(window.from), to: f.dateTime(window.to) })} {t('fusionWb.map.liveLayers')}
          </Typography.Text>
        </div>
        {!loading && total === 0 && tracks.length > 0 && (
          <Alert type="info" showIcon style={{ marginBlockStart: 6 }} message={failed ? t('fusionWb.map.failed') : t('fusionWb.map.noPoints')} />
        )}
        {truncated && <Alert type="warning" showIcon style={{ marginBlockStart: 6 }} message={t('fusionWb.map.truncated')} />}
      </div>
    </div>
  );
}

const window_setInterval = (fn: () => void, ms: number) => globalThis.setInterval(fn, ms) as unknown as number;
