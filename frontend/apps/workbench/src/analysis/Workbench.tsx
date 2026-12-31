import { api, type Entity, type Relation, type Row } from '@basira/api';
import { Can, useSession } from '@basira/auth';
import { formatBytes } from '@basira/i18n';
import { GraphCanvas } from '@basira/graph';
import { useOntology } from '@basira/ontology';
import { JobStatusBar } from '../components/JobStatusBar';
import { CorrectAssetButton } from '../components/AssetCorrection';
import { ActionButton, ClassificationTag, DateTime, errorText, MachineTag, SeverityTag, StatusTag, TierTag, useFormat, useUrlParam } from '@basira/ui';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Alert, Button, Card, Descriptions, Empty, Form, Input, List, Radio, Space, Spin, Tabs, Tag, Typography } from 'antd';
import { DeleteOutlined, EditOutlined, FileSearchOutlined, PlusOutlined, ReloadOutlined } from '@ant-design/icons';
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router';
import { biz, itemsOf } from '../biz';
import { SpeakersPanel } from '../components/SpeakersPanel';
import { type Speaker, speakerNames } from '../voiceprint';
import { markMentions } from '../pages/AssetDetail';
import { type AudioHandle, AudioPanel } from './AudioPanel';
import { AddEntityButton, AddRelationButton, EditEntityButton, EditRelationButton } from './GraphEdit';
import { TranscriptEditor } from './TranscriptEditor';
import {
  type AnalysisKind, type AssetGraph, entityActions, type Excerpt, excerptFromSelection, formatOf, groupEntities, IN_PROGRESS,
  joinedText, languageName, type Mention, phaseOf, relationActions, type Segment, segmentAt, speakerColor, timecode, reasonKey,
} from './model';
import { baseLang, translationFor, useUiLang } from '../translation';
import { SnippetCheck } from '../components/SnippetCheck';
import { RiskBreakdown, RiskTag, useRisk } from '../components/Risk';

type View = 'both' | 'original' | 'translation';

/**
 * 研判工作台的中栏和右栏（文档情报中心、音频分析台共用）。
 * 中栏：原文与译文（音频另有播放、波形和说话人时间轨），在原文中划选文字可加入证据池。
 * 右栏：摘要、实体、关系与本文档图谱、证据池、说话人（音频）、处理记录。
 * 实体和关系是融合时由这份素材的证据生成的图谱对象；确认关系走审批，驳回、恢复是对候选对象的直接修改。
 */
/** 引擎给出真实得分时，低于此值的段标“低置信度”。 */
const LOW_CONFIDENCE = 0.6;

export function Workbench({ kind, assetId }: { kind: AnalysisKind; assetId: string }) {
  const { t } = useTranslation('wb');
  const f = useFormat();
  const qc = useQueryClient();
  const nav = useNavigate();
  const myOrg = useSession((s) => s.me?.org_id ?? '');
  const ontology = useOntology();
  const key = ['analysis', assetId] as const;

  const asset = useQuery({
    queryKey: [...key, 'asset'],
    queryFn: () => biz.get<Row>(`/assets/${assetId}`),
    refetchInterval: (q) => (IN_PROGRESS.includes(String(q.state.data?.status)) ? 10_000 : false),
  });
  const status = String(asset.data?.status ?? '');
  const ready = status === 'PROCESSED' || status === 'FAILED';
  const segs = useQuery({ queryKey: [...key, 'segments', status], queryFn: () => biz.get<unknown>(`/assets/${assetId}/segments`) });
  const ments = useQuery({ queryKey: [...key, 'mentions', status], queryFn: () => biz.get<unknown>(`/assets/${assetId}/mentions`) });
  const graph = useQuery({ queryKey: [...key, 'graph', status], queryFn: () => biz.get<AssetGraph>(`/assets/${assetId}/graph`) });
  const excerpts = useQuery({ queryKey: [...key, 'excerpts'], queryFn: () => biz.get<Excerpt[]>('/excerpts', { asset_id: assetId }) });
  const media = useQuery({
    queryKey: [...key, 'url'],
    queryFn: () => biz.get<{ url: string }>(`/assets/${assetId}/download-url`),
    enabled: kind === 'audio',
    staleTime: 240_000,
  });

  const segments = useMemo(() => itemsOf<Segment>(segs.data).sort((a, b) => a.seq - b.seq), [segs.data]);
  const mentions = useMemo(() => itemsOf<Mention>(ments.data), [ments.data]);
  const bySeg = useMemo(() => {
    const m = new Map<string, Mention[]>();
    mentions.forEach((x) => x.segment_id && m.set(x.segment_id, [...(m.get(x.segment_id) ?? []), x]));
    return m;
  }, [mentions]);
  // 按界面语言选用译文（处理时已生成中文、英文、阿拉伯文，跳过原文语种）
  const uiLang = useUiLang();
  const hasTranslation = segments.some((s) => translationFor(s, uiLang, s.language));
  const speakers = useMemo(() => [...new Set(segments.map((s) => s.speaker_label ?? ''))], [segments]);
  // 与“说话人”页共用缓存；确认过身份的说话人用实体名称代替 S1、S2 显示
  const spk = useQuery({
    queryKey: ['asset', assetId, 'speakers'],
    queryFn: () => biz.get<Speaker[]>(`/assets/${assetId}/speakers`),
    enabled: kind === 'audio',
  });
  const names = useMemo(() => speakerNames(spk.data), [spk.data]);

  const [view, setView] = useState<View>('both');
  const [editing, setEditing] = useState(false);
  const [tab, setTab] = useUrlParam('tab', 'summary');
  const [focus, setFocus] = useState<string | null>(null);
  const [nowMs, setNowMs] = useState(0);
  const [follow, setFollow] = useState(true);
  const [selection, setSelection] = useState<ReturnType<typeof excerptFromSelection>>(null);
  const audio = useRef<AudioHandle>(null);
  const textBox = useRef<HTMLDivElement>(null);
  const playing = kind === 'audio' ? segmentAt(segments, nowMs) : undefined;

  useEffect(() => {
    setFocus(null);
    setSelection(null);
    setEditing(false);
  }, [assetId]);

  const locate = useCallback((segId?: string | null, ms?: number | null) => {
    if (segId) {
      setFocus(segId);
      textBox.current?.querySelector(`[data-seg="${CSS.escape(segId)}"]`)?.scrollIntoView({ block: 'center', behavior: 'smooth' });
    }
    const s = segId ? segments.find((x) => x.id === segId) : undefined;
    const at = ms ?? s?.start_ms;
    if (kind === 'audio' && at != null) audio.current?.seek(at);
  }, [segments, kind]);

  // 跟随播放：当前段滚动到可见处
  useEffect(() => {
    if (!follow || !playing) return;
    textBox.current?.querySelector(`[data-seg="${CSS.escape(playing.id)}"]`)?.scrollIntoView({ block: 'nearest' });
  }, [playing, follow]);

  const onMouseUp = () => {
    const sel = window.getSelection();
    if (!sel || sel.isCollapsed || !textBox.current) {
      setSelection(null);
      return;
    }
    const segOf = (n: Node | null) => (n instanceof Element ? n : n?.parentElement)?.closest('[data-seg]')?.getAttribute('data-seg');
    const a = segOf(sel.anchorNode);
    const b = segOf(sel.focusNode);
    const inside = textBox.current.contains(sel.anchorNode);
    setSelection(inside && a && a === b ? excerptFromSelection(sel.toString(), a, segments) : null);
  };

  const invalidate = () => void qc.invalidateQueries({ queryKey: key });

  if (asset.isError) return <Alert type="error" showIcon message={errorText(asset.error)} />;
  if (asset.isLoading) return <div style={{ padding: 48, textAlign: 'center' }}><Spin /></div>;
  const a = asset.data!;
  const phase = phaseOf(status);
  const external = segments.some((s) => String(s.model_name ?? '').includes('external'));

  const center = (
    <div className="basira-wb-center">
      <Card size="small" className="basira-wb-head">
        <Space wrap style={{ justifyContent: 'space-between', width: '100%' }}>
          <Space wrap>
            <Typography.Title level={5} style={{ margin: 0 }} dir="auto">{String(a.title ?? assetId)}</Typography.Title>
            <ClassificationTag value={a.classification as string} />
            <StatusTag value={status} />
            {a.language ? <Tag bordered={false}>{languageName(String(a.language), f.lang)}</Tag> : null}
            <Tag bordered={false}>{formatOf(a.mime_type as string)}</Tag>
            {Number(a.transcript_version ?? 0) > 0 && (
              <Tag color="gold" title={t('analysis.transcript.revisedHint')}>{t('analysis.transcript.revised', { version: Number(a.transcript_version) })}</Tag>
            )}
          </Space>
          <Space wrap>
            <Can perm="me.job:reprocess" write>
              <ActionButton
                label={t('analysis.reprocess')}
                button={{ icon: <ReloadOutlined />, size: 'small' }}
                description={t('analysis.reprocessDesc')}
                reason="none"
                disabledReason={IN_PROGRESS.includes(status) ? t('analysis.busy') : null}
                onSubmit={() => api.post('/api/model/jobs:reprocess', { asset_ids: [assetId] })}
                onDone={invalidate}
              />
            </Can>
            <Can perm="biz.asset:archive" write>
              {status === 'ARCHIVED' ? (
                <ActionButton
                  label={t('analysis.restore')}
                  button={{ size: 'small' }}
                  description={t('analysis.restoreDesc')}
                  reason="none"
                  onSubmit={(_, k) => biz.post(`/assets/${assetId}:restore`, {}, k)}
                  onDone={invalidate}
                />
              ) : (
                <ActionButton
                  label={t('analysis.archive')}
                  button={{ size: 'small', danger: true }}
                  description={t('analysis.archiveDesc')}
                  reason="required"
                  disabledReason={IN_PROGRESS.includes(status) ? t('analysis.busy') : null}
                  onSubmit={(v, k) => biz.post(`/assets/${assetId}:archive`, { reason: v.reason }, k)}
                  onDone={invalidate}
                />
              )}
            </Can>
            <CorrectAssetButton assetId={assetId} classification={a.classification as string} language={a.language as string | null} onDone={invalidate} />
            <Button size="small" icon={<FileSearchOutlined />} onClick={() => nav(`/assets/${assetId}`)}>{t('analysis.assetDetail')}</Button>
          </Space>
        </Space>
        {(a.metadata as Row | undefined)?.description ? (
          <Typography.Paragraph type="secondary" style={{ margin: '8px 0 0' }} dir="auto">{String((a.metadata as Row).description)}</Typography.Paragraph>
        ) : null}
      </Card>

      {status === 'ARCHIVED' && (
        <Alert type="warning" showIcon message={t('analysis.archivedTitle')}
          description={t('analysis.archivedInfo', { reason: String(a.archive_reason ?? '—') })} />
      )}
      {phase === 'queued' || phase === 'processing' ? (
        <Alert type="info" showIcon message={t(`analysis.phase.${phase}`)} description={t('analysis.processingHint')} />
      ) : phase === 'failed' ? (
        <Alert type="error" showIcon message={t('analysis.phase.failed')} description={a.status_reason ? t(reasonKey(String(a.status_reason)).key, { code: String(a.status_reason) }) : ''} />
      ) : null}
      {/* 部分完成、等待的原因；失败时提供“从失败步骤继续”（评审 Z09、Z46） */}
      <JobStatusBar assetId={assetId} onChanged={invalidate} showFailed={phase !== 'failed'} />

      {kind === 'audio' && (
        <Card size="small">
          {media.data?.url ? (
            <AudioPanel ref={audio} url={media.data.url} sizeBytes={a.size_bytes as number} durationMs={a.duration_ms as number}
              segments={segments} names={names} onTime={setNowMs} follow={follow} onFollow={setFollow} />
          ) : media.isError ? (
            <Alert type="warning" showIcon message={t('analysis.audio.noUrl')} />
          ) : (
            <Spin />
          )}
        </Card>
      )}

      <Card
        size="small"
        className="basira-wb-text"
        title={kind === 'audio' ? t('analysis.audio.transcript') : t('analysis.document.text')}
        extra={
          <Space>
            {kind === 'audio' && segments.length > 0 && !editing && (
              <Can perm="biz.transcript:edit" write>
                <Button size="small" icon={<EditOutlined />} disabled={!ready} title={!ready ? t('analysis.busy') : undefined}
                  onClick={() => setEditing(true)}>{t('analysis.transcript.edit')}</Button>
              </Can>
            )}
            {segments.length > 0 && <MachineTag model={segments[0].model_name} external={external} />}
            <Radio.Group size="small" value={view} onChange={(e) => setView(e.target.value)} optionType="button" buttonStyle="solid"
              options={[
                { value: 'both', label: t('analysis.view.both'), disabled: !hasTranslation },
                { value: 'original', label: t('analysis.view.original') },
                { value: 'translation', label: t('analysis.view.translation'), disabled: !hasTranslation },
              ]} />
          </Space>
        }
      >
        {selection && (
          <div className="basira-selection" role="status">
            <Typography.Text ellipsis style={{ maxWidth: '60%' }}>“<bdi>{selection.text}</bdi>”</Typography.Text>
            <Can perm="biz.assessment:edit" write fallback={<Typography.Text type="secondary">{t('analysis.evidence.noPerm')}</Typography.Text>}>
              <ActionButton
                label={t('analysis.evidence.add')}
                button={{ type: 'primary', size: 'small', icon: <PlusOutlined /> }}
                reason="none"
                title={t('analysis.evidence.add')}
                description={<span dir="auto">{selection.text}</span>}
                fields={() => (
                  <Form.Item name="note" label={t('analysis.evidence.note')}>
                    <Input.TextArea rows={2} maxLength={1000} dir="auto" />
                  </Form.Item>
                )}
                onSubmit={(v, k) => biz.post('/excerpts', { asset_id: assetId, ...selection, note: v.note || undefined }, k)}
                onDone={() => {
                  setSelection(null);
                  window.getSelection()?.removeAllRanges();
                  void excerpts.refetch();
                }}
              />
            </Can>
          </div>
        )}
        {editing ? (
          <TranscriptEditor assetId={assetId} segments={segments} names={names} version={Number(a.transcript_version ?? 0)}
            onCancel={() => setEditing(false)}
            onSaved={() => {
              setEditing(false);
              invalidate();
            }} />
        ) : segments.length === 0 ? (
          <Empty description={ready ? t('asset.noSegments') : t('analysis.waiting')} />
        ) : (
          <div ref={textBox} className={`basira-wb-segments${names.size ? ' has-names' : ''}`} onMouseUp={onMouseUp}>
            {/* 本期需求第 13 条（决策 5 方案 B）：只标“机器转写·未校核”，不编造置信度；引擎给出真实得分时逐段显示 */}
            {kind === 'audio' && (
              <div className="basira-transcript-status" style={{ marginBlockEnd: 8 }}>
                {Number(a.transcript_version ?? 0) > 0 ? (
                  <Tag color="green" title={t('analysis.transcript.reviewedHint')}>{t('analysis.transcript.reviewed', { version: Number(a.transcript_version) })}</Tag>
                ) : (
                  <Tag color="orange" title={t('analysis.transcript.machineHint')}>{t('analysis.transcript.machine')}</Tag>
                )}
              </div>
            )}
            {!hasTranslation && segments.some((s) => baseLang(s.language) !== uiLang) && <Typography.Paragraph type="secondary">{t('analysis.noTranslation')}</Typography.Paragraph>}
            {segments.map((s) => {
              const active = s.id === focus || s.id === playing?.id;
              return (
                <div key={s.id} className={`basira-seg${active ? ' is-active' : ''}${view === 'both' && hasTranslation ? ' is-split' : ''}`}>
                  {kind === 'audio' && (
                    <button type="button" className="basira-seg-time" onClick={() => locate(s.id)} dir="ltr"
                      aria-label={t('analysis.audio.playFrom', { time: timecode(s.start_ms) })}>
                      {timecode(s.start_ms)}
                      {s.speaker_label && (
                        <span className="basira-seg-speaker" style={{ borderColor: speakerColor(s.speaker_label, speakers) }}
                          title={names.has(s.speaker_label) ? t('analysis.audio.confirmedSpeaker', { label: s.speaker_label }) : undefined}>
                          {names.get(s.speaker_label) ?? s.speaker_label}
                        </span>
                      )}
                    </button>
                  )}
                  {view !== 'translation' && (
                    <div className="basira-seg-text" data-seg={s.id} dir="auto" lang={s.language ?? undefined}>
                      {kind === 'audio' && typeof s.confidence === 'number' && s.confidence < LOW_CONFIDENCE && (
                        <Tag className="basira-seg-origin" color="gold" title={t('analysis.transcript.lowHint', { value: s.confidence.toFixed(2) })}>
                          {t('analysis.transcript.low')}
                        </Tag>
                      )}
                      {(s.origin === 'ocr_image' || s.origin === 'ocr') && (
                        <Tag className="basira-seg-origin" color={s.origin === 'ocr_image' ? 'purple' : 'default'}
                          title={t(`analysis.origin.${s.origin}Hint`)}>
                          {t(`analysis.origin.${s.origin}`)}
                        </Tag>
                      )}
                      {markMentions(s.text, bySeg.get(s.id) ?? []).map((p, i) =>
                        typeof p === 'string' ? <span key={i}>{p}</span> : <mark key={i} title={p.m.entity_type} className="basira-mark">{p.text}</mark>,
                      )}
                    </div>
                  )}
                  {view !== 'original' && hasTranslation && (
                    <div className="basira-seg-translation" dir="auto" lang={uiLang}>
                      {translationFor(s, uiLang, s.language) ?? <Typography.Text type="secondary">{t('analysis.untranslated')}</Typography.Text>}
                    </div>
                  )}
                </div>
              );
            })}
          </div>
        )}
      </Card>
    </div>
  );

  const g = graph.data;
  const entities = g?.entities ?? [];
  const relations = g?.relations ?? [];
  const byId = new Map(entities.map((e) => [e.id, e]));
  const firstMention = (label: string, aliases: string[] = []) => {
    const names = [label, ...aliases].map((x) => x.toLowerCase());
    return mentions.find((m) => names.includes(m.text.toLowerCase()));
  };
  const changes = (body: Record<string, unknown>, k: string) => biz.post('/graph/changes', body, k);

  const right = (
    <Card size="small" className="basira-wb-right" styles={{ body: { padding: '0 12px 12px' } }}>
      <Tabs
        size="small"
        activeKey={tab}
        onChange={setTab}
        items={[
          { key: 'summary', label: t('analysis.tab.summary'), children: <Summary assetId={assetId} segments={segments} classification={a.classification as string} /> },
          { key: 'risk', label: t('analysis.tab.risk'), children: <RiskPanel assetId={assetId} /> },
          {
            key: 'entities',
            label: t('analysis.tab.entities', { count: entities.length }),
            children: graph.isError ? <Alert type="error" message={errorText(graph.error)} /> : (<>
              <div className="basira-wb-toolbar">
                <AddEntityButton assetId={assetId} segments={segments} focus={focus} onDone={invalidate} />
              </div>
              {entities.length === 0 ? (
              <>
                <Empty description={ready ? t('analysis.entities.none') : t('analysis.waiting')} />
                {mentions.length > 0 && <MentionList mentions={mentions} onLocate={(m) => locate(m.segment_id)} />}
              </>
            ) : (
              groupEntities(entities).map(([type, list]) => (
                <div key={type} className="basira-group">
                  <Typography.Text type="secondary">{ontology?.typeName(type, f.lang) ?? type} · {list.length}</Typography.Text>
                  <List size="small" dataSource={list} renderItem={(e) => {
                    const acts = entityActions(e, myOrg);
                    const m = firstMention(e.label, e.aliases);
                    return (
                      <List.Item style={{ opacity: e.state === 'denied' ? 0.55 : 1 }}
                        actions={[
                          acts.deny && <EditEntityButton key="edit" entity={e} onDone={invalidate} />,
                          acts.deny && (
                            <Can key="deny" perm="biz.graph:edit" write>
                              <ActionButton label={t('analysis.deny')} button={{ size: 'small', type: 'link', danger: true }} reason="required"
                                description={t('analysis.entities.denyDesc', { name: e.label })}
                                onSubmit={(v, k) => changes({ reason: v.reason, entities: [{ id: e.id, expected_version: e.version, state: 'denied' }] }, k)}
                                onDone={invalidate} />
                            </Can>
                          ),
                          acts.restore && (
                            <Can key="restore" perm="biz.graph:edit" write>
                              <ActionButton label={t('analysis.restore')} button={{ size: 'small', type: 'link' }} reason="required"
                                onSubmit={(v, k) => changes({ reason: v.reason, entities: [{ id: e.id, expected_version: e.version, state: 'active' }] }, k)}
                                onDone={invalidate} />
                            </Can>
                          ),
                        ].filter(Boolean)}
                      >
                        <Space size={4} wrap>
                          {m ? (
                            <Typography.Link onClick={() => locate(m.segment_id)} dir="auto">{e.label}</Typography.Link>
                          ) : (
                            <span dir="auto">{e.label}</span>
                          )}
                          <TierTag tier={e.tier} orgId={e.org_id} />
                          {e.state === 'denied' && <Tag>{t('analysis.denied')}</Tag>}
                          <Typography.Link onClick={() => nav(`/entities/${e.id}`)} style={{ fontSize: 12 }}>{t('analysis.open')}</Typography.Link>
                        </Space>
                      </List.Item>
                    );
                  }} />
                </div>
              ))
            )}
            </>),
          },
          {
            key: 'relations',
            label: t('analysis.tab.relations', { count: relations.length }),
            children: (<>
              <div className="basira-wb-toolbar">
                <AddRelationButton assetId={assetId} segments={segments} entities={entities} myOrg={myOrg} focus={focus} onDone={invalidate} />
              </div>
              {relations.length === 0 ? (
              <Empty description={ready ? t('analysis.relations.none') : t('analysis.waiting')} />
            ) : (
              <>
                <GraphCanvas
                  nodes={entities as unknown as Entity[]}
                  edges={relations as unknown as Relation[]}
                  ontology={ontology}
                  lang={f.lang}
                  height={240}
                  ariaLabel={t('analysis.relations.graph')}
                  onSelect={(s) => s?.kind === 'node' && nav(`/entities/${s.id}`)}
                />
                <List size="small" dataSource={relations} renderItem={(r) => {
                  const acts = relationActions(r, myOrg);
                  const name = `${byId.get(r.source_entity_id)?.label ?? r.source_entity_id} — ${ontology?.relationName(r.type, f.lang) ?? r.type} — ${byId.get(r.target_entity_id)?.label ?? r.target_entity_id}`;
                  return (
                    <List.Item style={{ display: 'block', opacity: r.state === 'denied' ? 0.55 : 1 }}>
                      <div dir="auto">{name}</div>
                      <Space size={4} wrap style={{ marginBlock: 4 }}>
                        <TierTag tier={r.tier} orgId={r.org_id} />
                        {r.state === 'denied' && <Tag>{t('analysis.denied')}</Tag>}
                        {r.corroboration_strength && <Tag bordered={false}>{t('graph.strength', { value: t(`common:strength.${r.corroboration_strength}`, { defaultValue: r.corroboration_strength }) })}</Tag>}
                        {r.machine_confidence != null && <Typography.Text type="secondary">{t('asset.confidence')} {f.number(r.machine_confidence, 2)}</Typography.Text>}
                      </Space>
                      {r.snippet && (
                        <Typography.Paragraph className="basira-snippet" dir="auto" onClick={() => locate(r.segment_id)}
                          style={{ cursor: r.segment_id ? 'pointer' : undefined, marginBlockEnd: 4 }}>
                          {r.snippet}
                          <SnippetCheck verified={r.snippet_verified} />
                        </Typography.Paragraph>
                      )}
                      <Space size={0} wrap>
                        {acts.verify && (
                          <Can perm="biz.assessment:submit" write>
                            <ActionButton label={t('analysis.relations.verify')} button={{ size: 'small', type: 'link' }} reason="required"
                              description={t('graph.verifyDesc')}
                              onSubmit={(v, k) => biz.post(`/graph/relations/${r.id}:verify`, { reason: v.reason, expected_version: r.version }, k)}
                              onDone={() => invalidate()} />
                          </Can>
                        )}
                        {acts.deny && <EditRelationButton assetId={assetId} relation={r} entities={entities} myOrg={myOrg} onDone={invalidate} />}
                        {acts.deny && (
                          <Can perm="biz.graph:edit" write>
                            <ActionButton label={t('analysis.deny')} button={{ size: 'small', type: 'link', danger: true }} reason="required"
                              description={t('analysis.relations.denyDesc')}
                              onSubmit={(v, k) => changes({ reason: v.reason, relations: [{ id: r.id, expected_version: r.version, state: 'denied' }] }, k)}
                              onDone={invalidate} />
                          </Can>
                        )}
                        {acts.restore && (
                          <Can perm="biz.graph:edit" write>
                            <ActionButton label={t('analysis.restore')} button={{ size: 'small', type: 'link' }} reason="required"
                              onSubmit={(v, k) => changes({ reason: v.reason, relations: [{ id: r.id, expected_version: r.version, state: 'system_discovered' }] }, k)}
                              onDone={invalidate} />
                          </Can>
                        )}
                        <Can perm="biz.assessment:edit" write>
                          <Button size="small" type="link" onClick={() => nav(`/assessments?basis=relation:${r.id}:${r.version}`)}>{t('graph.writeAssessment')}</Button>
                        </Can>
                      </Space>
                    </List.Item>
                  );
                }} />
              </>
            )}
            </>),
          },
          {
            key: 'evidence',
            label: t('analysis.tab.evidence', { count: excerpts.data?.length ?? 0 }),
            children: (
              <>
                <Typography.Paragraph type="secondary">{t('analysis.evidence.hint')}</Typography.Paragraph>
                {(excerpts.data ?? []).length === 0 ? (
                  <Empty description={t('analysis.evidence.empty')} />
                ) : (
                  <List size="small" dataSource={excerpts.data} renderItem={(x) => (
                    <List.Item actions={[
                      <Can key="del" perm="biz.assessment:edit" write>
                        <ActionButton label={<DeleteOutlined />} button={{ size: 'small', type: 'text', 'aria-label': t('common:action.delete') }} reason="none"
                          title={t('analysis.evidence.delete')}
                          onSubmit={() => api.del(`/api/biz/excerpts/${x.id}`)} onDone={() => void excerpts.refetch()} />
                      </Can>,
                    ]}>
                      <div style={{ cursor: x.segment_id ? 'pointer' : undefined }} onClick={() => locate(x.segment_id, x.start_ms)}>
                        <div>“<bdi>{x.text}</bdi>”</div>
                        {x.note && <Typography.Text type="secondary" dir="auto">{x.note}</Typography.Text>}
                        <div style={{ fontSize: 12, color: 'var(--basira-text-muted)' }}>
                          {kind === 'audio' && x.start_ms != null && <span dir="ltr">{timecode(x.start_ms)} · </span>}
                          <bdi>{x.created_by}</bdi> · <DateTime value={x.created_at} />
                        </div>
                      </div>
                    </List.Item>
                  )} />
                )}
              </>
            ),
          },
          ...(kind === 'audio' ? [{ key: 'speakers', label: t('speakers.tab'), children: <SpeakersPanel assetId={assetId} /> }] : []),
          {
            key: 'meta',
            label: t('analysis.tab.processing'),
            children: (
              <Descriptions size="small" column={1} bordered>
                <Descriptions.Item label={t('common:field.status')}><StatusTag value={status} /></Descriptions.Item>
                {a.status_reason ? <Descriptions.Item label={t('analysis.reason')}>{t(reasonKey(String(a.status_reason)).key, { code: String(a.status_reason) })}</Descriptions.Item> : null}
                <Descriptions.Item label={t('asset.model')}>
                  <bdi>{segments[0] ? `${segments[0].model_name ?? ''} ${segments[0].model_version ?? ''}` : '—'}</bdi>
                </Descriptions.Item>
                <Descriptions.Item label={t('asset.external')}>{external ? t('common:yes') : t('common:no')}</Descriptions.Item>
                <Descriptions.Item label={t('upload.size')}>{a.size_bytes ? formatBytes(Number(a.size_bytes)) : '—'}</Descriptions.Item>
                {kind === 'audio' && <Descriptions.Item label={t('analysis.audio.duration')}>{timecode(a.duration_ms as number) || '—'}</Descriptions.Item>}
                <Descriptions.Item label={t('analysis.segments')}>{segments.length}</Descriptions.Item>
                <Descriptions.Item label={t('asset.ingested')}><DateTime value={a.ingested_at as string} /></Descriptions.Item>
                <Descriptions.Item label="ID"><bdi>{assetId}</bdi></Descriptions.Item>
              </Descriptions>
            ),
          },
        ]}
      />
    </Card>
  );

  return (
    <div className="basira-wb-body">
      {center}
      {right}
    </div>
  );
}

/** 摘要：按需调用模型服务生成（不保存）；按素材密级路由模型。 */
interface AssetAlert {
  id: string;
  title: string;
  severity: string;
  status: string;
  hit_count: number;
  last_hit_at: string;
}

/** 风险与告警（doc/风险分制设计.md 第 7 节）：本素材在本组织的风险分和构成，以及本组织针对本素材的告警。 */
function RiskPanel({ assetId }: { assetId: string }) {
  const { t } = useTranslation('wb');
  const nav = useNavigate();
  const risk = useRisk([assetId]);
  const r = risk.byId.get(assetId);
  const alerts = useQuery({
    queryKey: ['alerts', 'asset', assetId],
    queryFn: () => biz.get<AssetAlert[]>('/alerts', { asset_id: assetId, limit: 20 }),
  });
  return (
    <div>
      <div className="basira-section-label" style={{ marginBlock: '8px 4px' }}>{t('risk.title')}</div>
      {risk.query.isLoading ? (
        <Spin size="small" />
      ) : r ? (
        <>
          <div style={{ marginBlockEnd: 8 }}><RiskTag risk={r} /></div>
          <RiskBreakdown risk={r} />
        </>
      ) : (
        <Typography.Paragraph type="secondary">{t('risk.none')}</Typography.Paragraph>
      )}
      <div className="basira-section-label" style={{ marginBlock: '16px 4px' }}>{t('risk.alerts')}</div>
      {alerts.isLoading ? (
        <Spin size="small" />
      ) : (alerts.data ?? []).length === 0 ? (
        <Typography.Paragraph type="secondary">{t('risk.noAlerts')}</Typography.Paragraph>
      ) : (
        <List size="small" dataSource={alerts.data} renderItem={(x) => (
          <List.Item style={{ display: 'block', cursor: 'pointer' }} onClick={() => nav(`/alerts/${x.id}`)}>
            <Space size={4} wrap>
              <SeverityTag value={x.severity} />
              <StatusTag value={x.status} />
              <Typography.Link dir="auto">{x.title}</Typography.Link>
            </Space>
            <div><Typography.Text type="secondary" style={{ fontSize: 12 }}>
              {t('alerts.lastHit')} <DateTime value={x.last_hit_at} /> · {t('alerts.hits')} {x.hit_count}
            </Typography.Text></div>
          </List.Item>
        )} />
      )}
    </div>
  );
}

function Summary({ assetId, segments, classification }: { assetId: string; segments: Segment[]; classification?: string }) {
  const { t, i18n } = useTranslation('wb');
  const text = joinedText(segments);
  const m = useMutation({
    mutationKey: ['summary', assetId],
    mutationFn: () => api.post<{ summary: string; model_name?: string; network?: string }>('/api/model/v1/summarize', {
      text, target: i18n.language.split('-')[0], max_sentences: 6, classification,
    }),
  });
  useEffect(() => m.reset(), [assetId]); // eslint-disable-line react-hooks/exhaustive-deps
  return (
    <>
      {m.data ? (
        <>
          <MachineTag model={m.data.model_name} external={m.data.network === 'EXTERNAL'} />
          {m.data.model_name && (
            <Typography.Text type="secondary" style={{ fontSize: 12, marginInlineStart: 4 }}>
              {t('analysis.summary.byModel', { model: m.data.model_name })}
            </Typography.Text>
          )}
          <Typography.Paragraph dir="auto" style={{ whiteSpace: 'pre-wrap', marginBlockStart: 8 }}>{m.data.summary}</Typography.Paragraph>
        </>
      ) : (
        <Typography.Paragraph type="secondary">{text ? t('analysis.summary.hint') : t('analysis.summary.noText')}</Typography.Paragraph>
      )}
      {m.isError && <Alert type="warning" showIcon style={{ marginBlockEnd: 8 }} message={t('analysis.summary.failed')} description={errorText(m.error)} />}
      <Can perm="me.model:invoke">
        <Button onClick={() => m.mutate()} loading={m.isPending} disabled={!text}>
          {m.data ? t('analysis.summary.again') : t('analysis.summary.generate')}
        </Button>
      </Can>
    </>
  );
}

/** 还没有进入图谱的实体提及（融合尚未完成或没有生成图谱对象时）。 */
function MentionList({ mentions, onLocate }: { mentions: Mention[]; onLocate: (m: Mention) => void }) {
  const { t } = useTranslation('wb');
  const groups = new Map<string, Mention[]>();
  mentions.forEach((m) => groups.set(m.entity_type, [...(groups.get(m.entity_type) ?? []), m]));
  return (
    <>
      <Typography.Paragraph type="secondary">{t('analysis.entities.mentionsOnly')}</Typography.Paragraph>
      {[...groups.entries()].map(([type, list]) => (
        <div key={type} className="basira-group">
          <Typography.Text type="secondary">{type} · {list.length}</Typography.Text>
          <div>
            {list.map((m) => (
              <Tag key={m.id} style={{ cursor: 'pointer', marginBlockEnd: 4 }} onClick={() => onLocate(m)}><bdi>{m.text}</bdi></Tag>
            ))}
          </div>
        </div>
      ))}
    </>
  );
}
