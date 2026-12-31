import { api, newIdempotencyKey, type Row } from '@basira/api';
import { useRealtimeEvent, useSubscription } from '@basira/realtime';
import { AimOutlined, ReloadOutlined } from '@ant-design/icons';
import { DateTime, PartialNotice, SeverityTag, StatusTag, TierTag, useErrorMessage } from '@basira/ui';
import { useMutation, useQueries, useQuery, useQueryClient } from '@tanstack/react-query';
import { App, Button, Checkbox, Descriptions, Drawer, Empty, Input, Modal, Table, Tag, Typography } from 'antd';
import { useEffect, useMemo, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate } from 'react-router';
import { biz } from '../biz';
import type { Area } from '../components/MapView';
import type { FeatureProps } from '../situation/geojson';
import { splitAtJumps } from '../fusion';
import { SEVERITY_HEX, SituationMap, type BoxSelection, type MapAlert, type MapTrack } from '../situation/SituationMap';

interface Position {
  lat: number;
  lng: number;
  ts?: string;
  altitude_ft?: number | null;
  speed_kt?: number | null;
}

interface FeedAlert {
  id: string;
  rule_id: string;
  rule_name?: string | null;
  rule_type?: string | null;
  severity: string;
  status: string;
  title: string;
  subject: Row;
  hit_count: number;
  last_hit_at: string;
  version: number;
  position?: Position;
}

interface Target {
  track_key: string;
  track_kind?: string;
  callsign?: string | null;
  severity: string;
  alert_ids: string[];
  rules: string[];
  last_hit_at: string;
  position?: Position | null;
}

interface WorkItem {
  task_id: string;
  approval_id: string;
  biz_type: string;
  biz_id: string;
  title: string;
  node_name: string;
  submitter_name?: string;
  submitted_at?: string;
  due_at?: string | null;
}

interface OverviewData {
  alerts_open: Record<string, number>;
  todo_count: number;
  watched_entities: Row[];
  feed: FeedAlert[];
  targets: Target[];
  work_queue: WorkItem[];
  generated_at: string;
  partial: boolean;
  missing: string[];
}

interface Brief {
  summary?: string;
  model?: string;
  fallback: boolean;
  counts: Record<string, number>;
  targets: number;
  based_on_alerts: number;
  generated_at: string;
  error_code?: string;
}

const SEVERITIES = ['critical', 'high', 'medium', 'low'];
type RailTab = 'alerts' | 'targets' | 'queue';

/** 告警流中的目标名：航迹告警用呼号或航迹键，其他用告警标题。 */
function subjectName(a: FeedAlert): string {
  const s = a.subject ?? {};
  return String(s.callsign || s.track_key || s.label || s.name || '').trim() || a.title;
}

/** 当天只显示时分，否则显示月日时分。 */
function clock(iso: string | undefined, lang: string): string {
  if (!iso) return '';
  const d = new Date(iso);
  if (Number.isNaN(d.getTime())) return '';
  const today = new Date().toDateString() === d.toDateString();
  return new Intl.DateTimeFormat(lang, today ? { hour: '2-digit', minute: '2-digit', hour12: false } : { month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', hour12: false }).format(d);
}
const HEALTHY = new Set(['ONLINE']);
const DEGRADED = new Set(['DELAYED', 'DEGRADED']);

export default function Overview() {
  const { t, i18n } = useTranslation('wb');
  const { message } = App.useApp();
  const err = useErrorMessage();
  const nav = useNavigate();
  const qc = useQueryClient();
  const q = useQuery({ queryKey: ['overview'], queryFn: () => biz.get<OverviewData>('/overview'), refetchInterval: 60_000 });
  const sources = useQuery({ queryKey: ['source-status'], queryFn: () => api.get<Row[]>('/api/source/sources/status'), retry: false });
  const wl = useQuery({ queryKey: ['watchlists'], queryFn: () => biz.get<Row[]>('/watchlists'), retry: false });
  const d = q.data;

  // 实时告警：收到推送后稍等片刻重新取总览（同一批推送只取一次）
  useSubscription('alerts');
  const refetchTimer = useRef(0);
  useRealtimeEvent('alert.feed', () => {
    window.clearTimeout(refetchTimer.current);
    refetchTimer.current = window.setTimeout(() => void qc.invalidateQueries({ queryKey: ['overview'] }), 1500);
  });
  useEffect(() => () => window.clearTimeout(refetchTimer.current), []);

  const [sevFilter, setSevFilter] = useState<string>('all');
  const [tab, setTab] = useState<RailTab>('alerts');
  const [briefOpen, setBriefOpen] = useState(false);
  const [checked, setChecked] = useState<Set<string>>(new Set());
  const [focus, setFocus] = useState<{ lat: number; lng: number; at: number } | null>(null);
  const [feature, setFeature] = useState<FeatureProps | null>(null);
  const [box, setBox] = useState<BoxSelection | null>(null);
  const [ackOpen, setAckOpen] = useState<string[] | null>(null);
  const [ackReason, setAckReason] = useState('');

  const feed = useMemo(() => (d?.feed ?? []).filter((a) => sevFilter === 'all' || a.severity === sevFilter), [d?.feed, sevFilter]);
  const byId = useMemo(() => new Map((d?.feed ?? []).map((a) => [a.id, a])), [d?.feed]);

  const areas = useMemo<Area[]>(
    () =>
      (wl.data ?? [])
        .filter((w) => w.status === 'ACTIVE')
        .flatMap((w) => ((w.items as Row[]) ?? []).filter((i) => i.kind === 'AREA').map((i) => (i.area ?? i.value) as Area)),
    [wl.data],
  );

  const mapAlerts = useMemo<MapAlert[]>(
    () =>
      feed
        .filter((a) => a.position)
        .map((a) => ({ id: a.id, severity: a.severity, title: a.title, lat: a.position!.lat, lng: a.position!.lng })),
    [feed],
  );

  // 重点目标的近 2 小时航迹（最多 8 条）
  const targets = d?.targets ?? [];
  const trackQs = useQueries({
    queries: targets.slice(0, 8).map((tg) => ({
      queryKey: ['track', tg.track_key, tg.last_hit_at],
      queryFn: () => {
        const to = tg.last_hit_at ? new Date(new Date(tg.last_hit_at).getTime() + 10 * 60_000) : new Date();
        const from = new Date(to.getTime() - 2 * 3600_000);
        return biz.get<{ points: Row[] }>(`/tracks/${encodeURIComponent(tg.track_key)}/points`, {
          from: from.toISOString(),
          to: to.toISOString(),
        });
      },
      retry: false,
      staleTime: 60_000,
    })),
  });
  const trackData = trackQs.map((x) => x.data);
  const mapTracks = useMemo<MapTrack[]>(
    () =>
      targets.slice(0, 8).flatMap((tg, i) => {
        const pts = (trackData[i]?.points ?? []).map((p) => ({ ts: String(p.ts), lat: Number(p.lat), lng: Number(p.lng) }));
        const line = pts.filter((p) => Number.isFinite(p.lat) && Number.isFinite(p.lng)).map((p) => [p.lng, p.lat] as [number, number]);
        // 在跳点处断开（共用占位地址的另一架飞机或坏点），不画横跨的直线
        return line.length > 1 ? [{ key: tg.track_key, severity: tg.severity, line, segments: splitAtJumps(pts) }] : [];
      }),
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [targets, ...trackData],
  );

  // AI 简报：进入页面时生成一次，之后手动刷新
  const brief = useMutation({
    mutationFn: () => biz.post<Brief>('/overview/brief', { target: i18n.language.split('-')[0] }, newIdempotencyKey()),
  });
  const briefRequested = useRef(false);
  useEffect(() => {
    if (d && !briefRequested.current) {
      briefRequested.current = true;
      brief.mutate();
    }
  }, [d, brief]);

  const ack = useMutation({
    mutationFn: async ({ ids, reason }: { ids: string[]; reason: string }) => {
      let ok = 0;
      let failed = 0;
      for (const id of ids) {
        const a = byId.get(id);
        if (!a || a.status !== 'NEW') continue;
        try {
          await biz.post(`/alerts/${id}:acknowledge`, { reason, expected_version: a.version }, newIdempotencyKey());
          ok++;
        } catch {
          failed++;
        }
      }
      return { ok, failed };
    },
    onSuccess: ({ ok, failed }) => {
      if (failed) void message.warning(t('overview.ackPartial', { ok, failed }));
      else void message.success(t('overview.ackDone', { count: ok }));
      setAckOpen(null);
      setAckReason('');
      setChecked(new Set());
      void qc.invalidateQueries({ queryKey: ['overview'] });
    },
    onError: err,
  });

  const src = sources.data ?? [];
  const srcOnline = src.filter((s) => s.enabled !== false && HEALTHY.has(String(s.status))).length;
  const srcDegraded = src.filter((s) => s.enabled !== false && DEGRADED.has(String(s.status))).length;
  const open = d?.alerts_open ?? {};
  const severe = (Number(open.critical) || 0) + (Number(open.high) || 0);
  const ackable = (ids: string[]) => ids.filter((id) => byId.get(id)?.status === 'NEW');

  const kpis: { key: string; value: string | number; note: string; to?: string; tone?: string }[] = [
    {
      key: 'sources',
      value: sources.isError ? '—' : `${srcOnline}/${src.length}`,
      note: srcDegraded ? t('overview.kpi.degraded', { count: srcDegraded }) : t('overview.kpi.sourcesNote'),
      tone: srcDegraded ? 'warn' : undefined,
    },
    {
      key: 'severe',
      value: severe,
      note: t('overview.kpi.severeNote', { critical: Number(open.critical) || 0, high: Number(open.high) || 0 }),
      to: '/alerts',
      tone: Number(open.critical) ? 'crit' : severe ? 'warn' : undefined,
    },
    { key: 'open', value: (d?.feed ?? []).length, note: t('overview.kpi.openNote'), to: '/alerts' },
    { key: 'targets', value: targets.length, note: t('overview.kpi.targetsNote') },
    { key: 'todos', value: d?.todo_count ?? 0, note: t('overview.kpi.todosNote'), to: '/approvals' },
  ];

  const b = brief.data;
  const ruleBrief = b
    ? b.based_on_alerts === 0
      ? t('overview.brief.quiet')
      : t('overview.brief.rule', {
          total: b.based_on_alerts,
          critical: b.counts.critical ?? 0,
          high: b.counts.high ?? 0,
          targets: b.targets,
        })
    : '';

  const allFeed = d?.feed ?? [];
  const sevCounts = Object.fromEntries(SEVERITIES.map((s) => [s, allFeed.filter((a) => a.severity === s).length]));
  const queue = d?.work_queue ?? [];
  const tabs: { key: RailTab; count: number }[] = [
    { key: 'alerts', count: allFeed.length },
    { key: 'targets', count: targets.length },
    { key: 'queue', count: d?.todo_count ?? queue.length },
  ];
  const lang = i18n.language;

  return (
    <>
      <div className="basira-ov-console">
        <header className="basira-ov-top">
          <h1>{t('overview.title')}</h1>
          <div className="basira-ov-kpis">
            {kpis.map((k) => {
              const body = (
                <>
                  <span className="basira-ov-kpi-label">{t(`overview.kpi.${k.key}`)}</span>
                  <span className="basira-ov-kpi-value">{q.isLoading ? '…' : k.value}</span>
                  <span className="basira-ov-kpi-note">{k.note}</span>
                </>
              );
              return k.to ? (
                <Link key={k.key} to={k.to} className="basira-ov-kpi" data-tone={k.tone}>
                  {body}
                </Link>
              ) : (
                <div key={k.key} className="basira-ov-kpi" data-tone={k.tone}>
                  {body}
                </div>
              );
            })}
          </div>
          <div className="basira-ov-updated">
            {d?.generated_at && (
              <span>
                {t('overview.updated')} <time dateTime={d.generated_at}>{clock(d.generated_at, lang)}</time>
              </span>
            )}
            <Button
              size="small"
              type="text"
              icon={<ReloadOutlined spin={q.isFetching} />}
              onClick={() => void q.refetch()}
              aria-label={t('overview.refresh')}
              title={t('overview.refresh')}
            />
          </div>
        </header>
        {d?.partial && <PartialNotice missing={d.missing} onRetry={() => void q.refetch()} />}

        <div className="basira-ov-main">
          <section className="basira-ov-map" aria-label={t('overview.map')}>
            <SituationMap
              alerts={mapAlerts}
              tracks={mapTracks}
              areas={areas}
              focus={focus}
              height="100%"
              onAlert={(id) => nav(`/alerts/${id}`)}
              onFeature={setFeature}
              onBox={(s) => (s.alertIds.length || s.features.length ? setBox(s) : undefined)}
            />
          </section>

          <aside className="basira-ov-rail" aria-label={t('overview.rail')}>
            <section className="basira-ov-brief" aria-live="polite">
              <header>
                <h2>{t('overview.brief.title')}</h2>
                <span className="basira-ov-muted">
                  {b && !brief.isPending
                    ? b.fallback
                      ? b.based_on_alerts
                        ? t('overview.brief.byRule')
                        : null
                      : t('overview.brief.byModel', { model: b.model ?? '' })
                    : null}{' '}
                  {b?.generated_at && <time dateTime={b.generated_at}>{clock(b.generated_at, lang)}</time>}
                </span>
                <Button
                  size="small"
                  type="text"
                  icon={<ReloadOutlined spin={brief.isPending} />}
                  onClick={() => brief.mutate()}
                  aria-label={t('overview.brief.regenerate')}
                  title={t('overview.brief.regenerate')}
                />
              </header>
              {brief.isPending && !b ? (
                <p className="basira-ov-muted">{t('overview.brief.working')}</p>
              ) : brief.isError ? (
                <p className="basira-ov-muted">{t('overview.brief.failed')}</p>
              ) : b ? (
                <>
                  <p dir="auto" className="basira-ov-brief-text" data-open={briefOpen}>
                    {b.fallback ? ruleBrief : b.summary}
                  </p>
                  <button type="button" className="basira-linklike basira-ov-more" onClick={() => setBriefOpen((o) => !o)} aria-expanded={briefOpen}>
                    {briefOpen ? t('overview.brief.collapse') : t('overview.brief.expand')}
                  </button>
                </>
              ) : null}
            </section>

            <div className="basira-ov-tabs" role="tablist" aria-label={t('overview.rail')}>
              {tabs.map((x) => (
                <button
                  key={x.key}
                  type="button"
                  role="tab"
                  id={`ov-tab-${x.key}`}
                  aria-selected={tab === x.key}
                  aria-controls={`ov-panel-${x.key}`}
                  onClick={() => setTab(x.key)}
                >
                  {t(`overview.tab.${x.key}`)}
                  <span className="basira-ov-tab-count">{x.count}</span>
                </button>
              ))}
            </div>

            {tab === 'alerts' && (
              <div className="basira-ov-panel-body" role="tabpanel" id="ov-panel-alerts" aria-labelledby="ov-tab-alerts">
                <div className="basira-ov-chips" role="group" aria-label={t('overview.severityFilter')}>
                  <button type="button" aria-pressed={sevFilter === 'all'} onClick={() => setSevFilter('all')}>
                    {t('overview.all')} {allFeed.length}
                  </button>
                  {SEVERITIES.filter((s) => sevCounts[s] > 0).map((s) => (
                    <button
                      key={s}
                      type="button"
                      aria-pressed={sevFilter === s}
                      style={{ ['--sev' as string]: SEVERITY_HEX[s] }}
                      onClick={() => setSevFilter(sevFilter === s ? 'all' : s)}
                    >
                      {t(`common:severity.${s}`)} {sevCounts[s]}
                    </button>
                  ))}
                </div>
                {checked.size > 0 && (
                  <div className="basira-ov-batch">
                    <span>{t('overview.selected', { count: checked.size })}</span>
                    <Button size="small" type="primary" disabled={!ackable([...checked]).length} onClick={() => setAckOpen([...checked])}>
                      {t('overview.ack')}
                    </Button>
                    <Button size="small" onClick={() => setChecked(new Set())}>
                      {t('overview.clear')}
                    </Button>
                  </div>
                )}
                <ol className="basira-ov-list">
                  {feed.length === 0 && (
                    <li className="basira-ov-empty">
                      <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('overview.feedEmpty')} />
                    </li>
                  )}
                  {feed.map((a) => (
                    <li key={a.id} className="basira-ov-alert" style={{ ['--sev' as string]: SEVERITY_HEX[a.severity] }}>
                      <Checkbox
                        checked={checked.has(a.id)}
                        aria-label={a.title}
                        onChange={(e) => {
                          const n = new Set(checked);
                          if (e.target.checked) n.add(a.id);
                          else n.delete(a.id);
                          setChecked(n);
                        }}
                      />
                      <div className="basira-ov-alert-body">
                        <div className="basira-ov-alert-line">
                          <Link to={`/alerts/${a.id}`} className="basira-ov-alert-subject" title={a.title}>
                            <bdi>{subjectName(a)}</bdi>
                          </Link>
                          <time dateTime={a.last_hit_at}>{clock(a.last_hit_at, lang)}</time>
                        </div>
                        <div className="basira-ov-alert-meta">
                          <span className="basira-ov-sev">{t(`common:severity.${a.severity}`)}</span>
                          <span dir="auto" className="basira-ov-rule">
                            {a.rule_name || a.title}
                          </span>
                          {a.status !== 'NEW' && <StatusTag value={a.status} />}
                          {a.hit_count > 1 && <span>{t('overview.hits', { count: a.hit_count })}</span>}
                        </div>
                      </div>
                      {a.position && (
                        <Button
                          size="small"
                          type="text"
                          icon={<AimOutlined />}
                          aria-label={t('overview.locate')}
                          title={t('overview.locate')}
                          onClick={() => setFocus({ lat: a.position!.lat, lng: a.position!.lng, at: Date.now() })}
                        />
                      )}
                    </li>
                  ))}
                </ol>
              </div>
            )}

            {tab === 'targets' && (
              <div className="basira-ov-panel-body" role="tabpanel" id="ov-panel-targets" aria-labelledby="ov-tab-targets">
                {targets.length === 0 ? (
                  <p className="basira-ov-muted basira-ov-pad">{t('overview.noTargets')}</p>
                ) : (
                  <ul className="basira-ov-targets">
                    {targets.slice(0, 50).map((tg) => (
                      <li key={tg.track_key} style={{ ['--sev' as string]: SEVERITY_HEX[tg.severity] }}>
                        <button
                          type="button"
                          disabled={!tg.position}
                          onClick={() => tg.position && setFocus({ lat: tg.position.lat, lng: tg.position.lng, at: Date.now() })}
                        >
                          <span className="basira-ov-alert-line">
                            <bdi className="basira-ov-target-name">{tg.callsign || tg.track_key}</bdi>
                            <span className="basira-ov-muted">
                              {tg.position?.speed_kt != null ? `${Math.round(tg.position.speed_kt)} kt` : ''}
                              {tg.position?.altitude_ft != null ? `  ${Math.round(tg.position.altitude_ft).toLocaleString()} ft` : ''}
                            </span>
                          </span>
                          <span className="basira-ov-muted">
                            {t('overview.targetAlerts', { count: tg.alert_ids.length })}
                            {tg.rules.length ? ` / ${tg.rules.slice(0, 2).join('、')}` : ''}
                          </span>
                        </button>
                      </li>
                    ))}
                  </ul>
                )}
              </div>
            )}

            {tab === 'queue' && (
              <div className="basira-ov-panel-body" role="tabpanel" id="ov-panel-queue" aria-labelledby="ov-tab-queue">
                {queue.length === 0 ? (
                  <p className="basira-ov-muted basira-ov-pad">{t('overview.queueEmpty')}</p>
                ) : (
                  <ul className="basira-ov-queue">
                    {queue.slice(0, 30).map((w) => (
                      <li key={w.task_id}>
                        <Link to={`/approvals?approval=${w.approval_id}&task=${w.task_id}`}>
                          <span dir="auto">{w.title}</span>
                        </Link>
                        <span className="basira-ov-muted">
                          {t(`approvals.type.${w.biz_type}`, { defaultValue: w.biz_type })} / <span dir="auto">{w.node_name}</span>
                          {w.due_at ? (
                            <>
                              {' '}
                              / {t('overview.due')} <DateTime value={w.due_at} />
                            </>
                          ) : null}
                        </span>
                      </li>
                    ))}
                  </ul>
                )}
                <Link to="/approvals" className="basira-ov-pad basira-ov-all-link">
                  {t('overview.allTodos', { count: d?.todo_count ?? 0 })}
                </Link>
              </div>
            )}
          </aside>
        </div>
      </div>

      <div className="basira-ov-lower">
        <section className="basira-ov-panel">
          <header>
            <h2>{t('overview.watched')}</h2>
          </header>
          {(d?.watched_entities ?? []).length === 0 ? (
            <p className="basira-ov-muted">{t('overview.noWatched')}</p>
          ) : (
            <ul className="basira-ov-queue">
              {(d?.watched_entities ?? []).map((e) => (
                <li key={String(e.id)}>
                  <Link to={`/entities/${String(e.id)}`}>
                    <span dir="auto">{String(e.label)}</span>
                  </Link>
                  <TierTag tier={String(e.tier)} />
                </li>
              ))}
            </ul>
          )}
        </section>
        <section className="basira-ov-panel">
          <header>
            <h2>{t('overview.sources')}</h2>
          </header>
          {sources.isError ? (
            <Tag>{t('overview.sourcesUnavailable')}</Tag>
          ) : (
            <Table<Row>
              size="small"
              rowKey={(r) => String(r.id ?? r.code)}
              pagination={{ pageSize: 8, size: 'small', hideOnSinglePage: true }}
              dataSource={src}
              columns={[
                { title: t('overview.source'), render: (_, r) => <bdi>{String(r.name ?? r.code ?? r.id)}</bdi> },
                { title: t('common:field.status'), render: (_, r) => <StatusTag value={String(r.status ?? '')} /> },
                { title: t('overview.lastRun'), render: (_, r) => <DateTime value={String(r.last_success_at ?? '')} /> },
              ]}
            />
          )}
        </section>
      </div>

      <Drawer open={!!feature} width={420} title={feature?.label} onClose={() => setFeature(null)} destroyOnHidden>
        {feature && (
          <>
            <Descriptions size="small" column={1}>
              <Descriptions.Item label={t('situation.detail.layer')}>{t(`situation.layer.${feature.layerId}`)}</Descriptions.Item>
              {feature.source && <Descriptions.Item label={t('situation.detail.source')}>{feature.source}</Descriptions.Item>}
              {feature.timestamp && <Descriptions.Item label={t('situation.detail.time')}>{feature.timestamp}</Descriptions.Item>}
              {feature.speedKt > 0 && <Descriptions.Item label={t('situation.detail.speed')}>{Math.round(feature.speedKt)} kt</Descriptions.Item>}
              {feature.altitude != null && <Descriptions.Item label={t('situation.detail.altitude')}>{Math.round(feature.altitude)}</Descriptions.Item>}
              {feature.mode !== 'reported' && (
                <Descriptions.Item label={t('situation.detail.position')}>{t(`situation.mode.${feature.mode}`)}</Descriptions.Item>
              )}
            </Descriptions>
            {feature.description && (
              <p dir="auto" style={{ marginBlock: 12 }}>
                {feature.description}
              </p>
            )}
            {feature.url && (
              <a href={feature.url} target="_blank" rel="noreferrer noopener">
                {t('situation.detail.open')}
              </a>
            )}
            <Typography.Title level={5} style={{ marginBlockStart: 16 }}>
              {t('situation.detail.raw')}
            </Typography.Title>
            <pre className="basira-sitmap-raw">{pretty(feature.raw)}</pre>
            <Typography.Paragraph type="secondary">{t('situation.detail.public')}</Typography.Paragraph>
          </>
        )}
      </Drawer>

      <Drawer open={!!box} width={460} title={t('overview.box.title')} onClose={() => setBox(null)} destroyOnHidden>
        {box && (
          <>
            <Typography.Title level={5}>{t('overview.box.alerts', { count: box.alertIds.length })}</Typography.Title>
            <ul className="basira-ov-queue">
              {box.alertIds.map((id) => {
                const a = byId.get(id);
                return (
                  <li key={id}>
                    <Link to={`/alerts/${id}`}>
                      <span dir="auto">{a?.title ?? id}</span>
                    </Link>
                    {a && <SeverityTag value={a.severity} />}
                  </li>
                );
              })}
            </ul>
            {box.alertIds.length > 0 && (
              <Button
                size="small"
                type="primary"
                disabled={!ackable(box.alertIds).length}
                onClick={() => setAckOpen(box.alertIds)}
                style={{ marginBlockEnd: 16 }}
              >
                {t('overview.ack')}
              </Button>
            )}
            <Typography.Title level={5}>{t('overview.box.features', { count: box.features.length })}</Typography.Title>
            <ul className="basira-ov-queue">
              {box.features.slice(0, 60).map((f) => (
                <li key={`${f.layerId}:${f.id}`}>
                  <button type="button" className="basira-linklike" onClick={() => setFeature(f)}>
                    <span dir="auto">{f.label}</span>
                  </button>
                  <span className="basira-ov-muted">{t(`situation.layer.${f.layerId}`)}</span>
                </li>
              ))}
            </ul>
          </>
        )}
      </Drawer>

      <Modal
        open={!!ackOpen}
        title={t('overview.ackTitle', { count: ackOpen ? ackable(ackOpen).length : 0 })}
        okText={t('overview.ack')}
        okButtonProps={{ disabled: !ackReason.trim(), loading: ack.isPending }}
        onOk={() => ackOpen && ack.mutate({ ids: ackable(ackOpen), reason: ackReason.trim() })}
        onCancel={() => setAckOpen(null)}
        destroyOnHidden
      >
        <Input.TextArea
          value={ackReason}
          onChange={(e) => setAckReason(e.target.value)}
          placeholder={t('overview.ackReason')}
          autoSize={{ minRows: 2, maxRows: 5 }}
          maxLength={500}
        />
      </Modal>
    </>
  );
}

function pretty(raw: string): string {
  try {
    return JSON.stringify(JSON.parse(raw), null, 2);
  } catch {
    return raw;
  }
}
