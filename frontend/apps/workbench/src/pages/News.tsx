import { api } from '@basira/api';
import { ClassificationTag, DateTime, PageHeader, StatusTag, useErrorMessage, useUrlParam } from '@basira/ui';
import { useInfiniteQuery, useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Alert, Button, Empty, Input, Select, Space, Spin, Tag, Typography, theme } from 'antd';
import { CloseOutlined, ExportOutlined, FileSearchOutlined, ReloadOutlined, TranslationOutlined } from '@ant-design/icons';
import { claimColor, crossPlatformEvents, EVENT_HOURS, firstReport, verdictColor, type EventGroup, type FactCheck, type FactSourceRef, type SameEvent } from '../sameEvent';
import { type CSSProperties, type ReactNode, useEffect, useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router';
import { biz } from '../biz';
import { RiskBreakdown, RiskTag, useRisk, type RiskLevel, type RiskScore } from '../components/Risk';
import { failingOutlets, matchingSourceIds, newsCounts, newsSources, outletKey, sourceHealth, uniq, type NewsSource as SourceStatus } from '../news';
import { translationFor, useUiLang } from '../translation';

interface Article {
  id: string;
  source_id: string | null;
  url: string | null;
  title: string | null;
  language: string | null;
  captured_at: string;
  author: string | null;
  summary: string | null;
  translation: string | null;
  translation_lang: string | null;
  /** 多语言译文：标题、全文。 */
  title_translations?: Record<string, string> | null;
  translations?: Record<string, string> | null;
  /** 新闻配图中识别出的文字（OCR）及其译文：不并入正文译文，单独一节，默认收起。 */
  picture_text?: string | null;
  picture_translations?: Record<string, string> | null;
  classification?: string | null;
}

interface Page {
  items: Article[];
  has_more: boolean;
  next_before: string | null;
}

const PAGE = 50;
/** 风险视图的时间范围（小时）。 */
const RISK_HOURS = 24 * 7;

interface RiskSummary {
  hours: number;
  levels: Record<RiskLevel, number>;
  top_rules: { rule_id: string; name: string; count: number }[];
  watched_entities: number;
  weighted_rules: number;
}

/**
 * 媒体信源：按信源浏览已采集的公开新闻（与演示系统“态势总览 → 媒体信源”的版式一致：
 * 状态标识、统计卡、筛选栏、带媒体色条的列表、右侧详情面板）。
 * 新闻由信源服务按配置的 RSS 周期采集，归 PUBLIC，所有组织可读；这里只读取，不触发采集。
 */
export default function News() {
  const { t, i18n } = useTranslation('wb');
  const uiLang = useUiLang();
  const { token } = theme.useToken();
  const ar = i18n.language.startsWith('ar');
  const [q, setQ] = useUrlParam('q');
  const [outlet, setOutlet] = useUrlParam('outlet');
  const [region, setRegion] = useUrlParam('region');
  const [category, setCategory] = useUrlParam('category');
  const [sort, setSort] = useUrlParam('sort', 'newest');
  const [selectedId, setSelectedId] = useUrlParam('a');
  const [panel, setPanel] = useUrlParam('panel');
  // 风险视图：只看该级别及以上的文章（doc/风险分制设计.md）
  const [riskLevel, setRiskLevel] = useUrlParam('risk');

  const sources = useQuery({
    queryKey: ['source-status'],
    queryFn: () => api.get<SourceStatus[]>('/api/source/sources/status'),
    refetchInterval: 60_000,
  });
  const news = useMemo(() => newsSources(sources.data ?? []), [sources.data]);
  const byId = useMemo(() => new Map(news.map((s) => [s.id, s])), [news]);
  const outletOf = (s: SourceStatus) => (ar && s.display?.outlet_ar) || s.display?.outlet || s.name;
  const regionOf = (r?: string) => {
    if (!r) return undefined;
    const s = news.find((x) => x.display?.region === r);
    return (ar && s?.display?.region_ar) || t(`news.reg.${r}`, { defaultValue: r });
  };
  const categoryOf = (c?: string) => (c ? t(`news.cat.${c}`, { defaultValue: c }) : undefined);

  // 筛选项只列启用的信源（停用的信源以前采集的文章仍在列表中）
  const active = useMemo(() => news.filter((s) => s.enabled !== false), [news]);
  const outlets = useMemo(() => uniq(active.map(outletKey)), [active]);
  const regions = useMemo(() => uniq(active.map((s) => s.display?.region)), [active]);
  const categories = useMemo(() => uniq(active.map((s) => s.display?.category)), [active]);

  // 筛选条件都落在信源上：取满足条件的信源 ID 交给数据接口
  const ids = useMemo(() => matchingSourceIds(news, { outlet, region, category }), [news, outlet, region, category]);
  const allIds = useMemo(() => news.map((s) => s.id).sort(), [news]);

  const riskSummary = useQuery({
    queryKey: ['risk-summary', 'news'],
    queryFn: () => biz.get<RiskSummary>('/risk/summary', { source_type: 'news', hours: RISK_HOURS }),
    refetchInterval: 60_000,
  });
  // 风险视图：业务服务按分数选出文章，再从数据服务取这些文章（同样受信源、关键词筛选）
  const riskList = useQuery({
    queryKey: ['risk-assets', 'news', riskLevel],
    enabled: !!riskLevel,
    queryFn: () => biz.get<RiskScore[]>('/risk/assets', { source_type: 'news', level: riskLevel, hours: RISK_HOURS, limit: 100 }),
  });
  const riskIds = useMemo(() => (riskList.data ?? []).map((r) => r.asset_id), [riskList.data]);
  const riskArticles = useQuery({
    queryKey: ['news-risk', ids, q, riskIds],
    enabled: !!riskLevel && ids.length > 0 && riskIds.length > 0,
    queryFn: () => biz.get<Page>('/assets', { source_type: 'news', source_id: ids.join(','), ids: riskIds.join(','), q, limit: 100 }),
  });

  const articles = useInfiniteQuery({
    queryKey: ['news', ids, q],
    enabled: ids.length > 0 && !riskLevel,
    initialPageParam: undefined as string | undefined,
    queryFn: ({ pageParam }) =>
      biz.get<Page>('/assets', { source_type: 'news', source_id: ids.join(','), q, before: pageParam, limit: PAGE }),
    getNextPageParam: (p) => (p.has_more ? p.next_before ?? undefined : undefined),
  });
  // 统计卡：不受筛选影响，取全部新闻信源最新的 100 篇
  const latest = useQuery({
    queryKey: ['news-latest', allIds],
    enabled: allIds.length > 0,
    queryFn: () => biz.get<Page>('/assets', { source_type: 'news', source_id: allIds.join(','), limit: 100 }),
    refetchInterval: 60_000,
  });
  const items = useMemo(() => {
    if (riskLevel) {
      // 按风险分从高到低（与风险队列的顺序一致）
      const order = new Map(riskIds.map((id, i) => [id, i]));
      return [...(riskArticles.data?.items ?? [])].sort((a, b) => (order.get(a.id) ?? 0) - (order.get(b.id) ?? 0));
    }
    const all = (articles.data?.pages ?? []).flatMap((p) => p.items);
    return sort === 'oldest' ? [...all].reverse() : all;
  }, [articles.data, sort, riskLevel, riskIds, riskArticles.data]);
  const risk = useRisk(items.map((a) => a.id));
  // 跨平台同发现：近 24 小时由 2 个及以上媒体报道的事件（doc/跨平台同发现设计.md）
  const eventsQ = useQuery({
    queryKey: ['news-events', EVENT_HOURS],
    queryFn: () => biz.post<{ groups: EventGroup[] }>('/assets/correlations', { hours: EVENT_HOURS, source_types: ['news'] }),
    refetchInterval: 300_000,
  });
  const events = useMemo(() => crossPlatformEvents(eventsQ.data?.groups ?? []), [eventsQ.data]);
  // 从事件或其他报道打开的文章可能不在当前列表中（被筛选掉或较早）：单独读取
  const listed = items.find((a) => a.id === selectedId);
  const single = useQuery({
    queryKey: ['news-article', selectedId],
    queryFn: () => biz.get<Article>(`/assets/${encodeURIComponent(selectedId!)}`),
    enabled: !!selectedId && !listed && !(riskLevel ? riskList.isLoading || riskArticles.isLoading : articles.isLoading),
  });
  const selected = listed ?? single.data;
  const listError = riskLevel ? riskList.isError || riskArticles.isError : articles.isError;
  const listLoading = riskLevel ? riskList.isLoading || (riskIds.length > 0 && riskArticles.isLoading) : articles.isLoading;
  const levels = riskSummary.data?.levels;
  const toggleRisk = (l: RiskLevel) => setRiskLevel(riskLevel === l ? undefined : l);
  const counts = newsCounts(latest.data?.items ?? [], latest.data?.has_more ?? false, new Date());
  const health = sourceHealth(active);
  const down = failingOutlets(news, outletOf);
  const lastFetch = news.map((s) => s.last_success_at).filter(Boolean).sort().at(-1);
  const live = health.ok > 0;

  const refresh = () => {
    void sources.refetch();
    void latest.refetch();
    void articles.refetch();
    void riskSummary.refetch();
    void eventsQ.refetch();
    if (riskLevel) void riskList.refetch();
  };
  const open = (id: string) => {
    setPanel(undefined);
    setSelectedId(id);
  };
  const togglePanel = (name = 'sources') => {
    setSelectedId(undefined);
    setPanel(panel === name ? undefined : name);
  };

  const vars = {
    '--news-surface': token.colorBgContainer,
    '--news-surface-2': token.colorFillQuaternary,
    '--news-border': token.colorBorderSecondary,
    '--news-strong': token.colorBorder,
    '--news-ok': token.colorSuccess,
    '--news-warn': token.colorWarning,
    '--news-bad': token.colorError,
    '--news-primary': token.colorPrimary,
  } as CSSProperties;

  return (
    <div className="basira-news" style={vars}>
      <PageHeader
        title={
          <Space size={8} align="center">
            {t('news.title')}
            <ClassificationTag value="UNCLASSIFIED" />
            {!sources.isLoading && (
              <span className={`basira-news-live ${live ? 'is-live' : 'is-down'}`} title={live ? t('news.liveHint') : t('news.downHint')}>
                {live ? t('news.live') : t('news.unavailable')}
              </span>
            )}
          </Space>
        }
        extra={
          <Space wrap>
            {lastFetch && (
              <Typography.Text type="secondary">{t('news.lastFetch')} <DateTime value={lastFetch} /></Typography.Text>
            )}
            <Button icon={<ReloadOutlined />} onClick={refresh} loading={articles.isFetching && !articles.isFetchingNextPage}>
              {t('news.refresh')}
            </Button>
          </Space>
        }
      />

      <div className="basira-news-stats">
        <Stat label={t('news.stat.today')} value={counts.today} />
        <Stat label={t('news.stat.lastHour')} value={counts.lastHour} />
        <Stat label={t('news.stat.online')} value={health.ok} suffix={` / ${health.total}`} tone="ok"
          active={panel === 'sources'} onClick={() => togglePanel()} hint={t('news.stat.openHealth')} />
        <Stat label={t('news.stat.failing')} value={health.failing} tone={health.failing ? 'bad' : undefined}
          active={panel === 'sources'} onClick={() => togglePanel()} hint={t('news.stat.openHealth')} />
        <Stat label={t('news.stat.events')} value={eventsQ.isError ? '—' : events.length} tone={events.length ? 'warn' : undefined}
          active={panel === 'events'} onClick={() => togglePanel('events')} hint={t('news.stat.eventsHint', { hours: EVENT_HOURS })} />
        <Stat label={t('news.stat.outlets')} value={outlets.length} />
        <Stat label={t('news.stat.regions')} value={regions.length} />
        {levels && (riskSummary.data?.weighted_rules ?? 0) > 0 && (
          <>
            <Stat label={t('news.stat.riskHigh')} value={levels.critical + levels.high} tone={levels.critical + levels.high ? 'bad' : undefined}
              active={riskLevel === 'high'} onClick={() => toggleRisk('high')} hint={t('news.stat.riskHint')} />
            <Stat label={t('news.stat.riskMedium')} value={levels.medium} tone={levels.medium ? 'warn' : undefined}
              active={riskLevel === 'medium'} onClick={() => toggleRisk('medium')} hint={t('news.stat.riskHint')} />
            <Stat label={t('news.stat.riskLow')} value={levels.low}
              active={riskLevel === 'low'} onClick={() => toggleRisk('low')} hint={t('news.stat.riskHint')} />
            <Stat label={t('news.stat.watched')} value={riskSummary.data?.watched_entities ?? 0} />
          </>
        )}
      </div>

      <div className="basira-news-toolbar">
        <Input.Search allowClear aria-label={t('news.keyword')} placeholder={t('news.keyword')} defaultValue={q}
          onSearch={(v) => setQ(v.trim() || undefined)} style={{ width: 240 }} />
        <Select allowClear aria-label={t('news.outlet')} placeholder={t('news.allOutlets')} style={{ width: 160 }} value={outlet} onChange={setOutlet}
          options={outlets.map((o) => {
            const s = news.find((x) => outletKey(x) === o);
            return { value: o, label: s ? outletOf(s) : o };
          })} />
        <Select allowClear aria-label={t('news.region')} placeholder={t('news.allRegions')} style={{ width: 140 }} value={region} onChange={setRegion}
          options={regions.map((r) => ({ value: r, label: regionOf(r) }))} />
        <Select allowClear aria-label={t('news.category')} placeholder={t('news.allCategories')} style={{ width: 140 }} value={category} onChange={setCategory}
          options={categories.map((c) => ({ value: c, label: categoryOf(c) }))} />
        <Select aria-label={t('news.risk.filter')} style={{ width: 150 }} value={riskLevel ?? ''} onChange={(v) => setRiskLevel(v || undefined)}
          options={[
            { value: '', label: t('news.risk.all') },
            { value: 'low', label: t('news.risk.any') },
            { value: 'medium', label: t('news.risk.medium') },
            { value: 'high', label: t('news.risk.high') },
            { value: 'critical', label: t('news.risk.critical') },
          ]} />
        {!riskLevel && (
          <Select aria-label={t('news.sort')} style={{ width: 120 }} value={sort} onChange={setSort}
            options={[{ value: 'newest', label: t('news.newest') }, { value: 'oldest', label: t('news.oldest') }]} />
        )}
        <Typography.Text type="secondary" style={{ marginInlineStart: 'auto' }}>
          {riskLevel ? t('news.risk.count', { count: items.length, days: RISK_HOURS / 24 })
            : articles.hasNextPage ? t('news.countMore', { count: items.length }) : t('news.count', { count: items.length })}
        </Typography.Text>
      </div>

      {riskLevel && (riskSummary.data?.top_rules.length ?? 0) > 0 && (
        <div className="basira-news-chips" style={{ marginBlockEnd: 12 }} aria-label={t('news.risk.topRules')}>
          <Typography.Text type="secondary">{t('news.risk.topRules')}</Typography.Text>
          {riskSummary.data!.top_rules.map((r) => (
            <span key={r.rule_id} className="basira-chip" dir="auto">{r.name} · {r.count}</span>
          ))}
        </div>
      )}

      {down.length > 0 && (
        <Alert type="warning" showIcon style={{ marginBlockEnd: 12 }}
          message={t('news.down', { names: down.join(ar ? '، ' : i18n.language.startsWith('zh') ? '、' : ', ') })} />
      )}

      <div className="basira-news-body">
        <main className="basira-news-main">
          {sources.isError ? (
            <Alert type="error" showIcon message={t('overview.sourcesUnavailable')} />
          ) : sources.isLoading ? (
            <Spin />
          ) : news.length === 0 ? (
            <Empty description={t('news.noSources')} />
          ) : ids.length === 0 ? (
            <Empty description={t('news.noMatchSources')} />
          ) : listError ? (
            <Alert type="error" showIcon message={t('news.loadFailed')} />
          ) : listLoading ? (
            <div style={{ padding: 24, textAlign: 'center' }}><Spin /></div>
          ) : items.length === 0 ? (
            <Empty style={{ padding: 24 }} description={riskLevel
              ? ((riskSummary.data?.weighted_rules ?? 0) === 0 ? t('news.risk.noRules') : t('news.risk.none', { days: RISK_HOURS / 24 }))
              : q ? t('news.noMatch') : t('news.empty')} />
          ) : (
            <ul className="basira-news-list" aria-label={t('news.title')}>
              {items.map((a) => {
                const s = a.source_id ? byId.get(a.source_id) : undefined;
                return (
                  <li key={a.id}>
                    <button type="button" className="basira-news-row" aria-current={a.id === selectedId ? 'true' : undefined}
                      style={{ borderInlineStartColor: s?.display?.color ?? token.colorBorder }} onClick={() => open(a.id)}>
                      <span className="basira-news-title" dir="auto" lang={a.language ?? undefined}>{a.title || t('news.untitled')}</span>
                      {(() => {
                        const tr = translationFor({ translations: a.title_translations }, uiLang, a.language);
                        return tr ? <span className="basira-tr-title" dir="auto" lang={uiLang}>{tr}</span> : null;
                      })()}
                      <span className="basira-news-meta">
                        <RiskTag risk={risk.byId.get(a.id)} plain />
                        <DateTime value={a.captured_at} />
                        <span>{s ? outletOf(s) : a.source_id}</span>
                        {a.language && <span>{a.language}</span>}
                        {a.author && <span dir="auto">{a.author}</span>}
                      </span>
                      {a.summary && <span className="basira-news-summary" dir="auto">{a.summary}</span>}
                      {(s?.display?.region || s?.display?.category) && (
                        <span className="basira-news-chips">
                          {s?.display?.region && <span className="basira-chip">{regionOf(s.display.region)}</span>}
                          {s?.display?.category && <span className="basira-chip">{categoryOf(s.display.category)}</span>}
                        </span>
                      )}
                    </button>
                  </li>
                );
              })}
            </ul>
          )}
          {!riskLevel && articles.hasNextPage && (
            <div style={{ padding: 12, textAlign: 'center' }}>
              <Button onClick={() => void articles.fetchNextPage()} loading={articles.isFetchingNextPage}>{t('news.more')}</Button>
            </div>
          )}
        </main>
        {panel === 'sources' ? (
          <SourceHealth sources={news} outletName={outletOf} regionName={regionOf} onClose={() => setPanel(undefined)} />
        ) : panel === 'events' ? (
          <CrossPlatform events={events} loading={eventsQ.isLoading} failed={eventsQ.isError} sources={byId} outletName={outletOf}
            onOpen={open} onClose={() => setPanel(undefined)} />
        ) : selected ? (
          <ArticleDetail
            key={selected.id}
            article={selected}
            risk={risk.byId.get(selected.id)}
            source={selected.source_id ? byId.get(selected.source_id) : undefined}
            outletName={outletOf}
            regionName={regionOf}
            categoryName={categoryOf}
            sources={byId}
            onOpen={open}
            onClose={() => setSelectedId(undefined)}
          />
        ) : null}
      </div>
    </div>
  );
}

function Stat({ label, value, suffix, tone, active, onClick, hint }: {
  label: string;
  value: number | string;
  suffix?: string;
  tone?: 'ok' | 'bad' | 'warn';
  active?: boolean;
  onClick?: () => void;
  hint?: string;
}) {
  const body = (
    <>
      <span className="basira-stat-label">{label}</span>
      <span className={`basira-stat-value${tone ? ` is-${tone}` : ''}`}>
        {value}{suffix && <span className="basira-stat-suffix">{suffix}</span>}
      </span>
    </>
  );
  return onClick ? (
    <button type="button" className="basira-stat is-button" aria-pressed={active} title={hint} onClick={onClick}>{body}</button>
  ) : (
    <div className="basira-stat">{body}</div>
  );
}

function Panel({ title, meta, onClose, actions, children }: {
  title: ReactNode;
  meta?: ReactNode;
  onClose: () => void;
  actions?: ReactNode;
  children: ReactNode;
}) {
  const { t } = useTranslation('wb');
  return (
    <aside className="basira-news-panel">
      <div className="basira-news-panel-head">
        <div style={{ minWidth: 0 }}>
          <Typography.Title level={5} dir="auto" style={{ margin: 0 }}>{title}</Typography.Title>
          {meta && <div className="basira-news-meta" style={{ marginBlockStart: 6 }}>{meta}</div>}
        </div>
        <Button type="text" size="small" icon={<CloseOutlined />} aria-label={t('news.close')} onClick={onClose} />
      </div>
      <div className="basira-news-panel-body">{children}</div>
      {actions && <div className="basira-news-panel-actions">{actions}</div>}
    </aside>
  );
}

function Section({ label, children }: { label: ReactNode; children: ReactNode }) {
  return (
    <section className="basira-news-section">
      <h3 className="basira-section-label">{label}</h3>
      {children}
    </section>
  );
}

/** 信源健康状态（演示系统“Active Sources”卡打开的面板）。 */
function SourceHealth({ sources, outletName, regionName, onClose }: {
  sources: SourceStatus[];
  outletName: (s: SourceStatus) => string;
  regionName: (r?: string) => string | undefined;
  onClose: () => void;
}) {
  const { t } = useTranslation('wb');
  const h = sourceHealth(sources.filter((s) => s.enabled !== false));
  const order = (s: SourceStatus) => (s.enabled === false ? 3 : s.status === 'OFFLINE' || s.status === 'DEGRADED' ? 0 : 1);
  const list = [...sources].sort((a, b) => order(a) - order(b) || outletName(a).localeCompare(outletName(b)));
  return (
    <Panel
      title={t('news.health.title')}
      meta={<>
        <span className="is-ok">{t('news.health.ok', { count: h.ok })}</span>
        <span className="is-bad">{t('news.health.failing', { count: h.failing })}</span>
        <span>{t('news.health.disabled', { count: sources.length - h.total })}</span>
      </>}
      onClose={onClose}
    >
      <Typography.Paragraph type="secondary" style={{ fontSize: 12 }}>{t('news.health.hint')}</Typography.Paragraph>
      {list.map((s) => (
        <div key={s.id} className="basira-health-row" style={{ opacity: s.enabled === false ? 0.55 : 1 }}>
          <span className={`basira-dot ${s.enabled === false ? '' : s.status === 'OFFLINE' || s.status === 'DEGRADED' ? 'is-bad' : s.status === 'DELAYED' ? 'is-warn' : 'is-ok'}`} />
          <div style={{ minWidth: 0, flex: 1 }}>
            <div className="basira-health-name">
              <span dir="auto">{outletName(s)}</span>
              <Typography.Text type="secondary" style={{ fontSize: 12 }}>{s.name}</Typography.Text>
            </div>
            <div className="basira-news-meta">
              {s.enabled === false ? <span>{t('news.health.off')}</span> : <StatusTag value={s.status} />}
              <span>{t('news.health.lastFetch')} {s.last_success_at ? <DateTime value={s.last_success_at} /> : '—'}</span>
              {s.data_until && <span>{t('news.health.newest')} <DateTime value={s.data_until} /></span>}
              {s.display?.region && <span>{regionName(s.display.region)}</span>}
            </div>
          </div>
        </div>
      ))}
    </Panel>
  );
}

/** 媒体名称和色条；不是新闻信源时（上传的文档等）用来源类型。 */
function OutletMark({ sourceId, sourceType, sources, outletName }: {
  sourceId: string | null;
  sourceType: string;
  sources: Map<string, SourceStatus>;
  outletName: (s: SourceStatus) => string;
}) {
  const { t } = useTranslation('wb');
  const s = sourceId ? sources.get(sourceId) : undefined;
  return (
    <span className="basira-event-outlet" style={{ borderInlineStartColor: s?.display?.color ?? 'var(--news-strong)' }} dir="auto">
      {s ? outletName(s) : sourceId ?? t(`kb.source.${sourceType}`, sourceType)}
    </span>
  );
}

/** 跨平台同发现面板：近 24 小时由多家媒体报道的事件，媒体按首次报道时间排列。 */
function CrossPlatform({ events, loading, failed, sources, outletName, onOpen, onClose }: {
  events: EventGroup[];
  loading: boolean;
  failed: boolean;
  sources: Map<string, SourceStatus>;
  outletName: (s: SourceStatus) => string;
  onOpen: (id: string) => void;
  onClose: () => void;
}) {
  const { t } = useTranslation('wb');
  return (
    <Panel title={t('news.events.title')} meta={<span>{t('news.events.meta', { hours: EVENT_HOURS, count: events.length })}</span>} onClose={onClose}>
      <Typography.Paragraph type="secondary" style={{ fontSize: 12 }}>{t('news.events.hint')}</Typography.Paragraph>
      {failed ? (
        <Alert type="error" showIcon message={t('news.events.failed')} />
      ) : loading ? (
        <Spin />
      ) : events.length === 0 ? (
        <Empty description={t('news.events.none', { hours: EVENT_HOURS })} />
      ) : (
        <ol className="basira-event-list">
          {events.map((g) => {
            const first = firstReport(g);
            return (
              <li key={g.id} className="basira-event">
                <button type="button" className="basira-event-title" dir="auto" onClick={() => onOpen(first.id)}>
                  {first.title || t('news.untitled')}
                </button>
                <div className="basira-news-meta">
                  <span>{t('news.events.platforms', { count: g.platform_count })}</span>
                  <span>{t('news.events.reports', { count: g.assets.length })}</span>
                  <DateTime value={first.captured_at} />
                </div>
                <ol className="basira-event-outlets" aria-label={t('news.events.order')}>
                  {g.platforms.map((p, i) => (
                    <li key={p.key}>
                      <button type="button" onClick={() => onOpen(p.first_asset_id)} title={t('news.events.openFirst')}>
                        <OutletMark sourceId={p.source_id} sourceType={p.source_type} sources={sources} outletName={outletName} />
                        {i === 0 && <span className="basira-event-first">{t('news.events.first')}</span>}
                        <DateTime value={p.first_at} />
                      </button>
                    </li>
                  ))}
                </ol>
                {g.shared_entities.length > 0 && (
                  <div className="basira-news-chips">
                    {g.shared_entities.slice(0, 5).map((e) => <span key={e.id} className="basira-chip" dir="auto">{e.label}</span>)}
                  </div>
                )}
              </li>
            );
          })}
        </ol>
      )}
    </Panel>
  );
}

/** 文章详情中的“事实检测”：用同一事件的其他报道逐条核对关键事实（doc/事实检测设计.md）。 */
function FactCheckSection({ assetId, sources, outletName, onOpen }: {
  assetId: string;
  sources: Map<string, SourceStatus>;
  outletName: (s: SourceStatus) => string;
  onOpen: (id: string) => void;
}) {
  const { t, i18n } = useTranslation('wb');
  const err = useErrorMessage();
  const qc = useQueryClient();
  const key = ['fact-check', assetId];
  const latest = useQuery({ queryKey: key, queryFn: () => biz.get<FactCheck | null>(`/assets/${encodeURIComponent(assetId)}/fact-check`) });
  const run = useMutation({
    mutationFn: () => biz.post<FactCheck>(`/assets/${encodeURIComponent(assetId)}/fact-check`, { target: i18n.language.split('-')[0] }),
    onSuccess: (r) => qc.setQueryData(key, r),
    onError: err,
  });
  const r = latest.data;
  const refs = (list: FactSourceRef[]) => list.map((s) => (
    <button key={s.ref} type="button" className="basira-fact-ref" onClick={() => onOpen(s.asset_id)} title={s.title ?? undefined}>
      <OutletMark sourceId={s.source_id} sourceType={s.source_type} sources={sources} outletName={outletName} />
      {s.same_platform && <span className="basira-fact-same">{t('news.fact.samePlatform')}</span>}
    </button>
  ));
  return (
    <Section label={t('news.fact.title')}>
      {latest.isLoading ? <Spin size="small" /> : !r ? (
        <>
          <Typography.Paragraph type="secondary" style={{ fontSize: 12 }}>{t('news.fact.hint')}</Typography.Paragraph>
          <Button onClick={() => run.mutate()} loading={run.isPending}>{t('news.fact.run')}</Button>
        </>
      ) : (
        <div className="basira-fact">
          <div className="basira-news-meta">
            <Tag color={verdictColor(r.verdict)}>{t(`news.fact.verdict.${r.verdict}`)}</Tag>
            {r.score != null && <span className="basira-fact-score">{t('news.fact.score', { score: r.score })}</span>}
            {r.checked_at && <span>{t('news.fact.checkedAt')} <DateTime value={r.checked_at} /></span>}
          </div>
          {r.reason === 'no_reports' ? (
            <Typography.Paragraph type="secondary" style={{ marginBlock: 8 }}>{t('news.fact.noReports', { hours: r.hours ?? 48 })}</Typography.Paragraph>
          ) : (
            <ol className="basira-fact-claims">
              {r.claims.map((c, i) => (
                <li key={i}>
                  <div className="basira-fact-claim">
                    <span dir="auto">{c.claim}</span>
                    <Tag color={claimColor(c.status)}>{t(`news.fact.status.${c.status}`)} · {c.score}</Tag>
                  </div>
                  {c.supported_by.length > 0 && <div className="basira-fact-line"><span>{t('news.fact.supported')}</span>{refs(c.supported_by)}</div>}
                  {c.contradicted_by.length > 0 && <div className="basira-fact-line"><span>{t('news.fact.contradicted')}</span>{refs(c.contradicted_by)}</div>}
                  {c.note && <Typography.Text type="secondary" style={{ fontSize: 12 }} dir="auto">{c.note}</Typography.Text>}
                </li>
              ))}
            </ol>
          )}
          <Typography.Paragraph type="secondary" style={{ fontSize: 12, marginBlock: 8 }}>{t('news.fact.disclaimer')}</Typography.Paragraph>
          <Button size="small" onClick={() => run.mutate()} loading={run.isPending}>{t('news.fact.rerun')}</Button>
        </div>
      )}
    </Section>
  );
}

/** 文章详情中的“同一事件的其他报道”。 */
function SameEventSection({ assetId, sources, outletName, onOpen }: {
  assetId: string;
  sources: Map<string, SourceStatus>;
  outletName: (s: SourceStatus) => string;
  onOpen: (id: string) => void;
}) {
  const { t } = useTranslation('wb');
  const q = useQuery({
    queryKey: ['same-event', assetId],
    queryFn: () => biz.get<SameEvent>(`/assets/${encodeURIComponent(assetId)}/same-event`),
  });
  const d = q.data;
  return (
    <Section label={d && d.reports.length > 0 ? t('news.same.titleCount', { count: d.platform_count }) : t('news.same.title')}>
      {q.isError ? (
        <Typography.Text type="secondary">{t('news.same.failed')}</Typography.Text>
      ) : q.isLoading || !d ? (
        <Spin size="small" />
      ) : d.reports.length === 0 ? (
        <Typography.Text type="secondary">{t('news.same.none', { hours: d.hours })}</Typography.Text>
      ) : (
        <ul className="basira-event-reports">
          {d.reports.map((r) => (
            <li key={r.id}>
              <button type="button" onClick={() => onOpen(r.id)}>
                <span className="basira-news-title" dir="auto">{r.title || t('news.untitled')}</span>
                <span className="basira-news-meta">
                  <OutletMark sourceId={r.source_id} sourceType={r.source_type} sources={sources} outletName={outletName} />
                  <DateTime value={r.captured_at} />
                  {r.shared_entities.length > 0 && <span dir="auto">{r.shared_entities.join(', ')}</span>}
                </span>
              </button>
            </li>
          ))}
          {d.report_count > d.reports.length && (
            <li><Typography.Text type="secondary">{t('news.same.more', { count: d.report_count - d.reports.length })}</Typography.Text></li>
          )}
        </ul>
      )}
    </Section>
  );
}

function ArticleDetail({ article, risk, source, outletName, regionName, categoryName, sources, onOpen, onClose }: {
  article: Article;
  risk?: RiskScore;
  source?: SourceStatus;
  outletName: (s: SourceStatus) => string;
  regionName: (r?: string) => string | undefined;
  categoryName: (c?: string) => string | undefined;
  sources: Map<string, SourceStatus>;
  onOpen: (id: string) => void;
  onClose: () => void;
}) {
  const { t, i18n } = useTranslation('wb');
  const navigate = useNavigate();
  const target = i18n.language.split('-')[0];
  const text = [article.title, article.summary].filter(Boolean).join('\n\n');
  // 处理流水线已有译文且是当前界面语言时直接显示；否则可以手动翻译
  const ready = translationFor(article, target, article.language);
  const tr = useMutation({
    mutationFn: () => api.post<{ text: string; translated: boolean }>('/api/model/v1/translate', { text, target, source: article.language ?? undefined }),
  });
  const [show, setShow] = useState(false);
  useEffect(() => setShow(false), [article.id]);
  const translated = ready ?? (tr.data?.translated ? tr.data.text : null);
  // 配图文字的语言可能与正文不同（如英文新闻配图中的塞尔维亚语街牌），不按正文语种过滤
  const pictureTr = article.picture_translations?.[target] ?? null;
  const outlet = source ? outletName(source) : article.source_id ?? '—';

  return (
    <Panel
      title={article.title || t('news.untitled')}
      meta={<>
        <RiskTag risk={risk} />
        <DateTime value={article.captured_at} />
        <span>{outlet}</span>
        {source && <StatusTag value={source.status} />}
      </>}
      onClose={onClose}
      actions={<>
        {article.url && /^https?:\/\//.test(article.url) && (
          <Button type="primary" icon={<ExportOutlined />} href={article.url} target="_blank" rel="noopener noreferrer">{t('news.openOriginal')}</Button>
        )}
        {!ready && (
          <Button icon={<TranslationOutlined />} loading={tr.isPending} disabled={!text}
            onClick={() => { setShow(true); if (!tr.data) tr.mutate(); }}>
            {t('news.translate')}
          </Button>
        )}
        <Button icon={<FileSearchOutlined />} onClick={() => navigate(`/assets/${article.id}`)}>{t('news.assetDetail')}</Button>
      </>}
    >
      <div className="basira-news-chips" style={{ marginBlockEnd: 12 }}>
        <span className="basira-chip">{outlet}</span>
        {source?.display?.region && <span className="basira-chip">{regionName(source.display.region)}</span>}
        {source?.display?.category && <span className="basira-chip">{categoryName(source.display.category)}</span>}
        {article.language && <span className="basira-chip">{article.language}</span>}
        <ClassificationTag value={article.classification ?? 'UNCLASSIFIED'} />
      </div>
      <dl className="basira-news-facts">
        <div><dt>{t('news.outlet')}</dt><dd dir="auto">{outlet}</dd></div>
        <div><dt>{t('news.region')}</dt><dd>{regionName(source?.display?.region) ?? '—'}</dd></div>
        <div><dt>{t('news.category')}</dt><dd>{categoryName(source?.display?.category) ?? '—'}</dd></div>
        <div><dt>{t('news.published')}</dt><dd><DateTime value={article.captured_at} /></dd></div>
        {article.author && <div style={{ gridColumn: '1 / -1' }}><dt>{t('news.author')}</dt><dd dir="auto">{article.author}</dd></div>}
      </dl>
      {risk && (
        <Section label={t('risk.breakdown')}>
          <RiskBreakdown risk={risk} />
        </Section>
      )}
      <SameEventSection assetId={article.id} sources={sources} outletName={outletName} onOpen={onOpen} />
      <FactCheckSection assetId={article.id} sources={sources} outletName={outletName} onOpen={onOpen} />
      <Section label={t('news.section.summary')}>
        {article.summary ? (
          <Typography.Paragraph dir="auto" style={{ whiteSpace: 'pre-wrap', marginBlockEnd: 0 }}>{article.summary}</Typography.Paragraph>
        ) : (
          <Typography.Paragraph type="secondary" style={{ marginBlockEnd: 0 }}>{t('news.noSummary')}</Typography.Paragraph>
        )}
      </Section>
      {(translated && (show || ready)) || tr.isError || (tr.data && !tr.data.translated) ? (
        <Section label={t('news.translation')}>
          {translated && (show || ready) && (
            <div className="basira-news-translation">
              <div className="basira-section-label" style={{ marginBlockEnd: 4 }}>{t('news.machineNote')}</div>
              <Typography.Paragraph dir="auto" style={{ whiteSpace: 'pre-wrap', marginBlockEnd: 0 }}>{translated}</Typography.Paragraph>
            </div>
          )}
          {tr.isError && <Alert type="warning" showIcon message={t('news.translateFailed')} />}
          {tr.data && !tr.data.translated && <Typography.Text type="secondary">{t('news.sameLanguage')}</Typography.Text>}
        </Section>
      ) : null}
      {article.picture_text ? (
        <Section label={t('news.section.pictureText')}>
          <details className="basira-news-picture">
            <summary>{t('news.pictureShow')}</summary>
            <Typography.Paragraph type="secondary" style={{ marginBlock: 8 }}>{t('news.pictureNote')}</Typography.Paragraph>
            {pictureTr && (
              <div className="basira-news-translation" style={{ marginBlockEnd: 8 }}>
                <div className="basira-section-label" style={{ marginBlockEnd: 4 }}>{t('news.machineNote')}</div>
                <Typography.Paragraph dir="auto" lang={target} style={{ whiteSpace: 'pre-wrap', marginBlockEnd: 0 }}>{pictureTr}</Typography.Paragraph>
              </div>
            )}
            <div className="basira-section-label" style={{ marginBlockEnd: 4 }}>{t('news.pictureOriginal')}</div>
            <Typography.Paragraph dir="auto" style={{ whiteSpace: 'pre-wrap', marginBlockEnd: 0 }}>{article.picture_text}</Typography.Paragraph>
          </details>
        </Section>
      ) : null}
    </Panel>
  );
}
