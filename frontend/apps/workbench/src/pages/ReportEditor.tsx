import { CloseOutlined, PlusOutlined, RobotOutlined } from '@ant-design/icons';
import { api, ApiError, CLASSIFICATIONS, type Row } from '@basira/api';
import { Can, usePerm } from '@basira/auth';
import { ActionButton, ClassificationTag, DateTime, PageHeader, StatusTag, errorText, useFormat } from '@basira/ui';
import { useQueries, useQuery } from '@tanstack/react-query';
import { Alert, Anchor, App, Button, Card, Checkbox, Col, DatePicker, Descriptions, Form, Input, Modal, Row as AntRow, Select, Space, Statistic, Tag, Tooltip } from 'antd';
import { useCallback, useEffect, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { useParams } from 'react-router';
import { OrgSelect } from '../components/pickers';
import { biz } from '../biz';
import { AiDraftBlock, newDraftId, pendingDrafts, type AiDraft } from '../components/AiDraftBlock';
import { DraftModal, type DraftResult } from '../components/DraftModal';
import { ReceiptBar } from '../components/ReceiptBar';
import { ObjectLink } from '../components/links';

/** 回执统计的键 → 通用状态文案（acknowledged 是“已确认”，不是告警的“已认领”）。 */
const RECEIPT_STATUS: Record<string, string> = { delivered: 'DELIVERED', read: 'READ', acknowledged: 'ACKED', revoked: 'REVOKED' };

export interface Ref {
  type: string;
  id: string;
  version?: number;
}

export interface Section {
  key: string;
  title: string;
  content?: string;
  refs?: Ref[];
  /** AI 起草段落（评审 Z40） */
  ai_drafts?: AiDraft[];
}

const REF_TYPES = ['entity', 'relation', 'assessment', 'alert'];
const AUTOSAVE_MS = 30_000;

function refPath(r: Ref): string | null {
  if (r.type === 'entity') return `/graph/entities/${r.id}`;
  if (r.type === 'relation') return `/graph/relations/${r.id}`;
  if (r.type === 'assessment') return `/assessments/${r.id}`;
  if (r.type === 'alert') return `/alerts/${r.id}`;
  return null;
}

/** 引用标签：保存对象 ID 和版本号；对象之后有新版本时提示（6.3）。 */
function RefTag({ r, current, onRemove }: { r: Ref; current?: number; onRemove?: () => void }) {
  const { t } = useTranslation('wb');
  const newer = r.version != null && current != null && current > r.version;
  return (
    <Tag color={newer ? 'orange' : 'blue'} closable={!!onRemove} onClose={onRemove} closeIcon={<CloseOutlined />}>
      <ObjectLink type={r.type} id={r.id} />
      {r.version != null && <span> v{r.version}</span>}
      {newer && (
        <Tooltip title={t('report.newerVersion', { version: current })}>
          <span> ⚠</span>
        </Tooltip>
      )}
    </Tag>
  );
}

/**
 * 报告编辑器（6.3）：章节目录、正文、引用；每 30 秒自动保存（带版本号）；版本冲突时不覆盖，提供查看最新和比较。
 * 签发后显示冻结的快照和回执统计。富文本编辑（TipTap）、拖入引用、模型起草尚未实现。
 */
export default function ReportEditor() {
  const { id = '' } = useParams();
  const { t } = useTranslation('wb');
  const { message } = App.useApp();
  const q = useQuery({ queryKey: ['report', id], queryFn: () => biz.get<Row>(`/reports/${id}`) });
  const r = q.data;
  const status = String(r?.status ?? '');
  const editable = status === 'DRAFT';
  const canEdit = usePerm('biz.report:edit');
  const canDraft = usePerm('me.copilot:use');
  const [drafting, setDrafting] = useState<number | null>(null);
  const [sections, setSections] = useState<Section[]>([]);
  const [title, setTitle] = useState('');
  const [classification, setClassification] = useState<string>('INTERNAL');
  const [dirty, setDirty] = useState(false);
  const [saving, setSaving] = useState(false);
  const [savedAt, setSavedAt] = useState<string | null>(null);
  const f = useFormat();
  const [conflict, setConflict] = useState<Row | null>(null);
  const version = useRef<number>(0);

  useEffect(() => {
    if (!r) return;
    version.current = Number(r.version);
    if (!dirty) {
      setSections(((r.body as Row)?.sections as Section[]) ?? []);
      setTitle(String(r.title ?? ''));
      setClassification(String(r.classification ?? 'INTERNAL'));
    }
  }, [r]); // eslint-disable-line react-hooks/exhaustive-deps

  const change = (fn: (s: Section[]) => Section[]) => {
    setSections((s) => fn(s));
    setDirty(true);
  };

  const save = useCallback(async () => {
    if (!dirty || saving || !editable || conflict) return;
    setSaving(true);
    try {
      const sent = sections;
      const res = await biz.put<Row>(`/reports/${id}`, { expected_version: version.current, title, classification, body: { sections } });
      version.current = Number(res.version);
      setDirty(false);
      // 服务端填写了 AI 段落的起草人、确认人等：保存期间没有新修改时采用服务端的正文
      const saved = ((res.body as Row)?.sections as Section[]) ?? null;
      if (saved) setSections((cur) => (cur === sent ? saved : cur));
      setSavedAt(new Date().toISOString());
    } catch (e) {
      if (e instanceof ApiError && e.isConflict) {
        setConflict(await biz.get<Row>(`/reports/${id}`));
      } else {
        void message.error(errorText(e));
      }
    } finally {
      setSaving(false);
    }
  }, [dirty, saving, editable, conflict, id, title, classification, sections, message]);

  useEffect(() => {
    const h = setInterval(() => void save(), AUTOSAVE_MS);
    return () => clearInterval(h);
  }, [save]);

  // 引用对象的当前版本（检测是否有新版本）
  const allRefs = sections.flatMap((s) => s.refs ?? []).filter((x, i, a) => a.findIndex((y) => y.type === x.type && y.id === x.id) === i);
  const currents = useQueries({
    queries: allRefs.map((x) => ({
      queryKey: ['ref-version', x.type, x.id],
      queryFn: async () => Number(((await biz.get<Row>(refPath(x)!)) as Row).version ?? 0),
      enabled: !!refPath(x) && x.type !== 'alert',
      staleTime: 60_000,
    })),
  });
  const currentOf = (x: Ref) => currents[allRefs.findIndex((y) => y.type === x.type && y.id === x.id)]?.data;

  const addRef = async (idx: number, v: { type: string; id: string }) => {
    let ver: number | undefined;
    const p = refPath({ type: v.type, id: v.id });
    if (p && v.type !== 'alert') ver = Number((await biz.get<Row>(p)).version);
    change((s) => s.map((x, i) => (i === idx ? { ...x, refs: [...(x.refs ?? []), { type: v.type, id: v.id.trim(), version: ver }] } : x)));
  };

  const deliveries = useQuery({
    queryKey: ['deliveries', id],
    queryFn: () => api.get<Row>('/api/ntf/deliveries', { report_id: id }),
    enabled: status === 'PUBLISHED',
    retry: false,
  });

  // 签发快照的 PDF 或 Word（Word 只供本组织导出；签发早于 Word 功能的报告没有 Word）
  const download = async (ext: 'pdf' | 'docx') => {
    try {
      const blob = await api.blob(`/api/biz/reports/${id}/snapshot.${ext}`);
      const url = URL.createObjectURL(blob);
      const a = document.createElement('a');
      a.href = url;
      a.download = `${id}.${ext}`;
      a.click();
      setTimeout(() => URL.revokeObjectURL(url), 10_000);
    } catch (e) {
      void message.error(errorText(e));
    }
  };

  const refetch = () => void q.refetch();
  if (q.isError) return <Alert type="error" message={errorText(q.error)} />;

  return (
    <>
      <PageHeader
        title={<span dir="auto">{title || id}</span>}
        sub={
          editable && canEdit
            ? saving
              ? t('report.saving')
              : dirty
                ? t('report.unsaved')
                : savedAt
                  ? t('report.savedAt', { time: f.dateTime(savedAt, true) })
                  : null
            : null
        }
        extra={
          r && (
            <>
              <ClassificationTag value={classification} />
              <StatusTag value={status} />
              {editable && (
                <Can perm="biz.report:edit" write>
                  <Button disabled={!dirty} loading={saving} onClick={() => void save()}>
                    {t('common:action.save')}
                  </Button>
                </Can>
              )}
              {editable && (
                <Can perm="biz.report:submit" write>
                  <ActionButton
                    label={t('report.submit')}
                    description={t('report.submitDesc')}
                    button={{ type: 'primary' }}
                    disabledReason={dirty ? t('report.saveFirst') : pendingDrafts(sections) > 0 ? t('report.aiPendingBlocks', { count: pendingDrafts(sections) }) : null}
                    initialValues={{ scope: 'ORG', require_ack: false }}
                    fields={() => <DistributionFields />}
                    onSubmit={(v, key) => biz.post(`/reports/${id}:submit`, distribution(v), key)}
                    onDone={() => {
                      void message.success(t('common:submittedForApproval'));
                      refetch();
                    }}
                  />
                </Can>
              )}
              {status === 'IN_REVIEW' && r.pending_approval != null && (
                <ActionButton
                  label={t('report.withdraw')}
                  reason="optional"
                  onSubmit={(v, key) => biz.post(`/approvals/${String(r.pending_approval)}:withdraw`, { comment: v.reason }, key)}
                  onDone={refetch}
                />
              )}
              {status === 'APPROVED' && (
                <Can perm="biz.report:submit" write>
                  <ActionButton
                    label={t('report.publish')}
                    button={{ type: 'primary' }}
                    description={t('report.publishDesc')}
                    initialValues={{ scope: 'ORG', require_ack: false }}
                    fields={() => <DistributionFields />}
                    onSubmit={(v, key) => biz.post(`/reports/${id}:publish`, distribution(v), key)}
                    onDone={refetch}
                  />
                </Can>
              )}
              {status === 'PUBLISHED' && (
                <>
                  <Can perm="biz.report:export">
                    <Button onClick={() => void download('pdf')}>{t('report.pdf')}</Button>
                    <Button onClick={() => void download('docx')}>{t('report.docx')}</Button>
                  </Can>
                  <Can perm="biz.report:cross-org-submit" write>
                    <ActionButton
                      label={t('report.crossOrg')}
                      description={t('report.crossOrgDesc')}
                      fields={() => (
                        <>
                          <Form.Item name="target_org_id" label={t('report.targetOrg')} rules={[{ required: true }]}>
                            <OrgSelect />
                          </Form.Item>
                          <Form.Item name="expires_at" label={t('report.grantExpires')} extra={t('report.grantExpiresHint')}>
                            {/* 期限最长 90 天（评审 Z30），不填按 90 天 */}
                            <DatePicker showTime disabledDate={(d) => d.valueOf() < Date.now() || d.valueOf() > Date.now() + 90 * 86_400_000} />
                          </Form.Item>
                          <Form.Item name="target_accounts" label={t('report.targetAccounts')}>
                            <Select mode="tags" tokenSeparators={[',', ' ']} />
                          </Form.Item>
                        </>
                      )}
                      onSubmit={(v, key) =>
                        biz.post(
                          `/reports/${id}:cross-org`,
                          {
                            target_org_id: String(v.target_org_id).trim(),
                            expires_at: (v.expires_at as { toISOString(): string } | undefined)?.toISOString(),
                            target_accounts: (v.target_accounts as string[] | undefined)?.length ? v.target_accounts : undefined,
                          },
                          key,
                        )
                      }
                      onDone={() => void message.success(t('common:submittedForApproval'))}
                    />
                  </Can>
                  <Can perm="biz.report:revoke" write>
                    <ActionButton label={t('report.revoke')} button={{ danger: true }} reason="required" description={t('report.revokeDesc')} onSubmit={(v, key) => biz.post(`/reports/${id}:revoke`, { reason: v.reason }, key)} onDone={refetch} />
                  </Can>
                </>
              )}
              {['PUBLISHED', 'REVOKED'].includes(status) && (
                <Can perm="biz.report:submit" write>
                  <ActionButton label={t('report.archive')} onSubmit={(_, key) => biz.post(`/reports/${id}:archive`, {}, key)} onDone={refetch} />
                </Can>
              )}
            </>
          )
        }
      />
      {status === 'REVOKED' && <Alert type="error" showIcon message={t('report.revokedReason', { reason: String(r?.revoked_reason ?? '') })} style={{ marginBlockEnd: 12 }} />}
      {/* 分发范围（评审 Z29）：本组织内只有范围内的人能阅读已签发的报告 */}
      {(status === 'PUBLISHED' || status === 'REVOKED' || status === 'ARCHIVED') && Array.isArray(r?.recipients) && (
        <Alert
          type="info"
          showIcon
          style={{ marginBlockEnd: 12 }}
          message={t('report.publishedRecipients', {
            list: (r.recipients as Row[]).map((x) => (x.kind === 'ORG' ? t('report.toOrg') : x.kind === 'ROLE' ? String(x.role_code) : String(x.account_id))).join('、'),
          })}
          description={t('report.publishedRecipientsHint')}
        />
      )}
      {status === 'PUBLISHED' && <ReceiptBar reportId={id!} />}
      {status === 'PUBLISHED' && deliveries.data && (
        <Card size="small" style={{ marginBlockEnd: 12 }} title={t('report.receipts')}>
          <Space size={32}>
            {/* 接口返回 {counts: {delivered, read, acknowledged, revoked}, deliveries: [...]}（评审 R4-D10） */}
            {Object.entries(((deliveries.data as { counts?: Record<string, unknown> }).counts ?? {}) as Record<string, unknown>)
              .filter(([, v]) => typeof v === 'number')
              .map(([k, v]) => (
                <Statistic key={k} title={t(`common:status.${RECEIPT_STATUS[k] ?? k.toUpperCase()}`, { defaultValue: k })} value={v as number} />
              ))}
          </Space>
        </Card>
      )}
      <AntRow gutter={16}>
        <Col xs={0} lg={5}>
          <Anchor items={sections.map((s, i) => ({ key: s.key, href: `#sec-${i}`, title: s.title || s.key }))} offsetTop={16} />
        </Col>
        <Col xs={24} lg={19}>
          {editable && canEdit && (
            <Card size="small" style={{ marginBlockEnd: 12 }}>
              <Space wrap>
                <Input value={title} onChange={(e) => { setTitle(e.target.value); setDirty(true); }} dir="auto" style={{ width: 420 }} addonBefore={t('common:field.title')} />
                <Select value={classification} onChange={(v) => { setClassification(v); setDirty(true); }} style={{ width: 160 }} options={CLASSIFICATIONS.map((c) => ({ value: c, label: <ClassificationTag value={c} /> }))} />
              </Space>
            </Card>
          )}
          {drafting !== null && sections[drafting] && (
            <DraftModal
              reportId={id!}
              sectionKey={sections[drafting].key}
              sectionTitle={sections[drafting].title || sections[drafting].key}
              open
              onClose={() => setDrafting(null)}
              onApply={(r: DraftResult) => {
                const idx = drafting;
                // 作为“AI 起草·待确认”段落加入，不并入分析员的正文（评审 Z40）
                change((xs) => xs.map((x, j) => {
                  if (j !== idx) return x;
                  const refs = [...(x.refs ?? [])];
                  for (const ref of r.refs) if (!refs.some((y) => y.type === ref.type && y.id === ref.id)) refs.push(ref);
                  const draft: AiDraft = { id: newDraftId(), text: r.text, citations: r.citations, unsupported: r.unsupported, ...(r.turn_id ? { turn_id: r.turn_id } : {}) };
                  return { ...x, refs, ai_drafts: [...(x.ai_drafts ?? []), draft] };
                }));
                setDrafting(null);
              }}
            />
          )}
          {sections.map((s, i) => (
            <Card key={s.key} id={`sec-${i}`} size="small" style={{ marginBlockEnd: 12 }}
              extra={editable && canEdit && canDraft ? (
                <Tooltip title={dirty ? t('report.saveFirst') : t('report.draftHint')}>
                  <Button size="small" icon={<RobotOutlined />} disabled={dirty} onClick={() => setDrafting(i)}>{t('report.draft')}</Button>
                </Tooltip>
              ) : undefined}
              title={editable && canEdit ? <Input variant="borderless" value={s.title} dir="auto" onChange={(e) => change((xs) => xs.map((x, j) => (j === i ? { ...x, title: e.target.value } : x)))} /> : <span dir="auto">{s.title}</span>}>
              {editable && canEdit ? (
                <Input.TextArea autoSize={{ minRows: 4 }} dir="auto" value={s.content ?? ''} onChange={(e) => change((xs) => xs.map((x, j) => (j === i ? { ...x, content: e.target.value } : x)))} />
              ) : (
                <div dir="auto" style={{ whiteSpace: 'pre-wrap' }}>{s.content}</div>
              )}
              {(s.ai_drafts ?? []).map((d, k) => (
                <AiDraftBlock key={d.id} draft={d} editable={editable && canEdit} dirty={dirty}
                  onChange={(nd) => change((xs) => xs.map((x, j) => (j === i ? { ...x, ai_drafts: (x.ai_drafts ?? []).map((y, n) => (n === k ? nd : y)) } : x)))}
                  onRemove={() => change((xs) => xs.map((x, j) => (j === i ? { ...x, ai_drafts: (x.ai_drafts ?? []).filter((_, n) => n !== k) } : x)))} />
              ))}
              <Space wrap style={{ marginBlockStart: 8 }}>
                {(s.refs ?? []).map((x, k) => (
                  <RefTag key={`${x.type}:${x.id}:${k}`} r={x} current={currentOf(x)} onRemove={editable && canEdit ? () => change((xs) => xs.map((y, j) => (j === i ? { ...y, refs: (y.refs ?? []).filter((_, n) => n !== k) } : y))) : undefined} />
                ))}
                {editable && canEdit && (
                  <ActionButton
                    label={t('report.addRef')}
                    write={false}
                    button={{ size: 'small', type: 'dashed', icon: <PlusOutlined /> }}
                    initialValues={{ type: 'assessment' }}
                    fields={() => (
                      <>
                        <Form.Item name="type" label={t('common:field.type')}>
                          <Select options={REF_TYPES.map((x) => ({ value: x, label: t(`common:object.${x}`) }))} />
                        </Form.Item>
                        <Form.Item name="id" label="ID" rules={[{ required: true, whitespace: true }]}>
                          <Input dir="ltr" />
                        </Form.Item>
                      </>
                    )}
                    onSubmit={(v) => addRef(i, { type: String(v.type), id: String(v.id) })}
                  />
                )}
              </Space>
            </Card>
          ))}
          {status === 'PUBLISHED' && (
            <Descriptions size="small" bordered column={2}>
              <Descriptions.Item label={t('report.publishedAt')}><DateTime value={r?.published_at as string} /></Descriptions.Item>
              <Descriptions.Item label={t('report.publishedBy')}><bdi>{String(r?.published_by ?? '')}</bdi></Descriptions.Item>
            </Descriptions>
          )}
        </Col>
      </AntRow>
      <Modal
        open={!!conflict}
        title={t('common:conflict.title')}
        onCancel={() => setConflict(null)}
        width={900}
        footer={[
          <Button
            key="latest"
            type="primary"
            onClick={() => {
              setDirty(false);
              setConflict(null);
              refetch();
            }}
          >
            {t('common:conflict.viewLatest')}
          </Button>,
          <Button key="keep" onClick={() => setConflict(null)}>
            {t('common:conflict.keepEditing')}
          </Button>,
        ]}
      >
        <p>{t('common:conflict.body')}</p>
        <AntRow gutter={12}>
          <Col span={12}>
            <b>{t('common:conflict.mine')}</b>
            <pre dir="auto" style={{ whiteSpace: 'pre-wrap', maxHeight: 360, overflow: 'auto', background: 'var(--basira-code-bg)', padding: 8 }}>
              {sections.map((s) => `## ${s.title}\n${s.content ?? ''}`).join('\n\n')}
            </pre>
          </Col>
          <Col span={12}>
            <b>{t('common:conflict.theirs', { version: String(conflict?.version ?? '') })}</b>
            <pre dir="auto" style={{ whiteSpace: 'pre-wrap', maxHeight: 360, overflow: 'auto', background: 'var(--basira-code-bg)', padding: 8 }}>
              {(((conflict?.body as Row)?.sections as Section[]) ?? []).map((s) => `## ${s.title}\n${s.content ?? ''}`).join('\n\n')}
            </pre>
          </Col>
        </AntRow>
      </Modal>
    </>
  );
}

/** 分发范围（决策 10 方案 A）：提交审批时就确定，随审批一起审；审批通过即按此签发。 */
function DistributionFields() {
  const { t } = useTranslation('wb');
  return (
    <>
      <Alert type="info" showIcon style={{ marginBlockEnd: 12 }} message={t('report.distributionHint')} />
      <Form.Item name="scope" label={t('report.recipients')}>
        <Select
          options={[
            { value: 'ORG', label: t('report.toOrg') },
            { value: 'ROLE', label: t('report.toRoles') },
            { value: 'ACCOUNT', label: t('report.toAccounts') },
          ]}
        />
      </Form.Item>
      <Form.Item noStyle shouldUpdate>
        {({ getFieldValue }) =>
          getFieldValue('scope') !== 'ORG' && (
            <Form.Item name="targets" label={t('report.targets')} rules={[{ required: true }]}>
              <Select mode="tags" tokenSeparators={[',', ' ']} />
            </Form.Item>
          )
        }
      </Form.Item>
      <Form.Item name="require_ack" valuePropName="checked">
        <Checkbox>{t('report.requireAck')}</Checkbox>
      </Form.Item>
    </>
  );
}

function distribution(v: Record<string, unknown>) {
  const scope = String(v.scope ?? 'ORG');
  const targets = (v.targets as string[] | undefined) ?? [];
  const recipients =
    scope === 'ORG' ? [{ kind: 'ORG' }] : targets.map((x) => (scope === 'ROLE' ? { kind: 'ROLE', role_code: x } : { kind: 'ACCOUNT', account_id: x }));
  return { recipients, require_ack: !!v.require_ack };
}
