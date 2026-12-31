import { ExclamationCircleOutlined, PushpinFilled, PushpinOutlined, SendOutlined, StopOutlined } from '@ant-design/icons';
import { ApiError, stream, type Entity, type Relation, type Row, type SseEvent } from '@basira/api';
import { Can, usePerm } from '@basira/auth';
import { GraphCanvas, type Selection } from '@basira/graph';
import { useOntology } from '@basira/ontology';
import { errorText, PageHeader, StatusTag, TierTag, TruncatedNotice, useErrorMessage, useFormat } from '@basira/ui';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import {
  Alert,
  App,
  Button,
  Card,
  Col,
  DatePicker,
  Empty,
  Form,
  Input,
  InputNumber,
  List,
  Modal,
  Popconfirm,
  Progress,
  Row as AntRow,
  Segmented,
  Select,
  Space,
  Spin,
  Tabs,
  Tag,
  Tooltip,
  Typography,
} from 'antd';
import dayjs, { type Dayjs } from 'dayjs';
import { useEffect, useMemo, useRef, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate, useParams } from 'react-router';
import { biz } from '../biz';
import { AssessmentStructureFields, structurePayload, type AssessmentStructureValues } from '../components/AssessmentStructure';
import { FusionMap, trackColor, useTrackPoints } from '../components/FusionMap';
import { EntityPanel, RelationPanel } from '../components/GraphSide';
import { EntitySelect } from '../components/pickers';
import { refLink, type CopilotRef } from '../copilot';
import {
  basisFor,
  byStrength,
  FAMILIES,
  judgmentWarnings,
  mapWindow,
  prefillStatement,
  prefillStructured,
  relationsOnDay,
  timeline,
  togglePin,
  trackStats,
  type BriefRecord,
  type BriefResult,
  type FusionSession,
  type PinnedRef,
  type ScopeResult,
  type SimilarAssessment,
  type TimeWindow,
  type TrackRef,
} from '../fusion';

const FAMILY_COLOR: Record<string, string> = { osint: '#1677ff', sigint: '#d4380d', air_picture: '#389e0d' };
const MAX_ENTITIES = 40;
const MAX_RELATIONS = 60;
const MAX_OBJECTS = 80;

function uiLanguage(lang: string): 'zh' | 'en' | 'ar' {
  return lang.startsWith('ar') ? 'ar' : lang.startsWith('en') ? 'en' : 'zh';
}

/**
 * 融合研判工作台（doc/融合研判工作台与AI研判摘要设计.md 3.2、3.3）：左栏范围、中间画布和时间轴、右栏详情 / 印证 / AI 研判 / 依据与结论。
 * 会话只圈定范围，不写图谱；写成结论走现有的研判结论流程。
 */
export default function FusionWorkbench() {
  const { id = '' } = useParams();
  const { t } = useTranslation('wb');
  const o = useOntology();
  const f = useFormat();
  const err = useErrorMessage();
  const qc = useQueryClient();
  const { message } = App.useApp();
  const [tab, setTab] = useState('detail');
  const [sel, setSel] = useState<Selection | null>(null);
  const [day, setDay] = useState<string | null>(null);
  const [writing, setWriting] = useState(false);
  const [lastBrief, setLastBrief] = useState<BriefResult | null>(null);
  const [view, setView] = useState<'graph' | 'map' | null>(null);
  const [selTrack, setSelTrack] = useState<string | null>(null);
  // 查看印证引用的航迹段时临时改用该段的时间窗（前后各留 2 小时），可以恢复
  const [focusWin, setFocusWin] = useState<TimeWindow | null>(null);
  // 最近 24 小时的时间窗在打开页面时定下，避免每次渲染都变
  const [now] = useState(() => Date.now());

  const session = useQuery({ queryKey: ['fusion-session', id], queryFn: () => biz.get<FusionSession>(`/fusion/sessions/${id}`) });
  const s = session.data;
  const scope = useQuery({
    queryKey: ['fusion-scope', id, s?.scope],
    queryFn: () => biz.post<ScopeResult>(`/fusion/sessions/${id}/scope`),
    enabled: !!s,
  });
  const g = scope.data;
  const editable = !!s?.editable && s.status === 'OPEN';

  const save = useMutation({
    mutationFn: (patch: Record<string, unknown>) => biz.put<FusionSession>(`/fusion/sessions/${id}`, { expected_version: s?.version, ...patch }),
    onSuccess: (next) => qc.setQueryData(['fusion-session', id], next),
    onError: (e) => {
      err(e);
      void session.refetch();
    },
  });

  const nodes = useMemo(() => new Map((g?.nodes ?? []).map((n) => [n.id, n])), [g?.nodes]);
  const edges = useMemo(() => new Map((g?.edges ?? []).map((e) => [e.id, e])), [g?.edges]);
  const versions = useMemo(() => {
    const m = new Map<string, number>();
    g?.nodes.forEach((n) => m.set(n.id, n.version));
    g?.edges.forEach((e) => m.set(e.id, e.version));
    return m;
  }, [g]);
  const pinned = s?.pinned ?? [];
  const pinnedIds = useMemo(() => new Set(pinned.map((p) => p.id)), [pinned]);

  // 画布样式：印证强度、钉选、按天筛选时淡化其他对象
  const dayRelations = useMemo(() => (day && g ? relationsOnDay(g.evidence, day) : null), [day, g]);
  const extraClasses = useMemo(() => {
    const out: Record<string, string> = {};
    const lit = new Set<string>();
    for (const e of g?.edges ?? []) {
      const strength = g?.corroborations[e.id]?.strength ?? e.corroboration_strength;
      const cls: string[] = [];
      if (strength) cls.push(`strength-${strength}`);
      if (pinnedIds.has(e.id)) cls.push('pin');
      if (dayRelations && !dayRelations.has(e.id)) cls.push('dim');
      if (dayRelations?.has(e.id)) {
        lit.add(e.source_entity_id);
        lit.add(e.target_entity_id);
      }
      if (cls.length) out[e.id] = cls.join(' ');
    }
    for (const n of g?.nodes ?? []) {
      const cls: string[] = [];
      if (pinnedIds.has(n.id)) cls.push('pin');
      if (dayRelations && !lit.has(n.id)) cls.push('dim');
      if (cls.length) out[n.id] = cls.join(' ');
    }
    return out;
  }, [g, pinnedIds, dayRelations]);

  const tracks = useMemo<TrackRef[]>(() => g?.tracks ?? [], [g?.tracks]);
  const win = useMemo<TimeWindow>(() => focusWin ?? mapWindow(s?.scope.window, day, now), [focusWin, s?.scope.window, day, now]);
  // 默认视图：范围只有航迹时显示地图
  const shownView = view ?? (g && g.nodes.length === 0 && tracks.length > 0 ? 'map' : 'graph');

  const select = (next: Selection | null) => {
    setSel(next);
    if (next) {
      setSelTrack(null);
      setTab('detail');
    }
  };
  // 点击航迹：有对应实体时选中实体，否则在详情页签显示航迹
  const focusSegment = (seg: TimeWindow) =>
    setFocusWin({ from: new Date(Date.parse(seg.from) - 2 * 3600_000).toISOString(), to: new Date(Date.parse(seg.to) + 2 * 3600_000).toISOString() });

  const selectTrack = (key: string) => {
    const tr = tracks.find((x) => x.track_key === key);
    if (tr?.source === 'corroboration' && tr.segment) focusSegment(tr.segment);
    setSel(tr?.entity_id && nodes.has(tr.entity_id) ? { kind: 'node', id: tr.entity_id } : null);
    setSelTrack(key);
    setTab('detail');
  };

  const pin = (ref: PinnedRef) => save.mutate({ pinned: togglePin(pinned, { ...ref, version: versions.get(ref.id) ?? null }) });

  if (session.isLoading) return <Spin />;
  if (!s) return <Alert type="error" showIcon message={session.error ? errorText(session.error) : t('fusionWb.notFound')} />;

  const seeds = s.scope.seed_entity_ids;
  const title = s.title || t('fusionWb.untitled');

  return (
    <>
      <PageHeader
        title={
          editable ? (
            <Typography.Title level={4} style={{ margin: 0 }} editable={{ onChange: (v) => v.trim() !== s.title && save.mutate({ title: v.trim() }), maxLength: 200 }}>
              <span dir="auto">{title}</span>
            </Typography.Title>
          ) : (
            <span dir="auto">{title}</span>
          )
        }
        extra={
          <Space wrap>
            <Typography.Text type="secondary">
              {t('fusionWb.scopeCounts', { seeds: seeds.length, entities: g?.nodes.length ?? 0, relations: g?.edges.length ?? 0, pinned: pinned.length })}
              {tracks.length > 0 && ` · ${t('fusionWb.trackCount', { count: tracks.length })}`}
            </Typography.Text>
            {s.status === 'ARCHIVED' && <Tag>{t('fusionWb.archived')}</Tag>}
            <Can perm="biz.assessment:edit" write>
              <Button type="primary" disabled={s.status !== 'OPEN'} onClick={() => setWriting(true)}>
                {t('fusionWb.writeAssessment')}
              </Button>
            </Can>
            <Button
              onClick={() => {
                void navigator.clipboard?.writeText(window.location.href).then(() => message.success(t('fusionWb.linkCopied')));
              }}
            >
              {t('fusionWb.copyLink')}
            </Button>
            {s.editable && (
              <Popconfirm
                title={s.status === 'OPEN' ? t('fusionWb.archiveConfirm') : t('fusionWb.restoreConfirm')}
                onConfirm={() =>
                  biz
                    .post<FusionSession>(`/fusion/sessions/${id}:${s.status === 'OPEN' ? 'archive' : 'restore'}`)
                    .then((next) => qc.setQueryData(['fusion-session', id], next))
                    .catch(err)
                }
              >
                <Button>{s.status === 'OPEN' ? t('fusionWb.archive') : t('fusionWb.restore')}</Button>
              </Popconfirm>
            )}
          </Space>
        }
      />
      {g && g.changes.length > 0 && (
        <Alert
          type="warning"
          showIcon
          style={{ marginBlockEnd: 12 }}
          message={t('fusionWb.changed', { count: g.changes.length })}
          description={g.changes.map((c) => (
            <div key={c.id}>
              <bdi>{c.type === 'entity' ? (nodes.get(c.id)?.label ?? c.id) : c.id}</bdi>：
              {c.state === 'gone' ? t('fusionWb.changeGone') : t('fusionWb.changeVersion', { from: c.from_version ?? '—', to: c.to_version ?? '—' })}
            </div>
          ))}
          action={
            editable && (
              <Button size="small" onClick={() => save.mutate({ pinned: pinned.map((p) => ({ ...p, version: versions.get(p.id) ?? p.version })) })}>
                {t('fusionWb.acceptChanges')}
              </Button>
            )
          }
        />
      )}
      <AntRow gutter={12}>
        <Col xs={24} xl={5}>
          <ScopePanel
            session={s}
            scope={g}
            editable={editable}
            saving={save.isPending}
            onSave={(patch) => save.mutate(patch)}
            onSelect={select}
            onSelectTrack={(k) => {
              setView('map');
              selectTrack(k);
            }}
            onClearFocus={focusWin ? () => setFocusWin(null) : undefined}
          />
        </Col>
        <Col xs={24} xl={11}>
          <Card
            size="small"
            styles={{ body: { padding: 0 } }}
            title={
              <Segmented
                size="small"
                value={shownView}
                onChange={(v) => setView(v as 'graph' | 'map')}
                options={[
                  { value: 'graph', label: t('fusionWb.viewGraph') },
                  { value: 'map', label: tracks.length ? t('fusionWb.viewMap', { count: tracks.length }) : t('fusionWb.viewMapEmpty'), disabled: !tracks.length },
                ]}
              />
            }
          >
            {shownView === 'map' && g && tracks.length > 0 ? (
              <FusionMap tracks={tracks} window={win} selected={selTrack} onSelect={selectTrack} />
            ) : scope.isLoading ? (
              <div style={{ height: 520, display: 'grid', placeItems: 'center' }}>
                <Spin tip={t('fusionWb.loadingScope')} />
              </div>
            ) : scope.error ? (
              <Alert type="error" showIcon message={errorText(scope.error)} action={<Button onClick={() => void scope.refetch()}>{t('common:action.retry')}</Button>} />
            ) : !g || g.nodes.length === 0 ? (
              <Empty style={{ padding: 48 }} description={t('fusionWb.emptyScope')} />
            ) : (
              <GraphCanvas
                nodes={g.nodes}
                edges={g.edges}
                ontology={o}
                lang={f.lang}
                height={520}
                onSelect={select}
                selectedId={sel?.id ?? null}
                extraClasses={extraClasses}
                ariaLabel={t('graph.canvasLabel', { nodes: g.nodes.length, edges: g.edges.length })}
              />
            )}
          </Card>
          <TruncatedNotice truncated={g?.truncated} />
          {g && <Timeline scope={g} day={day} onDay={setDay} />}
        </Col>
        <Col xs={24} xl={8}>
          <Card size="small" styles={{ body: { paddingBlockStart: 0 } }}>
            <Tabs
              activeKey={tab}
              onChange={setTab}
              items={[
                {
                  key: 'detail',
                  label: t('fusionWb.tabDetail'),
                  children: (
                    <Space direction="vertical" style={{ width: '100%' }}>
                      {selTrack && tracks.some((x) => x.track_key === selTrack) && (
                        <TrackDetail track={tracks.find((x) => x.track_key === selTrack)!} tracks={tracks} window={win} />
                      )}
                      {(sel || !selTrack) && (
                        <DetailTab
                          sel={sel}
                          scope={g}
                          nodes={nodes}
                          edges={edges}
                          pinnedIds={pinnedIds}
                          editable={editable}
                          onPin={pin}
                          onChanged={() => void scope.refetch()}
                          onShowTrack={(key, seg) => {
                            setView('map');
                            focusSegment(seg);
                            if (tracks.some((x) => x.track_key === key)) setSelTrack(key);
                          }}
                        />
                      )}
                    </Space>
                  ),
                },
                {
                  key: 'corr',
                  label: t('fusionWb.tabCorroboration'),
                  children: <CorroborationTab scope={g} nodes={nodes} onSelect={select} />,
                },
                {
                  key: 'brief',
                  label: t('fusionWb.tabBrief'),
                  forceRender: true,
                  children: (
                    <BriefTab
                      session={s}
                      scope={g}
                      window={win}
                      trackCount={tracks.length}
                      onCite={(r) => {
                        if ((r.type as string) === 'track' && r.object_id && tracks.some((x) => x.track_key === r.object_id)) {
                          setView('map');
                          selectTrack(r.object_id);
                        } else if ((r.type === 'entity' || r.type === 'relation') && r.object_id && (nodes.has(r.object_id) || edges.has(r.object_id))) {
                          select({ kind: r.type === 'entity' ? 'node' : 'edge', id: r.object_id });
                        } else {
                          const link = refLink(r);
                          if (link) window.open(link, '_blank', 'noopener');
                        }
                      }}
                      onResult={setLastBrief}
                    />
                  ),
                },
                {
                  key: 'basis',
                  label: t('fusionWb.tabBasis', { count: pinned.length }),
                  children: <BasisTab session={s} nodes={nodes} edges={edges} editable={editable} onPin={pin} onSelect={select} onWrite={() => setWriting(true)} />,
                },
              ]}
            />
          </Card>
        </Col>
      </AntRow>
      {writing && (
        <WriteAssessment
          session={s}
          brief={lastBrief}
          versions={versions}
          nodes={nodes}
          onClose={() => setWriting(false)}
          onCreated={(assessmentId) => {
            setWriting(false);
            if (s.editable) save.mutate({ add_assessment_id: assessmentId });
          }}
        />
      )}
    </>
  );
}

// ---------------------------------------------------------------- 左栏：范围

function ScopePanel({
  session,
  scope,
  editable,
  saving,
  onSave,
  onSelect,
  onSelectTrack,
  onClearFocus,
}: {
  session: FusionSession;
  scope?: ScopeResult;
  editable: boolean;
  saving: boolean;
  onSave: (patch: Record<string, unknown>) => void;
  onSelect: (s: Selection) => void;
  onSelectTrack: (key: string) => void;
  /** 地图正按印证航迹段的时间窗显示时，恢复会话的时间窗。 */
  onClearFocus?: () => void;
}) {
  const { t } = useTranslation('wb');
  const o = useOntology();
  const f = useFormat();
  const { message } = App.useApp();
  const [adding, setAdding] = useState<string | undefined>();
  const [trackKey, setTrackKey] = useState('');
  const [trackKind, setTrackKind] = useState<'AIR' | 'VESSEL'>('AIR');
  const [notes, setNotes] = useState(session.notes ?? '');
  useEffect(() => setNotes(session.notes ?? ''), [session.notes]);
  const labels = new Map((scope?.nodes ?? []).map((n) => [n.id, n.label]));
  const sc = session.scope;
  const setScope = (patch: Record<string, unknown>) => onSave({ scope: patch });
  const seeds = sc.seed_entity_ids;

  return (
    <Space direction="vertical" style={{ width: '100%' }} size={12}>
      <Card size="small" title={t('fusionWb.seeds')}>
        <Space wrap size={[4, 6]}>
          {seeds.map((sid) => (
            <Tag
              key={sid}
              closable={editable && (seeds.length > 1 || (sc.tracks?.length ?? 0) > 0)}
              onClose={(e) => {
                e.preventDefault();
                setScope({ seed_entity_ids: seeds.filter((x) => x !== sid) });
              }}
              onClick={() => onSelect({ kind: 'node', id: sid })}
              style={{ cursor: 'pointer' }}
            >
              <bdi>{labels.get(sid) ?? sid}</bdi>
            </Tag>
          ))}
        </Space>
        {editable && (
          <Space.Compact style={{ width: '100%', marginBlockStart: 8 }}>
            <EntitySelect value={adding} onChange={setAdding} aria-label={t('fusionWb.addSeed')} style={{ width: '100%' }} />
            <Button
              disabled={!adding || seeds.includes(adding) || seeds.length >= 50}
              loading={saving}
              onClick={() => {
                if (adding) setScope({ seed_entity_ids: [...seeds, adding] });
                setAdding(undefined);
              }}
            >
              {t('fusionWb.add')}
            </Button>
          </Space.Compact>
        )}
        {sc.asset_ids.length > 0 && (
          <Typography.Paragraph type="secondary" style={{ marginBlock: '8px 0' }}>
            {t('fusionWb.fromAssets', { count: sc.asset_ids.length })}{' '}
            {sc.asset_ids.slice(0, 5).map((a) => (
              <Link key={a} to={`/assets/${a}`} style={{ marginInlineEnd: 6 }}>
                {a}
              </Link>
            ))}
          </Typography.Paragraph>
        )}
      </Card>
      <Card
        size="small"
        title={t('fusionWb.tracks')}
        extra={
          onClearFocus && (
            <Button size="small" type="link" onClick={onClearFocus}>
              {t('fusionWb.clearSegmentFocus')}
            </Button>
          )
        }
      >
        <Space direction="vertical" style={{ width: '100%' }} size={6}>
          {(scope?.tracks ?? []).length === 0 && <Typography.Text type="secondary">{t('fusionWb.noTracks')}</Typography.Text>}
          {(scope?.tracks ?? []).map((tr) => (
            <Space key={tr.track_key} style={{ width: '100%', justifyContent: 'space-between' }}>
              <a onClick={() => onSelectTrack(tr.track_key)}>
                <span style={{ display: 'inline-block', width: 10, height: 10, borderRadius: 5, background: trackColor(scope?.tracks ?? [], tr.track_key), marginInlineEnd: 6 }} />
                <bdi>{tr.label || tr.track_key}</bdi>
                <Typography.Text type="secondary" style={{ fontSize: 12 }}>
                  {' '}
                  {t(`fusionWb.trackKind.${tr.kind}`)} {tr.track_key}
                  {tr.source === 'entity' ? ` · ${t('fusionWb.trackFromEntity')}` : ''}
                  {tr.source === 'corroboration' ? ` · ${t('fusionWb.trackFromCorroboration')}` : ''}
                  {tr.entity_id && tr.entity_link === 'weak' ? ` · ${t('fusionWb.trackWeakLink')}` : ''}
                </Typography.Text>
              </a>
              {editable && tr.source === 'scope' && (
                <Button
                  size="small"
                  type="text"
                  onClick={() => onSave({ scope: { tracks: (sc.tracks ?? []).filter((x) => x.track_key !== tr.track_key) } })}
                >
                  {t('common:action.delete')}
                </Button>
              )}
            </Space>
          ))}
          {editable && (
            <Space.Compact style={{ width: '100%' }}>
              <Select
                value={trackKind}
                onChange={setTrackKind}
                style={{ width: 96 }}
                options={[
                  { value: 'AIR', label: t('fusionWb.trackKind.AIR') },
                  { value: 'VESSEL', label: t('fusionWb.trackKind.VESSEL') },
                ]}
              />
              <Input
                value={trackKey}
                onChange={(e) => setTrackKey(e.target.value.trim())}
                placeholder={trackKind === 'AIR' ? t('fusionWb.icao24') : t('fusionWb.mmsi')}
                aria-label={t('fusionWb.addTrack')}
              />
              <Button
                loading={saving}
                disabled={!trackKey || (sc.tracks?.length ?? 0) >= 20}
                onClick={() => {
                  const ok = trackKind === 'AIR' ? /^[0-9a-fA-F]{6}$/.test(trackKey) : /^\d{9}$/.test(trackKey);
                  if (!ok) {
                    void message.error(t('fusionWb.badTrackKey'));
                    return;
                  }
                  const key = trackKind === 'AIR' ? trackKey.toLowerCase() : trackKey;
                  if (!(sc.tracks ?? []).some((x) => x.track_key === key)) {
                    onSave({ scope: { tracks: [...(sc.tracks ?? []), { track_key: key, kind: trackKind }] } });
                  }
                  setTrackKey('');
                }}
              >
                {t('fusionWb.add')}
              </Button>
            </Space.Compact>
          )}
          <Typography.Text type="secondary">{t('fusionWb.window')}</Typography.Text>
          <DatePicker.RangePicker
            showTime
            disabled={!editable}
            style={{ width: '100%' }}
            value={sc.window ? [dayjs(sc.window.from), dayjs(sc.window.to)] : null}
            placeholder={[t('fusionWb.windowDefault'), t('fusionWb.windowDefault')]}
            onChange={(v) => {
              const [a, b] = (v ?? []) as (Dayjs | null)[];
              if (!a || !b) {
                onSave({ scope: { window: null } });
                return;
              }
              if (b.diff(a, 'hour', true) > 72) {
                void message.error(t('fusionWb.windowTooLong'));
                return;
              }
              onSave({ scope: { window: { from: a.toISOString(), to: b.toISOString() } } });
            }}
          />
        </Space>
      </Card>
      <Card size="small" title={t('fusionWb.filters')}>
        <Space direction="vertical" style={{ width: '100%' }}>
          <Typography.Text type="secondary">{t('fusionWb.depth')}</Typography.Text>
          <Segmented
            block
            disabled={!editable}
            value={sc.depth}
            onChange={(v) => setScope({ depth: Number(v) })}
            options={[
              { value: 1, label: t('fusionWb.depthOne') },
              { value: 2, label: t('fusionWb.depthTwo') },
            ]}
          />
          <Typography.Text type="secondary">{t('fusionWb.tier')}</Typography.Text>
          <Segmented
            block
            disabled={!editable}
            value={sc.filters.tier ?? 'ALL'}
            onChange={(v) => setScope({ filters: { ...sc.filters, tier: v === 'ALL' ? undefined : v } })}
            options={[
              { value: 'ALL', label: t('graph.tierAll') },
              { value: 'TRUSTED', label: t('common:tier.trusted') },
            ]}
          />
          <Select
            mode="multiple"
            disabled={!editable}
            value={sc.filters.relation_types ?? []}
            onChange={(v: string[]) => setScope({ filters: { ...sc.filters, relation_types: v.length ? v : undefined } })}
            placeholder={t('graph.relationTypes')}
            style={{ width: '100%' }}
            options={(o?.relationTypes() ?? []).map((r) => ({ value: r.code, label: o!.relationName(r.code, f.lang) }))}
          />
        </Space>
      </Card>
      <Card size="small" title={t('fusionWb.notes')}>
        <Input.TextArea
          rows={5}
          dir="auto"
          maxLength={20000}
          value={notes}
          readOnly={!editable}
          onChange={(e) => setNotes(e.target.value)}
          placeholder={editable ? t('fusionWb.notesHint') : undefined}
        />
        {editable && notes !== (session.notes ?? '') && (
          <Button size="small" type="primary" style={{ marginBlockStart: 8 }} loading={saving} onClick={() => onSave({ notes })}>
            {t('common:action.save')}
          </Button>
        )}
      </Card>
    </Space>
  );
}

// ---------------------------------------------------------------- 时间轴

/** 证据采集时间按天分布，按信源族分色；点击某天只突出当天有证据的关系，再点一次取消。画布和时间轴不随 RTL 镜像。 */
function Timeline({ scope, day, onDay }: { scope: ScopeResult; day: string | null; onDay: (d: string | null) => void }) {
  const { t } = useTranslation('wb');
  const bars = useMemo(() => timeline(scope.evidence), [scope.evidence]);
  if (bars.length === 0) return null;
  const max = Math.max(...bars.map((b) => b.total));
  const width = Math.max(320, bars.length * 18);
  const H = 64;
  return (
    <Card size="small" style={{ marginBlockStart: 8 }} title={t('fusionWb.timeline')} extra={day && <Button size="small" onClick={() => onDay(null)}>{t('fusionWb.clearDay', { day })}</Button>}>
      <div dir="ltr" style={{ overflowX: 'auto' }}>
        <svg width={width} height={H + 18} role="img" aria-label={t('fusionWb.timelineLabel', { days: bars.length })}>
          {bars.map((b, i) => {
            let y = H;
            const x = i * 18 + 2;
            return (
              <g key={b.day} style={{ cursor: 'pointer' }} opacity={day && day !== b.day ? 0.35 : 1} onClick={() => onDay(day === b.day ? null : b.day)}>
                <title>{`${b.day}: ${FAMILIES.filter((fm) => b.counts[fm]).map((fm) => `${t(`fusionWb.family.${fm}`)} ${b.counts[fm]}`).join(', ')}`}</title>
                <rect x={x} y={0} width={14} height={H} fill="transparent" />
                {FAMILIES.map((fm) => {
                  const n = b.counts[fm] ?? 0;
                  if (!n) return null;
                  const h = Math.max(2, (n / max) * (H - 4));
                  y -= h;
                  return <rect key={fm} x={x} y={y} width={14} height={h} rx={1} fill={FAMILY_COLOR[fm]} />;
                })}
                {(i === 0 || i === bars.length - 1 || i % 7 === 0) && (
                  <text x={x} y={H + 14} fontSize={10} fill="currentColor">
                    {b.day.slice(5)}
                  </text>
                )}
              </g>
            );
          })}
        </svg>
      </div>
      <Space size={12} wrap>
        {FAMILIES.map((fm) => (
          <Space key={fm} size={4}>
            <span style={{ display: 'inline-block', width: 10, height: 10, borderRadius: 2, background: FAMILY_COLOR[fm] }} />
            <Typography.Text type="secondary">{t(`fusionWb.family.${fm}`)}</Typography.Text>
          </Space>
        ))}
      </Space>
    </Card>
  );
}

// ---------------------------------------------------------------- 右栏：详情

/** 航迹详情（11.1）：呼号、类型、点数、首末时间和位置、最高高度和最大速度（时间窗内）。 */
function TrackDetail({ track, tracks, window }: { track: TrackRef; tracks: TrackRef[]; window: TimeWindow }) {
  const { t } = useTranslation('wb');
  const f = useFormat();
  const one = useMemo(() => [track], [track]);
  const { byKey, loading } = useTrackPoints(one, window);
  const st = trackStats(byKey.get(track.track_key) ?? []);
  const pos = (p?: { lat: number; lng: number }) => (p ? `${p.lat.toFixed(4)}, ${p.lng.toFixed(4)}` : '—');
  return (
    <Card
      size="small"
      title={
        <Space>
          <span style={{ display: 'inline-block', width: 10, height: 10, borderRadius: 5, background: trackColor(tracks, track.track_key) }} />
          <bdi>{track.label || track.track_key}</bdi>
          <Tag>{t(`fusionWb.trackKind.${track.kind}`)}</Tag>
        </Space>
      }
    >
      {loading ? (
        <Spin size="small" />
      ) : (
        <Space direction="vertical" size={2}>
          <Typography.Text>
            {track.kind === 'AIR' ? 'ICAO24' : 'MMSI'} {track.track_key}
          </Typography.Text>
          <Typography.Text>{t('fusionWb.trackStat.points', { count: st.points })}</Typography.Text>
          {st.callsigns.length > 0 && <Typography.Text>{t('fusionWb.trackStat.callsigns', { list: st.callsigns.join('、') })}</Typography.Text>}
          {st.first && (
            <Typography.Text>
              {t('fusionWb.trackStat.first', { at: f.dateTime(st.first.ts), pos: pos(st.first) })}
            </Typography.Text>
          )}
          {st.last && (
            <Typography.Text>
              {t('fusionWb.trackStat.last', { at: f.dateTime(st.last.ts), pos: pos(st.last) })}
            </Typography.Text>
          )}
          {st.altMax != null && <Typography.Text>{t('fusionWb.trackStat.altMax', { ft: st.altMax })}</Typography.Text>}
          {st.speedMax != null && <Typography.Text>{t('fusionWb.trackStat.speedMax', { kt: Math.round(st.speedMax) })}</Typography.Text>}
          {!track.entity_id && <Typography.Text type="secondary">{t('fusionWb.trackNoEntity')}</Typography.Text>}
        </Space>
      )}
    </Card>
  );
}

function DetailTab({
  sel,
  scope,
  nodes,
  edges,
  pinnedIds,
  editable,
  onPin,
  onChanged,
  onShowTrack,
}: {
  sel: Selection | null;
  scope?: ScopeResult;
  nodes: Map<string, Entity>;
  edges: Map<string, Relation>;
  pinnedIds: Set<string>;
  editable: boolean;
  onPin: (r: PinnedRef) => void;
  onChanged: () => void;
  onShowTrack: (key: string, segment: TimeWindow) => void;
}) {
  const { t } = useTranslation('wb');
  if (!sel) return <Empty description={t('fusionWb.selectHint')} />;
  const entity = sel.kind === 'node' ? nodes.get(sel.id) : undefined;
  const relation = sel.kind === 'edge' ? edges.get(sel.id) : undefined;
  if (!entity && !relation) return <Empty description={t('fusionWb.selectHint')} />;
  const ref: PinnedRef = { type: entity ? 'entity' : 'relation', id: sel.id };
  const isPinned = pinnedIds.has(sel.id);
  const corr = relation ? scope?.corroborations[relation.id] : undefined;
  return (
    <Space direction="vertical" style={{ width: '100%' }}>
      {editable && (
        <Button icon={isPinned ? <PushpinFilled /> : <PushpinOutlined />} type={isPinned ? 'primary' : 'default'} onClick={() => onPin(ref)}>
          {isPinned ? t('fusionWb.unpin') : t('fusionWb.pin')}
        </Button>
      )}
      {entity && <EntityPanel entity={entity} />}
      {relation && corr && <CorroborationCard corr={corr} onShowTrack={onShowTrack} />}
      {relation && <RelationPanel relation={relation} nodes={nodes} onChanged={onChanged} fusionLink={false} />}
    </Space>
  );
}

function CorroborationCard({
  corr,
  onShowTrack,
}: {
  corr: NonNullable<ScopeResult['corroborations'][string]>;
  onShowTrack: (key: string, segment: TimeWindow) => void;
}) {
  const { t } = useTranslation('wb');
  return (
    <Card size="small" title={t('fusionWb.corroboration', { strength: t(`common:strength.${corr.strength}`), score: Math.round(corr.weighted_score * 100) })}>
      {Object.entries(corr.dimensions).map(([k, d]) => (
        <div key={k}>
          <Typography.Text>{t(`corr.dim.${k}`, { defaultValue: k })}</Typography.Text>
          <Progress percent={Math.round((d?.score ?? 0) * 100)} size="small" showInfo={false} />
          {d?.note && <Typography.Text type="secondary" style={{ fontSize: 12 }}><bdi>{d.note}</bdi></Typography.Text>}
        </div>
      ))}
      {corr.missing.length > 0 && (
        <Typography.Text type="warning">{t('corr.missing', { dim: corr.missing.map((m) => t(`corr.dim.${m}`, { defaultValue: m })).join('、') })}</Typography.Text>
      )}
      {(corr.tracks ?? []).length > 0 && (
        <div style={{ marginBlockStart: 8 }}>
          <Typography.Text strong>{t('corr.tracks')}</Typography.Text>
          {(corr.tracks ?? []).map((tr) => (
            <div key={tr.track_key} style={{ marginBlockStart: 4 }}>
              <Tag color={tr.counted ? 'blue' : 'default'}>{t(tr.counted ? 'corr.trackCounted' : 'corr.trackCandidate')}</Tag>
              <a onClick={() => onShowTrack(tr.track_key, { from: tr.segment_from, to: tr.segment_to })}>
                <bdi>{tr.callsign || tr.track_key}</bdi>
              </a>
              {tr.note && (
                <Typography.Paragraph type="secondary" style={{ fontSize: 12, marginBlock: 2 }}>
                  <bdi>{tr.note}</bdi>
                </Typography.Paragraph>
              )}
            </div>
          ))}
        </div>
      )}
    </Card>
  );
}

// ---------------------------------------------------------------- 右栏：印证

function CorroborationTab({ scope, nodes, onSelect }: { scope?: ScopeResult; nodes: Map<string, Entity>; onSelect: (s: Selection) => void }) {
  const { t } = useTranslation('wb');
  const o = useOntology();
  const f = useFormat();
  if (!scope) return <Spin />;
  const rows = byStrength(scope.edges, scope.corroborations);
  return (
    <List
      size="small"
      dataSource={rows}
      locale={{ emptyText: <Empty description={t('fusionWb.noRelations')} /> }}
      renderItem={(e) => {
        const c = scope.corroborations[e.id];
        const strength = c?.strength ?? e.corroboration_strength;
        return (
          <List.Item style={{ cursor: 'pointer' }} onClick={() => onSelect({ kind: 'edge', id: e.id })}>
            <Space direction="vertical" size={2} style={{ width: '100%' }}>
              <span>
                <bdi>{nodes.get(e.source_entity_id)?.label ?? e.source_entity_id}</bdi> → {o?.relationName(e.type, f.lang) ?? e.type} →{' '}
                <bdi>{nodes.get(e.target_entity_id)?.label ?? e.target_entity_id}</bdi>
              </span>
              <Space size={6} wrap>
                <TierTag tier={e.tier} orgId={e.org_id} curated={e.curated} />
                {strength ? (
                  <Tag color={strength === 'strong' ? 'green' : strength === 'mid' ? 'gold' : 'default'}>{t(`common:strength.${strength}`)}</Tag>
                ) : (
                  <Tag>{t('fusionWb.noCorroboration')}</Tag>
                )}
                {c && c.missing.length > 0 && (
                  <Typography.Text type="secondary" style={{ fontSize: 12 }}>
                    {t('corr.missing', { dim: c.missing.map((m) => t(`corr.dim.${m}`, { defaultValue: m })).join('、') })}
                  </Typography.Text>
                )}
                <Typography.Text type="secondary" style={{ fontSize: 12 }}>
                  {t('fusionWb.evidenceCount', { count: scope.evidence[e.id]?.total ?? 0 })}
                </Typography.Text>
              </Space>
            </Space>
          </List.Item>
        );
      }}
    />
  );
}

// ---------------------------------------------------------------- 右栏：AI 研判

interface Live {
  mode: 'brief' | 'followup';
  question?: string;
  text: string;
  sources: CopilotRef[];
  omitted?: { entities: number; relations: number; tracks?: number };
  result?: BriefResult;
  error?: string;
}

function BriefTab({
  session,
  scope,
  window,
  trackCount,
  onCite,
  onResult,
}: {
  session: FusionSession;
  scope?: ScopeResult;
  window: TimeWindow;
  trackCount: number;
  onCite: (r: CopilotRef) => void;
  onResult: (r: BriefResult | null) => void;
}) {
  const { t, i18n } = useTranslation('wb');
  const fmt = useFormat();
  const canBrief = usePerm('me.brief:use');
  const qc = useQueryClient();
  const [live, setLive] = useState<Live | null>(null);
  const [busy, setBusy] = useState(false);
  const [question, setQuestion] = useState('');
  const [shown, setShown] = useState<string | null>(null);
  const abort = useRef<AbortController | null>(null);
  useEffect(() => () => abort.current?.abort(), []);
  const history = useQuery({ queryKey: ['fusion-briefs', session.id], queryFn: () => biz.get<BriefRecord[]>(`/fusion/sessions/${session.id}/briefs`) });
  const records = history.data ?? [];
  const current = shown ? records.find((r) => r.id === shown) : null;

  useEffect(() => {
    // 默认显示最近一次完整研判
    const latest = records.find((r) => r.mode === 'brief' && r.status === 'OK');
    if (!live && latest) onResult(latest.result);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [records.length]);

  // 与业务服务相同：关系先取（≤ 60），实体用剩下的名额（合计 ≤ 80）
  const relations = Math.min(MAX_RELATIONS, scope?.edges.length ?? 0);
  const entities = Math.min(MAX_ENTITIES, MAX_OBJECTS - relations, scope?.nodes.length ?? 0);
  const evidence = Object.values(scope?.evidence ?? {}).reduce((a, v) => a + (v?.total ?? 0), 0);

  const run = async (mode: 'brief' | 'followup') => {
    const q = question.trim();
    if (busy || (mode === 'followup' && !q)) return;
    setBusy(true);
    setShown(null);
    setLive({ mode, question: mode === 'followup' ? q : undefined, text: '', sources: [] });
    if (mode === 'followup') setQuestion('');
    const ctl = new AbortController();
    abort.current = ctl;
    try {
      await stream(
        `/api/biz/fusion/sessions/${session.id}/brief`,
        { mode, question: mode === 'followup' ? q : undefined, language: uiLanguage(i18n.language), window: trackCount ? window : undefined },
        (e: SseEvent) => {
          const d = e.data as Record<string, unknown>;
          if (e.event === 'sources') {
            setLive((x) => x && { ...x, sources: (d.sources as CopilotRef[]) ?? [], omitted: d.omitted as Live['omitted'] });
          } else if (e.event === 'delta') {
            setLive((x) => x && { ...x, text: x.text + String(d.text ?? '') });
          } else if (e.event === 'done') {
            const r = d as unknown as BriefResult;
            setLive((x) => x && { ...x, result: r });
            if (r.mode !== 'followup' && r.status === 'OK') onResult(r);
          } else if (e.event === 'error') {
            setLive((x) => x && { ...x, error: errorText(new ApiError(String(d.code), String(d.code), 503)) });
          }
        },
        ctl.signal,
      );
    } catch (e) {
      if ((e as Error).name !== 'AbortError') setLive((x) => x && { ...x, error: errorText(e) });
    } finally {
      setBusy(false);
      abort.current = null;
      void qc.invalidateQueries({ queryKey: ['fusion-briefs', session.id] });
    }
  };

  const view: Live | null = current
    ? { mode: current.mode, question: current.question ?? undefined, text: current.result.answer, sources: current.result.citations, omitted: current.result.omitted, result: current.result }
    : live;

  return (
    <Space direction="vertical" style={{ width: '100%' }}>
      {!canBrief ? (
        <Alert type="info" showIcon message={t('fusionWb.noBriefPerm')} />
      ) : (
        <Space wrap>
          <Popconfirm
            title={t('fusionWb.briefConfirmTitle')}
            description={
              <div style={{ maxWidth: 320 }}>
                {t('fusionWb.briefConfirm', { entities, relations, evidence })}
                {trackCount > 0 && (
                  <div>{t('fusionWb.briefTracks', { count: Math.min(10, trackCount), from: fmt.dateTime(window.from), to: fmt.dateTime(window.to) })}</div>
                )}
                {(scope?.nodes.length ?? 0) > MAX_ENTITIES || (scope?.edges.length ?? 0) > MAX_RELATIONS ? (
                  <div>
                    <Typography.Text type="warning">{t('fusionWb.briefTooLarge')}</Typography.Text>
                  </div>
                ) : null}
                <div>
                  <Typography.Text type="secondary">{t('fusionWb.briefInternal')}</Typography.Text>
                </div>
              </div>
            }
            okText={t('fusionWb.generate')}
            onConfirm={() => void run('brief')}
            disabled={busy || session.status !== 'OPEN' || !scope || (scope.nodes.length === 0 && trackCount === 0)}
          >
            <Button type="primary" loading={busy} disabled={session.status !== 'OPEN' || !scope || (scope.nodes.length === 0 && trackCount === 0)}>
              {t('fusionWb.generate')}
            </Button>
          </Popconfirm>
          {busy && (
            <Button icon={<StopOutlined />} onClick={() => abort.current?.abort()}>
              {t('fusionWb.stop')}
            </Button>
          )}
        </Space>
      )}
      {records.length > 0 && (
        <Select
          size="small"
          style={{ width: '100%' }}
          value={shown ?? (live ? '__live' : undefined)}
          placeholder={t('fusionWb.history', { count: records.length })}
          onChange={(v: string) => setShown(v === '__live' ? null : v)}
          options={[
            ...(live ? [{ value: '__live', label: t('fusionWb.current') }] : []),
            ...records.map((r) => ({
              value: r.id,
              label: `${r.mode === 'followup' ? t('fusionWb.followup') : t('fusionWb.briefLabel')} · ${fmt.dateTime(r.at)}${r.scope_version !== session.version ? ` · ${t('fusionWb.olderScope')}` : ''}`,
            })),
          ]}
        />
      )}
      {view ? <BriefView live={view} busy={busy && !current} onCite={onCite} /> : <Empty description={t('fusionWb.noBrief')} />}
      {canBrief && session.status === 'OPEN' && (records.length > 0 || live?.result) && (
        <Space.Compact style={{ width: '100%' }}>
          <Input
            dir="auto"
            value={question}
            maxLength={2000}
            onChange={(e) => setQuestion(e.target.value)}
            onPressEnter={() => void run('followup')}
            placeholder={t('fusionWb.followupHint')}
          />
          <Button icon={<SendOutlined />} disabled={busy || !question.trim()} onClick={() => void run('followup')} aria-label={t('fusionWb.ask')} />
        </Space.Compact>
      )}
    </Space>
  );
}

/** 带引用的文字：[S#] 换成可点击的标签（点击高亮画布对象并打开详情）。 */
function Cited({ text, byId, onCite }: { text: string; byId: Map<string, CopilotRef>; onCite: (r: CopilotRef) => void }) {
  const parts = text.split(/(\[S\d{1,3}\])/g);
  return (
    <>
      {parts.map((p, i) => {
        const m = p.match(/^\[S(\d{1,3})\]$/);
        if (!m) return p ? <bdi key={i}>{p}</bdi> : null;
        const r = byId.get(`S${Number(m[1])}`);
        if (!r) return null;
        return (
          <Tooltip key={i} title={<bdi>{r.title ?? r.id}</bdi>}>
            <Tag color="blue" style={{ marginInline: 2, cursor: 'pointer' }} onClick={() => onCite(r)}>
              {r.id}
            </Tag>
          </Tooltip>
        );
      })}
    </>
  );
}

function BriefView({ live, busy, onCite }: { live: Live; busy: boolean; onCite: (r: CopilotRef) => void }) {
  const { t } = useTranslation('wb');
  const r = live.result;
  const byId = new Map([...live.sources, ...(r?.citations ?? [])].map((s) => [s.id, s]));
  const warnings = new Set(r?.warnings ?? []);
  const omitted = live.omitted && live.omitted.entities + live.omitted.relations + (live.omitted.tracks ?? 0) > 0
    ? { ...live.omitted, tracks: live.omitted.tracks ?? 0 }
    : null;
  const section = (key: string, body: ReactNode) => (
    <div key={key} style={{ marginBlockEnd: 10 }}>
      <Typography.Text strong>{t(`fusionWb.section.${key}`)}</Typography.Text>
      <div style={{ whiteSpace: 'pre-wrap' }}>{body}</div>
    </div>
  );
  return (
    <div>
      {live.question && (
        <Typography.Paragraph type="secondary">
          <bdi>{live.question}</bdi>
        </Typography.Paragraph>
      )}
      {omitted && <Alert type="warning" showIcon style={{ marginBlockEnd: 8 }} message={t('fusionWb.omitted', omitted)} />}
      {live.error && <Alert type="error" showIcon message={live.error} />}
      {r?.status === 'NO_SOURCES' && <Alert type="info" showIcon message={t('fusionWb.noSources')} />}
      {r && warnings.has('STATUS_CLAIM') && <Alert type="warning" showIcon style={{ marginBlockEnd: 8 }} message={t('fusionWb.warn.STATUS_CLAIM')} />}
      {r && warnings.has('SECTION_PARSE_FAILED') && <Alert type="warning" showIcon style={{ marginBlockEnd: 8 }} message={t('fusionWb.warn.SECTION_PARSE_FAILED')} />}
      {r?.unsupported && <Alert type="warning" showIcon style={{ marginBlockEnd: 8 }} message={t('copilot.unsupported')} />}
      {r?.sections && r.mode !== 'followup' ? (
        <>
          {section('bluf', <Cited text={r.sections.bluf} byId={byId} onCite={onCite} />)}
          {section(
            'key_judgments',
            <ol style={{ paddingInlineStart: 20, margin: 0 }}>
              {r.sections.key_judgments.map((k, i) => {
                const w = judgmentWarnings(k);
                return (
                  <li key={i} style={{ background: w.length ? 'var(--basira-warn-bg, #fffbe6)' : undefined }}>
                    {k.likelihood && <Tag color="purple">{k.likelihood}</Tag>}
                    <Cited text={k.text.replace(k.likelihood ?? '\u0000', '').replace(/^[\s:：,，-]+/, '')} byId={byId} onCite={onCite} />
                    {w.map((x) => (
                      <Tooltip key={x} title={t(`fusionWb.warn.${x}`)}>
                        <ExclamationCircleOutlined style={{ color: '#d48806', marginInlineStart: 4 }} aria-label={t(`fusionWb.warn.${x}`)} />
                      </Tooltip>
                    ))}
                  </li>
                );
              })}
            </ol>,
          )}
          {r.sections.evidence && section('evidence', <Cited text={r.sections.evidence} byId={byId} onCite={onCite} />)}
          {r.sections.counter && section('counter', <Cited text={r.sections.counter} byId={byId} onCite={onCite} />)}
          {r.sections.alternatives && section('alternatives', <Cited text={r.sections.alternatives} byId={byId} onCite={onCite} />)}
          {r.sections.gaps.length > 0 &&
            section(
              'gaps',
              <ul style={{ paddingInlineStart: 20, margin: 0 }}>
                {r.sections.gaps.map((g, i) => (
                  <li key={i}>
                    <bdi>{g.text}</bdi>
                    {g.suggestion && (
                      <Typography.Text type="secondary">
                        {' '}
                        — <bdi>{g.suggestion}</bdi>
                      </Typography.Text>
                    )}
                  </li>
                ))}
              </ul>,
            )}
          <Typography.Text type="secondary" style={{ fontSize: 12 }}>
            {t('fusionWb.aiNotice')}
          </Typography.Text>
        </>
      ) : (
        <div style={{ whiteSpace: 'pre-wrap' }}>
          <Cited text={r?.answer ?? live.text} byId={byId} onCite={onCite} />
          {busy && <Spin size="small" style={{ marginInlineStart: 8 }} />}
        </div>
      )}
    </div>
  );
}

// ---------------------------------------------------------------- 右栏：依据与结论

function BasisTab({
  session,
  nodes,
  edges,
  editable,
  onPin,
  onSelect,
  onWrite,
}: {
  session: FusionSession;
  nodes: Map<string, Entity>;
  edges: Map<string, Relation>;
  editable: boolean;
  onPin: (r: PinnedRef) => void;
  onSelect: (s: Selection) => void;
  onWrite: () => void;
}) {
  const { t } = useTranslation('wb');
  const o = useOntology();
  const f = useFormat();
  const name = (p: PinnedRef) => {
    if (p.type === 'entity') return nodes.get(p.id)?.label ?? p.id;
    const e = edges.get(p.id);
    return e
      ? `${nodes.get(e.source_entity_id)?.label ?? e.source_entity_id} → ${o?.relationName(e.type, f.lang) ?? e.type} → ${nodes.get(e.target_entity_id)?.label ?? e.target_entity_id}`
      : p.id;
  };
  return (
    <Space direction="vertical" style={{ width: '100%' }}>
      <Typography.Text type="secondary">{t('fusionWb.pinnedHint')}</Typography.Text>
      <List
        size="small"
        dataSource={session.pinned}
        locale={{ emptyText: <Empty description={t('fusionWb.noPinned')} /> }}
        renderItem={(p) => (
          <List.Item
            actions={editable ? [<Button key="x" size="small" type="text" onClick={() => onPin(p)}>{t('fusionWb.unpin')}</Button>] : []}
          >
            <a onClick={() => onSelect({ kind: p.type === 'entity' ? 'node' : 'edge', id: p.id })}>
              <Tag>{t(`common:object.${p.type}`)}</Tag>
              <bdi>{name(p)}</bdi>
            </a>
          </List.Item>
        )}
      />
      {session.assessment_ids.length > 0 && (
        <>
          <Typography.Text strong>{t('fusionWb.writtenAssessments')}</Typography.Text>
          <Space wrap>
            {session.assessment_ids.map((a) => (
              <Link key={a} to={`/assessments/${a}`}>
                {a}
              </Link>
            ))}
          </Space>
        </>
      )}
      <Can perm="biz.assessment:edit" write>
        <Button type="primary" disabled={session.status !== 'OPEN'} onClick={onWrite}>
          {t('fusionWb.writeAssessment')}
        </Button>
      </Can>
    </Space>
  );
}

/**
 * 写成结论（3.3 第 4 条）：依据为钉选的对象，没有钉选时取 AI 引用到的实体和关系；陈述从 AI 研判预填（去掉引用，带可删除的标记）；
 * 提交前列出依据重叠一半以上的未终结结论。分析员评级和有效期由分析员自己填写。
 */
function WriteAssessment({
  session,
  brief,
  versions,
  nodes,
  onClose,
  onCreated,
}: {
  session: FusionSession;
  brief: BriefResult | null;
  versions: Map<string, number>;
  nodes: Map<string, Entity>;
  onClose: () => void;
  onCreated: (id: string) => void;
}) {
  const { t } = useTranslation('wb');
  const err = useErrorMessage();
  const nav = useNavigate();
  const [form] = Form.useForm();
  const [busy, setBusy] = useState(false);
  const initialBasis = useMemo(() => basisFor(session.pinned, brief?.citations ?? [], versions), [session.pinned, brief, versions]);
  const [basis, setBasis] = useState<PinnedRef[]>(initialBasis);
  const refs = basis.map((b) => `${b.type}:${b.id}`);
  const similar = useQuery({
    queryKey: ['fusion-similar', session.id, refs.join(',')],
    queryFn: () => biz.get<SimilarAssessment[]>(`/fusion/sessions/${session.id}/similar-assessments`, { basis: refs.join(',') }),
    enabled: refs.length > 0,
  });

  const submit = async (v: { title: string; statement: string; analyst_rating?: number; valid_until?: { toISOString(): string } } & AssessmentStructureValues) => {
    setBusy(true);
    try {
      const r = await biz.post<Row>('/assessments', {
        ...structurePayload(v),
        title: v.title,
        statement: v.statement,
        basis: basis.map((b) => ({ type: b.type, id: b.id, version: b.version ?? undefined })),
        analyst_rating: v.analyst_rating,
        valid_until: v.valid_until?.toISOString(),
      });
      onCreated(String(r.id));
      nav(`/assessments/${String(r.id)}`);
    } catch (e) {
      err(e);
    } finally {
      setBusy(false);
    }
  };

  return (
    <Modal
      open
      width={720}
      title={t('fusionWb.writeAssessment')}
      okText={t('common:action.save')}
      confirmLoading={busy}
      okButtonProps={{ disabled: basis.length === 0 }}
      onCancel={onClose}
      onOk={() => form.submit()}
    >
      <Form
        form={form}
        layout="vertical"
        onFinish={submit}
        initialValues={{
          title: session.title,
          statement: brief ? prefillStatement(brief.sections, brief.answer, t('fusionWb.aiDrafted')) : '',
          ...prefillStructured(brief?.sections),
        }}
      >
        <Form.Item name="title" label={t('common:field.title')} rules={[{ required: true, whitespace: true }]}>
          <Input maxLength={500} dir="auto" />
        </Form.Item>
        <Form.Item
          name="statement"
          label={t('assess.statement')}
          extra={brief ? t('fusionWb.prefillHint') : undefined}
          rules={[{ required: true, whitespace: true }]}
        >
          <Input.TextArea rows={7} maxLength={20000} dir="auto" />
        </Form.Item>
        <Form.Item label={t('assess.basis')} required extra={session.pinned.length ? undefined : t('fusionWb.basisFromCitations')}>
          {basis.length === 0 ? (
            <Typography.Text type="danger">{t('assess.needBasis')}</Typography.Text>
          ) : (
            <Space wrap>
              {basis.map((b) => (
                <Tag key={b.id} closable onClose={() => setBasis((xs) => xs.filter((x) => x.id !== b.id))}>
                  {t(`common:object.${b.type}`)} <bdi>{b.type === 'entity' ? (nodes.get(b.id)?.label ?? b.id) : b.id}</bdi>
                </Tag>
              ))}
            </Space>
          )}
        </Form.Item>
        {(similar.data ?? []).length > 0 && (
          <Alert
            type="warning"
            showIcon
            style={{ marginBlockEnd: 12 }}
            message={t('fusionWb.similar')}
            description={
              <List
                size="small"
                dataSource={similar.data}
                renderItem={(a) => (
                  <List.Item>
                    <Space wrap>
                      <Link to={`/assessments/${a.id}`} target="_blank">
                        <bdi>{a.title}</bdi>
                      </Link>
                      <StatusTag value={a.state} />
                      <Typography.Text type="secondary">{t('fusionWb.overlap', { pct: Math.round(a.overlap * 100) })}</Typography.Text>
                    </Space>
                  </List.Item>
                )}
              />
            }
          />
        )}
        <AssessmentStructureFields />
        {brief?.sections && <Typography.Paragraph type="secondary">{t('fusionWb.structuredPrefillHint')}</Typography.Paragraph>}
        <Space>
          <Form.Item name="analyst_rating" label={t('assess.rating')} tooltip={t('assess.ratingHint')}>
            <InputNumber min={1} max={6} />
          </Form.Item>
          <Form.Item name="valid_until" label={t('assess.validUntil')} tooltip={t('assess.validHint')}>
            <DatePicker showTime />
          </Form.Item>
        </Space>
      </Form>
    </Modal>
  );
}

