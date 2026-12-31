import { MinusCircleOutlined, PlusOutlined } from '@ant-design/icons';
import { type Row } from '@basira/api';
import { Can } from '@basira/auth';
import { ActionButton, DateTime, PageHeader, SeverityTag, StatusTag, useErrorMessage } from '@basira/ui';
import { useQuery } from '@tanstack/react-query';
import { Alert, App, Button, Card, Descriptions, Drawer, Form, Input, InputNumber, Select, Space, Table, Tag, Typography } from 'antd';
import { useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { useSearchParams } from 'react-router';
import { biz } from '../biz';
import { AreaPicker } from '../components/AreaPicker';
import { areaToCondition, conditionToArea, watchAreas } from '../components/areaDraw';
import type { Area } from '../components/MapView';
import { BOOL_FIELDS, CHOICES, ConditionError, coveredHours, FIELDS, GRAPH_CHANGES, RULE_TYPES, toCondition, toUi, type Condition, type DryRunResult, type RuleType, type UiCondition } from '../rules';

interface RuleRow {
  id: string;
  version: number;
  type: RuleType;
  name: string;
  status: string;
  definition: Row;
  hit_count: number;
  false_positive_count: number;
  row_version: number;
  updated_at: string;
}

interface FormValues {
  type: RuleType;
  name: string;
  severity: string;
  match: 'all' | 'any';
  conditions: UiCondition[];
  window_minutes?: number;
  threshold?: number;
  suppression_minutes?: number;
  sla_minutes?: number;
  risk_weight?: number;
}

function RuleEditor({ rule, onClose }: { rule: RuleRow | null; onClose: (saved: boolean) => void }) {
  const { t } = useTranslation('wb');
  const err = useErrorMessage();
  const [form] = Form.useForm<FormValues>();
  const [busy, setBusy] = useState(false);
  const [dry, setDry] = useState<DryRunResult | null>(null);
  // 位置条件：在地图上画（打开时的条件序号）、从关注范围中选
  const [drawing, setDrawing] = useState<{ index: number; initial: Area | null } | null>(null);
  const startDrawing = (index: number) => {
    const c = (form.getFieldValue(['conditions', index]) ?? {}) as UiCondition;
    setDrawing({ index, initial: conditionToArea(c.op, c.value, c.radius_km) });
  };
  const watch = useQuery({
    queryKey: ['watchlists'],
    queryFn: () => biz.get<{ id: string; name: string; status?: string; items?: { kind: string; area?: Area }[] }[]>('/watchlists'),
  });
  const named = watchAreas(watch.data ?? []);
  const setArea = (index: number, a: Area) => {
    const c = areaToCondition(a);
    if (!c) return;
    const list = [...((form.getFieldValue('conditions') as UiCondition[]) ?? [])];
    list[index] = { field: 'position', op: c.op, value: c.value, radius_km: c.radius_km };
    form.setFieldsValue({ conditions: list });
  };
  const [dryBusy, setDryBusy] = useState(false);
  const type = Form.useWatch('type', form) ?? rule?.type ?? 'content';

  useEffect(() => {
    if (rule) {
      const d = rule.definition;
      form.setFieldsValue({
        type: rule.type,
        name: rule.name,
        severity: String(d.severity ?? 'medium'),
        match: (d.match as 'all' | 'any') ?? 'all',
        conditions: ((d.conditions as Condition[]) ?? []).map(toUi),
        window_minutes: d.window_minutes as number | undefined,
        threshold: d.threshold as number | undefined,
        suppression_minutes: d.suppression_minutes as number | undefined,
        sla_minutes: d.sla_minutes as number | undefined,
        risk_weight: d.risk_weight as number | undefined,
      });
    } else {
      form.setFieldsValue({ type: 'content', severity: 'medium', match: 'all', conditions: [{ field: 'text', op: 'contains' }] });
    }
  }, [rule, form]);

  const convert = (v: FormValues): Condition[] | null => {
    try {
      return v.conditions.map(toCondition);
    } catch (e) {
      if (e instanceof ConditionError) {
        form.setFields([{ name: 'conditions', errors: [t('rules.badCondition', { detail: e.message })] }]);
        return null;
      }
      throw e;
    }
  };

  /** 试运行（4.2）：用最近 7 天记录的事实计算会产生多少告警，不保存规则。 */
  const dryRun = async () => {
    let v: FormValues;
    try {
      v = await form.validateFields();
    } catch {
      return;
    }
    const conditions = convert(v);
    if (!conditions) return;
    setDryBusy(true);
    setDry(null); // 上一次的结果和提示不留到这一次
    try {
      setDry(await biz.post<DryRunResult>('/alert-rules:dry-run', { ...v, conditions, risk_weight: v.type === 'content' ? v.risk_weight : undefined, days: 7 }));
    } catch (e) {
      err(e);
    } finally {
      setDryBusy(false);
    }
  };

  const save = async (v: FormValues) => {
    const conditions = convert(v);
    if (!conditions) return;
    // 风险权重只用于内容规则：切换成其他类型后表单里可能还留着旧值
    const body = { ...v, conditions, risk_weight: v.type === 'content' ? v.risk_weight : undefined,
      ...(rule && rule.status === 'DRAFT' ? { row_version: rule.row_version } : {}) };
    setBusy(true);
    try {
      if (rule) await biz.put(`/alert-rules/${rule.id}`, body);
      else await biz.post('/alert-rules', body);
      onClose(true);
    } catch (e) {
      err(e);
    } finally {
      setBusy(false);
    }
  };

  const fields = FIELDS[type as RuleType] ?? {};
  return (
    <Form form={form} layout="vertical" onFinish={save}>
      <Space wrap>
        <Form.Item name="type" label={t('common:field.type')} rules={[{ required: true }]}>
          <Select disabled={!!rule} style={{ width: 180 }} options={RULE_TYPES.map((x) => ({ value: x, label: t(`rules.type.${x}`) }))} />
        </Form.Item>
        <Form.Item name="severity" label={t('alerts.severity')} rules={[{ required: true }]}>
          <Select style={{ width: 120 }} options={['low', 'medium', 'high', 'critical'].map((s) => ({ value: s, label: t(`common:severity.${s}`) }))} />
        </Form.Item>
        <Form.Item name="match" label={t('rules.match')}>
          <Select style={{ width: 140 }} options={[{ value: 'all', label: t('rules.matchAll') }, { value: 'any', label: t('rules.matchAny') }]} />
        </Form.Item>
      </Space>
      <Form.Item name="name" label={t('common:field.name')} rules={[{ required: true, whitespace: true }]}>
        <Input maxLength={128} dir="auto" />
      </Form.Item>
      <Form.List name="conditions">
        {(items, { add, remove }, { errors }) => (
          <Card size="small" title={t('rules.conditions')}>
            {(type === 'track_anomaly' || type === 'geofence') && (
              <Alert type="info" showIcon style={{ marginBlockEnd: 12 }} message={t('rules.trackScope')} />
            )}
            {items.map((it) => (
              <Space key={it.key} align="baseline" wrap>
                <Form.Item name={[it.name, 'field']} rules={[{ required: true }]}>
                  <Select style={{ width: 170 }} options={Object.keys(fields).map((f) => ({ value: f, label: t(`rules.field.${f}`) }))} />
                </Form.Item>
                <Form.Item noStyle shouldUpdate>
                  {() => {
                    const f = form.getFieldValue(['conditions', it.name, 'field']) as string;
                    const op = form.getFieldValue(['conditions', it.name, 'op']) as string;
                    return (
                      <>
                        <Form.Item name={[it.name, 'op']} rules={[{ required: true }]}>
                          <Select style={{ width: 150 }} options={(fields[f] ?? []).map((o) => ({ value: o, label: t(`rules.op.${o}`) }))} />
                        </Form.Item>
                        <Form.Item name={[it.name, 'value']}>
                          {BOOL_FIELDS.has(f) ? (
                            <Select style={{ width: 260 }} options={[{ value: 'true', label: t('rules.bool.true') }, { value: 'false', label: t('rules.bool.false') }]} />
                          ) : f === 'change' && op !== 'in' ? (
                            <Select style={{ width: 260 }} options={GRAPH_CHANGES.map((c) => ({ value: c, label: t(`rules.change.${c}`) }))} />
                          ) : CHOICES[f] ? (
                            <Select
                              style={{ width: 260 }}
                              mode={op === 'in' ? 'multiple' : undefined}
                              options={CHOICES[f].map((c) => ({ value: c, label: t(`rules.choice.${f}.${c}`) }))}
                            />
                          ) : (
                            <Input style={{ width: 260 }} dir="ltr" placeholder={t(`rules.placeholder.${op || 'eq'}`, { defaultValue: '' })} />
                          )}
                        </Form.Item>
                        {op === 'within_km' && (
                          <Form.Item name={[it.name, 'radius_km']} rules={[{ required: true }]}>
                            <InputNumber min={0.1} max={5000} addonAfter="km" />
                          </Form.Item>
                        )}
                        {f === 'position' && (
                          <Space.Compact style={{ marginBlockEnd: 24 }}>
                            <Button onClick={() => startDrawing(it.name)}>{t('rules.area.draw')}</Button>
                            <Select
                              style={{ width: 220 }}
                              placeholder={t('rules.area.pick')}
                              value={null}
                              notFoundContent={t('rules.area.noWatchAreas')}
                              options={named.map((n) => ({ value: n.key, label: t('rules.area.watchLabel', { name: n.watchlist, n: n.index }) }))}
                              onChange={(k) => {
                                const n = named.find((x) => x.key === k);
                                if (n) setArea(it.name, n.area);
                              }}
                            />
                          </Space.Compact>
                        )}
                      </>
                    );
                  }}
                </Form.Item>
                <Button type="text" icon={<MinusCircleOutlined />} aria-label={t('common:action.delete')} onClick={() => remove(it.name)} />
              </Space>
            ))}
            <Form.ErrorList errors={errors} />
            <Button type="dashed" icon={<PlusOutlined />} onClick={() => add({ field: Object.keys(fields)[0], op: 'eq' })}>
              {t('rules.addCondition')}
            </Button>
          </Card>
        )}
      </Form.List>
      <AreaPicker
        open={drawing !== null}
        initial={drawing?.initial ?? null}
        onCancel={() => setDrawing(null)}
        onOk={(a) => {
          if (drawing) setArea(drawing.index, a);
          setDrawing(null);
        }}
      />
      <Space wrap style={{ marginBlockStart: 12 }}>
        <Form.Item name="window_minutes" label={t('rules.window')}>
          <InputNumber min={1} />
        </Form.Item>
        <Form.Item name="threshold" label={t('rules.threshold')} tooltip={t('rules.thresholdHelp')}>
          <InputNumber min={1} />
        </Form.Item>
        <Form.Item name="suppression_minutes" label={t('rules.suppression')}>
          <InputNumber min={0} />
        </Form.Item>
        <Form.Item name="sla_minutes" label={t('rules.sla')}>
          <InputNumber min={1} />
        </Form.Item>
        {/* 风险权重（doc/风险分制设计.md）：只用于内容规则；素材满足的规则的权重相加得到 0–100 的风险分 */}
        {type === 'content' && (
          <Form.Item name="risk_weight" label={t('rules.riskWeight')} tooltip={t('rules.riskWeightHelp')}>
            <InputNumber min={0} max={100} precision={0} />
          </Form.Item>
        )}
      </Space>
      <Space>
        <Button type="primary" htmlType="submit" loading={busy}>
          {t('common:action.save')}
        </Button>
        <Can perm="biz.alert-rule:edit">
          <Button onClick={() => void dryRun()} loading={dryBusy}>
            {t('rules.dryRun')}
          </Button>
        </Can>
        <Button onClick={() => onClose(false)}>{t('common:action.cancel')}</Button>
      </Space>
      {dry && (
        <Card size="small" title={t('rules.dryRunResult', { days: dry.days })} style={{ marginBlockStart: 12 }}>
          {dry.sampled && <Alert type="info" showIcon style={{ marginBlockEnd: 8 }} message={t('rules.dryRunSampled', { minutes: dry.sample_minutes ?? 10, global: dry.unarchived_sample_minutes ?? dry.sample_minutes ?? 10 })} />}
          {dry.truncated && <Alert type="warning" showIcon style={{ marginBlockEnd: 8 }} message={t('rules.dryRunTruncated', { count: dry.facts_scanned, hours: coveredHours(dry) })} />}
          <Descriptions size="small" column={2}>
            <Descriptions.Item label={t('rules.dryAlerts')}>{dry.alerts}</Descriptions.Item>
            <Descriptions.Item label={t('rules.dryMerged')}>{dry.merged_hits}</Descriptions.Item>
            <Descriptions.Item label={t('rules.dryMatched')}>{dry.matched}</Descriptions.Item>
            <Descriptions.Item label={t('rules.dryScanned')}>{dry.facts_scanned}</Descriptions.Item>
            <Descriptions.Item label={t('rules.drySubjects')}>{dry.subjects}</Descriptions.Item>
          </Descriptions>
          {dry.per_day.length > 0 && (
            <Table
              size="small"
              rowKey="date"
              pagination={false}
              dataSource={dry.per_day}
              columns={[
                { title: t('rules.dryDate'), dataIndex: 'date' },
                { title: t('rules.dryAlerts'), dataIndex: 'alerts', width: 100 },
              ]}
            />
          )}
          {dry.samples.length > 0 && (
            <div style={{ marginBlockStart: 8 }}>
              <strong>{t('rules.drySamples')}</strong>
              {dry.samples.slice(0, 5).map((s) => (
                <div key={`${s.subject_key}${s.at}`} dir="ltr">
                  {s.subject_key} · <DateTime value={s.at} />
                </div>
              ))}
            </div>
          )}
        </Card>
      )}
    </Form>
  );
}

/** 规则执行失败（评审 Z58）：异常或正则超时（按未命中处理）的记录，可以重试或忽略。没有未处理的失败时不显示。 */
function RuleFailures() {
  const { t } = useTranslation('wb');
  const { message } = App.useApp();
  const q = useQuery({ queryKey: ['rule-failures'], queryFn: () => biz.get<Row[]>('/alert-rules/failures', { status: 'NEW' }) });
  const rows = q.data ?? [];
  if (rows.length === 0) return null;
  return (
    <Card size="small" style={{ marginBlockStart: 16 }} title={t('rules.failures.title', { count: rows.length })}>
      <Alert type="warning" showIcon style={{ marginBlockEnd: 8 }} message={t('rules.failures.hint')} />
      <Table<Row>
        size="small"
        rowKey="id"
        pagination={false}
        dataSource={rows}
        columns={[
          { title: t('rules.failures.rule'), render: (_, r) => <span dir="auto">{String(r.rule_name ?? r.rule_id)}</span> },
          { title: t('rules.failures.kind'), render: (_, r) => <Tag color={r.kind === 'TIMEOUT' ? 'orange' : 'red'}>{t(`rules.failures.kinds.${String(r.kind)}`)}</Tag> },
          { title: t('rules.failures.subject'), dataIndex: 'subject_key' },
          { title: t('rules.failures.attempts'), dataIndex: 'attempts' },
          { title: t('rules.failures.at'), render: (_, r) => <DateTime value={r.created_at as string} /> },
          { title: t('rules.failures.error'), render: (_, r) => <Typography.Text type="secondary" ellipsis style={{ maxWidth: 260 }}>{String(r.error ?? '')}</Typography.Text> },
          {
            title: '',
            render: (_, r) => (
              <Space>
                {r.retryable === true && (
                  <ActionButton
                    label={t('rules.failures.retry')}
                    onSubmit={(_v, key) => biz.post<Row>(`/alert-rules/failures/${String(r.id)}:retry`, {}, key)}
                    onDone={(res) => {
                      void message.info(t(`rules.failures.result.${String((res as Row | undefined)?.result ?? 'NO_MATCH')}`));
                      void q.refetch();
                    }}
                  />
                )}
                <ActionButton
                  label={t('rules.failures.ignore')}
                  onSubmit={(_v, key) => biz.post(`/alert-rules/failures/${String(r.id)}:ignore`, {}, key)}
                  onDone={() => void q.refetch()}
                />
              </Space>
            ),
          },
        ]}
      />
    </Card>
  );
}

/** 告警规则（6.1）：编辑、提交发布（审批）、停用与启用；修改已发布规则生成新版本。试运行见编辑抽屉。 */
export default function AlertRules() {
  const { t } = useTranslation('wb');
  const { message } = App.useApp();
  const [params] = useSearchParams();
  const q = useQuery({ queryKey: ['alert-rules'], queryFn: () => biz.get<RuleRow[]>('/alert-rules') });
  const [editing, setEditing] = useState<RuleRow | null | undefined>(undefined);
  const focus = params.get('id');
  const rows = (q.data ?? []).filter((r) => !focus || r.id === focus);

  return (
    <>
      <PageHeader
        title={t('rules.title')}
        sub={t('rules.hint')}
        extra={
          <Can perm="biz.alert-rule:edit" write>
            <Button type="primary" icon={<PlusOutlined />} onClick={() => setEditing(null)}>
              {t('rules.new')}
            </Button>
          </Can>
        }
      />
      <Table<RuleRow>
        rowKey={(r) => `${r.id}:${r.version}`}
        loading={q.isLoading}
        dataSource={rows}
        columns={[
          { title: t('common:field.name'), render: (_, r) => <span dir="auto">{r.name}</span> },
          { title: t('common:field.type'), width: 130, render: (_, r) => t(`rules.type.${r.type}`) },
          { title: t('alerts.severity'), width: 90, render: (_, r) => <SeverityTag value={String(r.definition.severity ?? '')} /> },
          { title: t('rules.riskWeight'), width: 90, render: (_, r) => (r.definition.risk_weight ? String(r.definition.risk_weight) : '—') },
          { title: t('common:field.version'), dataIndex: 'version', width: 70 },
          { title: t('common:field.status'), width: 140, render: (_, r) => <StatusTag value={r.status} /> },
          { title: t('rules.hits'), width: 110, render: (_, r) => `${r.hit_count} / ${r.false_positive_count}` },
          { title: t('common:field.updatedAt'), width: 170, render: (_, r) => <DateTime value={r.updated_at} /> },
          {
            title: '',
            render: (_, r) => (
              <Space wrap>
                <Can perm="biz.alert-rule:edit" write>
                  <Button size="small" disabled={r.status === 'PENDING_APPROVAL'} onClick={() => setEditing(r)}>
                    {r.status === 'DRAFT' ? t('common:action.edit') : t('rules.newVersion')}
                  </Button>
                </Can>
                {r.status === 'DRAFT' && (
                  <Can perm="biz.alert-rule:submit" write>
                    <ActionButton
                      label={t('rules.submit')}
                      description={t('rules.submitDesc')}
                      button={{ size: 'small', type: 'primary' }}
                      onSubmit={(_, key) => biz.post(`/alert-rules/${r.id}:submit`, {}, key)}
                      onDone={() => {
                        void message.success(t('common:submittedForApproval'));
                        void q.refetch();
                      }}
                    />
                  </Can>
                )}
                {r.status === 'PUBLISHED' && (
                  <Can perm="biz.alert-rule:edit" write>
                    <ActionButton label={t('rules.disable')} button={{ size: 'small', danger: true }} onSubmit={(_, key) => biz.post(`/alert-rules/${r.id}:disable`, {}, key)} onDone={() => void q.refetch()} />
                  </Can>
                )}
                {r.status === 'DISABLED' && (
                  <Can perm="biz.alert-rule:edit" write>
                    <ActionButton label={t('rules.enable')} button={{ size: 'small' }} direct onSubmit={(_, key) => biz.post(`/alert-rules/${r.id}:enable`, {}, key)} onDone={() => void q.refetch()} />
                  </Can>
                )}
              </Space>
            ),
          },
        ]}
      />
      <Can perm="biz.alert-rule:edit">
        <RuleFailures />
      </Can>
      <Drawer open={editing !== undefined} width={820} title={editing ? editing.name : t('rules.new')} onClose={() => setEditing(undefined)} destroyOnHidden>
        {editing !== undefined && (
          <RuleEditor
            rule={editing}
            onClose={(saved) => {
              setEditing(undefined);
              if (saved) void q.refetch();
            }}
          />
        )}
      </Drawer>
    </>
  );
}
