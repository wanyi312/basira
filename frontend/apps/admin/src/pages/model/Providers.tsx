import { CLASSIFICATIONS, type Row } from '@basira/api';
import { ClassificationTag } from '@basira/ui';
import { useQuery } from '@tanstack/react-query';
import { Col, Collapse, Divider, Form, Input, InputNumber, Radio, Row as Grid, Select } from 'antd';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';
import { call } from '../../api';
import { ConfigTable, type Values } from '../../components/ConfigTable';

/** 可配置提供方的能力（与后端 Capabilities.CONFIGURABLE 一致）。 */
const CAPABILITIES = ['translate', 'summarize', 'extract.entity', 'extract.relation', 'embed', 'asr', 'diarize',
  'voiceprint.extract', 'ocr', 'copilot', 'draft', 'factcheck', 'brief'];

/**
 * 后端允许修改的字段（能力、类型不能改；凭据只通过 credential_ref 引用“凭据”页录入的 Key，界面上不出现密钥）。
 * usage：ALL / PIPELINE（只用于批量处理）/ INTERACTIVE（只用于页面调用）；rpm_limit、tpm_limit：每分钟请求数、令牌数上限，空表示不限。
 */
const EDITABLE = ['name', 'network', 'max_classification', 'endpoint', 'credential_ref', 'model_name', 'model_version', 'model_family',
  'priority', 'weight', 'rollout_percent', 'timeout_base_ms', 'rtf', 'concurrency', 'usage', 'rpm_limit', 'tpm_limit', 'status', 'extra_params',
  'query_template', 'document_template'];

/** 附加请求参数中不允许的键（与后端 Provider.RESERVED_PARAMS 一致）。 */
const RESERVED = ['model', 'messages', 'input', 'stream', 'stream_options', 'n', 'file', 'user'];

/** 附加请求参数：表单中是 JSON 文本，提交时转成对象；空白表示没有。 */
function parseExtra(v: unknown): Record<string, unknown> | null {
  if (v == null || (typeof v === 'string' && v.trim() === '')) return null;
  const o: unknown = typeof v === 'string' ? JSON.parse(v) : v;
  if (!o || typeof o !== 'object' || Array.isArray(o)) throw new Error('not an object');
  return o as Record<string, unknown>;
}

const DEFAULTS = {
  capability: 'translate',
  network: 'EXTERNAL',
  max_classification: 'INTERNAL',
  endpoint: 'https://',
  model_version: 'latest',
  priority: 100,
  weight: 100,
  rollout_percent: 100,
  timeout_base_ms: 60000,
  concurrency: 4,
  usage: 'ALL',
  status: 'CANARY',
};

const NAME = /^[A-Za-z0-9][A-Za-z0-9 ._:/-]{0,63}$/;
const FAMILY = /^[a-z0-9_-]{1,32}$/;
const HIGHEST = CLASSIFICATIONS[CLASSIFICATIONS.length - 1];

/** 地址、模型名等在阿拉伯语界面也按从左到右显示。 */
const LTR = { direction: 'ltr' as const };

const capKey = (c: string) => c.replace('.', '_');

/** 表单值 → 请求体：未填的可选项传 null（后端据此清空，例如去掉每分钟上限）。 */
function body(v: Values, keys: string[]) {
  return Object.fromEntries(keys.map((k) => {
    const x = v[k];
    if (k === 'extra_params') return [k, parseExtra(x)];
    return [k, x === undefined || (typeof x === 'string' && x.trim() === '') ? null : typeof x === 'string' ? x.trim() : x];
  }));
}

/** 新建和修改共用的表单；修改时能力不可改，工作节点类型（WORKER）没有地址和凭据。 */
function ProviderFields({ editing, worker }: { editing?: boolean; worker?: boolean }) {
  const { t } = useTranslation(['admin', 'common']);
  const network = Form.useWatch('network');
  const capability = Form.useWatch('capability');
  const creds = useQuery({
    queryKey: ['me-credentials'],
    queryFn: () => call.get<Row[]>('model', '/admin/credentials'),
  });
  const credOptions = (creds.data ?? []).map((c) => ({
    value: String(c.name),
    label: c.fingerprint ? `${String(c.name)}  (${String(c.fingerprint)})` : String(c.name),
  }));
  const half = { xs: 24, sm: 12 };
  const num = (name: string, min: number, max: number, extra?: string) => (
    <Col {...half}>
      <Form.Item name={name} label={t(`providers.f.${name}`)} extra={extra}>
        <InputNumber min={min} max={max} precision={0} style={{ width: '100%' }} placeholder={t('providers.f.unlimited')} />
      </Form.Item>
    </Col>
  );
  return (
    <>
      <Divider orientation="left" plain style={{ marginBlockStart: 0 }}>{t('providers.f.basic')}</Divider>
      <Grid gutter={16}>
        <Col {...half}>
          <Form.Item name="capability" label={t('providers.f.capability')} extra={editing ? undefined : t('providers.f.capabilityHint')}
            rules={[{ required: true }]}>
            <Select disabled={editing}
              options={CAPABILITIES.map((c) => ({ value: c, label: `${t(`providers.cap.${capKey(c)}`)}  ${c}` }))} />
          </Form.Item>
        </Col>
        <Col {...half}>
          <Form.Item name="name" label={t('providers.f.name')} extra={t('providers.f.nameHint')}
            rules={[{ required: true }, { pattern: NAME, message: t('providers.f.nameHint') }]}>
            <Input autoComplete="off" />
          </Form.Item>
        </Col>
        <Col {...half}>
          <Form.Item name="network" label={t('providers.f.network')} rules={[{ required: true }]}
            extra={network === 'EXTERNAL' ? t('providers.f.externalHint') : t('providers.f.internalHint')}>
            <Radio.Group disabled={worker} optionType="button"
              options={[{ value: 'EXTERNAL', label: t('providers.f.EXTERNAL') }, { value: 'INTERNAL', label: t('providers.f.INTERNAL') }]} />
          </Form.Item>
        </Col>
        <Col {...half}>
          <Form.Item name="max_classification" label={t('providers.f.max_classification')} dependencies={['network']}
            extra={t('providers.f.classificationHint')}
            rules={[
              { required: true },
              ({ getFieldValue }) => ({
                validator: (_, v) => (getFieldValue('network') === 'EXTERNAL' && v === HIGHEST
                  ? Promise.reject(new Error(t('providers.f.externalHighest'))) : Promise.resolve()),
              }),
            ]}>
            <Select options={CLASSIFICATIONS.map((c) => ({
              value: c,
              label: t(`common:classification.${c}`, { defaultValue: c }),
              disabled: network === 'EXTERNAL' && c === HIGHEST,
            }))} />
          </Form.Item>
        </Col>
      </Grid>

      <Divider orientation="left" plain>{t('providers.f.connection')}</Divider>
      {!worker && (
        <Form.Item name="endpoint" label={t('providers.f.endpoint')} extra={t('providers.f.endpointHint')}
          rules={[{ required: true }, { type: 'url', message: t('providers.f.endpointInvalid') },
            { pattern: /^https?:\/\/[^?#@\s]+$/, message: t('providers.f.endpointInvalid') }]}>
          <Input autoComplete="off" dir="ltr" style={LTR} placeholder="https://api.example.com/v1" />
        </Form.Item>
      )}
      <Grid gutter={16}>
        <Col {...half}>
          <Form.Item name="model_name" label={t('providers.f.model_name')} extra={t('providers.f.modelHint')}
            rules={[{ required: true, whitespace: true }, { max: 64 }]}>
            <Input autoComplete="off" dir="ltr" style={LTR} />
          </Form.Item>
        </Col>
        <Col {...half}>
          <Form.Item name="model_version" label={t('providers.f.model_version')} extra={t('providers.f.versionHint')}
            rules={[{ required: true, whitespace: true }, { max: 32 }]}>
            <Input autoComplete="off" dir="ltr" style={LTR} />
          </Form.Item>
        </Col>
      </Grid>
      {!worker && (
        <Form.Item name="credential_ref" label={t('providers.f.credential_ref')}
          extra={<>{t('providers.f.credentialHint')} <Link to="/model/credentials">{t('menu.credentials')}</Link></>}>
          <Select allowClear showSearch loading={creds.isLoading} options={credOptions}
            placeholder={t('providers.f.noCredential')} />
        </Form.Item>
      )}
      {!worker && (
        <Form.Item name="extra_params" label={t('providers.f.extra_params')} extra={t('providers.f.extraHint')}
          rules={[{
            validator: (_, v) => {
              let o: Record<string, unknown> | null;
              try {
                o = parseExtra(v);
              } catch {
                return Promise.reject(new Error(t('providers.f.extraInvalid')));
              }
              const bad = Object.keys(o ?? {}).filter((k) => RESERVED.includes(k));
              return bad.length ? Promise.reject(new Error(t('providers.f.extraReserved', { keys: bad.join(', ') }))) : Promise.resolve();
            },
          }]}>
          <Input.TextArea rows={3} spellCheck={false} dir="ltr" style={{ ...LTR, fontFamily: 'var(--ant-font-family-code, monospace)' }}
            placeholder='{"thinking": {"type": "disabled"}}' />
        </Form.Item>
      )}

      {capability === 'embed' && !worker && (
        <>
          <Form.Item name="query_template" label={t('providers.f.query_template')} extra={t('providers.f.queryTemplateHint')}
            rules={[{ pattern: /\{text\}/, message: t('providers.f.templateInvalid') }, { max: 2000 }]}>
            <Input.TextArea rows={2} spellCheck={false} dir="ltr" style={LTR}
              placeholder={'Instruct: Given a question, retrieve news passages that answer it\nQuery: {text}'} />
          </Form.Item>
          <Form.Item name="document_template" label={t('providers.f.document_template')} extra={t('providers.f.documentTemplateHint')}
            rules={[{ pattern: /\{text\}/, message: t('providers.f.templateInvalid') }, { max: 2000 }]}>
            <Input.TextArea rows={1} spellCheck={false} dir="ltr" style={LTR} placeholder="{text}" />
          </Form.Item>
        </>
      )}

      <Divider orientation="left" plain>{t('providers.f.capacity')}</Divider>
      <Grid gutter={16}>
        <Col {...half}>
          <Form.Item name="concurrency" label={t('providers.f.concurrency')} extra={t('providers.f.concurrencyHint')}
            rules={[{ required: true }]}>
            <InputNumber min={1} max={10000} precision={0} style={{ width: '100%' }} />
          </Form.Item>
        </Col>
        <Col {...half}>
          <Form.Item name="usage" label={t('providers.f.usage')} rules={[{ required: true }]}>
            <Select options={['ALL', 'PIPELINE', 'INTERACTIVE'].map((u) => ({ value: u, label: t(`capacity.usage.${u}`) }))} />
          </Form.Item>
        </Col>
        {num('rpm_limit', 1, 1_000_000_000, t('providers.f.limitHint'))}
        {num('tpm_limit', 1, 1_000_000_000_000, t('providers.f.limitHint'))}
      </Grid>

      <Divider orientation="left" plain>{t('providers.f.rollout')}</Divider>
      <Grid gutter={16}>
        <Col {...half}>
          <Form.Item name="status" label={t('providers.f.status')} rules={[{ required: true }]}>
            <Select options={['CANARY', 'ACTIVE', 'DISABLED'].map((s) => ({ value: s, label: t(`common:status.${s}`, { defaultValue: s }) }))} />
          </Form.Item>
        </Col>
        <Col {...half}>
          <Form.Item name="rollout_percent" label={t('providers.f.rollout_percent')} extra={t('providers.f.rolloutHint')}
            rules={[{ required: true }]}>
            <InputNumber min={0} max={100} precision={0} addonAfter="%" style={{ width: '100%' }} />
          </Form.Item>
        </Col>
      </Grid>

      <Collapse ghost size="small" items={[{
        key: 'more',
        label: t('providers.f.more'),
        forceRender: true,
        children: (
          <Grid gutter={16}>
            <Col {...half}>
              <Form.Item name="priority" label={t('providers.f.priority')} extra={t('providers.f.priorityHint')} rules={[{ required: true }]}>
                <InputNumber min={0} max={10000} precision={0} style={{ width: '100%' }} />
              </Form.Item>
            </Col>
            <Col {...half}>
              <Form.Item name="weight" label={t('providers.f.weight')} extra={t('providers.f.weightHint')} rules={[{ required: true }]}>
                <InputNumber min={1} max={10000} precision={0} style={{ width: '100%' }} />
              </Form.Item>
            </Col>
            <Col {...half}>
              <Form.Item name="timeout_base_ms" label={t('providers.f.timeout_base_ms')} rules={[{ required: true }]}>
                <InputNumber min={1000} max={3600000} precision={0} step={1000} addonAfter="ms" style={{ width: '100%' }} />
              </Form.Item>
            </Col>
            <Col {...half}>
              <Form.Item name="model_family" label={t('providers.f.model_family')} extra={t('providers.f.familyHint')}
                rules={[{ pattern: FAMILY, message: t('providers.f.familyHint') }]}>
                <Input autoComplete="off" dir="ltr" style={LTR} />
              </Form.Item>
            </Col>
            <Col {...half}>
              <Form.Item name="rtf" label={t('providers.f.rtf')} extra={t('providers.f.rtfHint')}>
                <InputNumber min={0.01} max={100} step={0.1} style={{ width: '100%' }} />
              </Form.Item>
            </Col>
          </Grid>
        ),
      }]} />
    </>
  );
}

/** 模型提供方（6.4）：是否内网、最高密级、灰度比例、熔断状态；修改带版本号。 */
export default function Providers() {
  const { t } = useTranslation('admin');
  return (
    <ConfigTable
      title={t('providers.title')}
      sub={t('providers.sub')}
      queryKey={['me-providers']}
      load={() => call.get<Row[]>('model', '/admin/providers')}
      columns={[
        { key: 'capability', render: (v) => t(`providers.cap.${capKey(String(v))}`, { defaultValue: String(v) }) },
        'name',
        { key: 'network', render: (v) => t(`providers.f.${String(v)}`, { defaultValue: String(v) }) },
        { key: 'max_classification', render: (v) => (v ? <ClassificationTag value={String(v)} /> : '—') }, 'model_name', 'model_version', 'priority', 'weight', 'rollout_percent',
        { key: 'usage', render: (v) => t(`capacity.usage.${String(v)}`, { defaultValue: String(v) }) }, 'concurrency', 'rpm_limit', 'credential_ref', 'status', 'breaker']}
      create={{
        label: t('providers.add'),
        width: 760,
        initialValues: DEFAULTS,
        fields: <ProviderFields />,
        run: (v, key) => call.post('model', '/admin/providers', body(v, ['capability', ...EDITABLE]), key),
      }}
      actions={[
        {
          label: t('edit'),
          reason: 'optional',
          width: 760,
          show: (r) => r.kind !== 'BUILTIN',
          initialValues: (r) => Object.fromEntries(['capability', ...EDITABLE].map((k) => [k,
            k === 'extra_params' ? (r[k] ? JSON.stringify(r[k], null, 2) : undefined) : r[k] ?? undefined])),
          fields: (r) => <ProviderFields editing worker={r.kind === 'WORKER'} />,
          run: (r, v, key) => call.put('model', `/admin/providers/${r.id}`,
            { ...body(v, EDITABLE.filter((k) => r.kind !== 'WORKER' || !['endpoint', 'credential_ref', 'extra_params', 'query_template', 'document_template'].includes(k))), expected_version: r.version }, key),
        },
        {
          label: t('providers.reextract'),
          reason: 'required',
          show: (r) => r.capability === 'voiceprint.extract' && r.status === 'ACTIVE',
          description: () => t('providers.reextractImpact'),
          run: (_r, _v) => call.post('model', '/admin/voiceprints:reextract?limit=200'),
        },
        {
          label: t('providers.disable'),
          danger: true,
          reason: 'required',
          show: (r) => r.kind !== 'BUILTIN' && r.status !== 'DISABLED',
          description: (r) => t('providers.disableImpact', { name: String(r.name) }),
          run: (r, _v, key) => call.put('model', `/admin/providers/${r.id}`, { status: 'DISABLED', expected_version: r.version }, key),
        },
      ]}
    />
  );
}
