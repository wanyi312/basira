import type { Row } from '@basira/api';
import { usePerm } from '@basira/auth';
import { ActionButton } from '@basira/ui';
import { App, Form, Input, Select } from 'antd';
import { useTranslation } from 'react-i18next';
import { call } from '../../api';
import { ConfigTable } from '../../components/ConfigTable';

const TEMPLATE = {
  code: '',
  org_id: null,
  applies_to: ['DOCUMENT'],
  definition: {
    steps: [
      { id: 'load', capability: 'text.load' },
      { id: 'lang', capability: 'lang.detect', depends_on: ['load'] },
      { id: 'translate', capability: 'translate', depends_on: ['lang'], optional: true },
      { id: 'entities', capability: 'extract.entity', depends_on: ['lang'] },
    ],
  },
};

/**
 * 重新处理公共新闻：公共信源采集的新闻入库时自动处理一次，处理逻辑改进后（例如配图文字、翻译）由平台管理员按入库时间或素材号重跑。
 * 每项在公共组织下建作业（优先级 P3），已在处理中的跳过。
 */
function ReprocessPublic() {
  const { t } = useTranslation('admin');
  const { message } = App.useApp();
  return (
    <ActionButton
      label={t('pipelines.reprocessPublic')}
      description={t('pipelines.reprocessPublicHint')}
      reason="optional"
      width={560}
      initialValues={{ days: 3 }}
      fields={() => (
        <>
          <Form.Item name="days" label={t('pipelines.reprocessSince')}>
            <Select options={[1, 3, 7, 30].map((d) => ({ value: d, label: t(`pipelines.range.${d}`) }))} />
          </Form.Item>
          <Form.Item name="ids" label={t('pipelines.reprocessIds')} extra={t('pipelines.reprocessIdsHint')}>
            <Input.TextArea rows={3} dir="ltr" placeholder="AST-…" />
          </Form.Item>
        </>
      )}
      onSubmit={(v, key) => {
        const ids = String(v.ids ?? '').split(/[\s,，]+/).map((x) => x.trim()).filter(Boolean);
        const body = ids.length
          ? { asset_ids: ids }
          : { source_type: 'news', since: new Date(Date.now() - Number(v.days ?? 3) * 86_400_000).toISOString(), limit: 500 };
        return call.post<{ jobs: string[]; skipped: unknown[] }>('model', '/admin/public-assets:reprocess', body, key);
      }}
      onDone={(r) => {
        const res = r as { jobs: string[]; skipped: unknown[] };
        void message.success(t('pipelines.reprocessDone', { jobs: res.jobs.length, skipped: res.skipped.length }));
      }}
    />
  );
}

/** 处理流水线（6.4）：步骤为有向无环图（后端校验）；按信源类型和组织匹配已发布的最新版本。 */
export default function Pipelines() {
  const { t } = useTranslation('admin');
  const manage = usePerm('me.config:manage');
  return (
    <ConfigTable
      title={t('pipelines.title')}
      extra={manage ? <ReprocessPublic /> : undefined}
      queryKey={['me-pipelines']}
      load={() => call.get<Row[]>('model', '/admin/pipelines')}
      columns={['code', 'version', 'org_id', 'applies_to', { key: 'definition', render: (v) => ((v as { steps?: { id: string }[] })?.steps ?? []).map((s) => s.id).join(' → ') }, 'status']}
      create={{ template: TEMPLATE, run: (v, key) => call.post('model', '/admin/pipelines', v.body, key) }}
      actions={[
        { label: t('publish'), reason: 'optional', show: (r) => r.status === 'DRAFT', run: (r, _v, key) => call.post('model', `/admin/pipelines/${r.id}/publish`, {}, key) },
        { label: t('retire'), danger: true, reason: 'required', show: (r) => r.status === 'PUBLISHED', run: (r, _v, key) => call.post('model', `/admin/pipelines/${r.id}/retire`, {}, key) },
        { label: t('pipelines.copy'), json: (r) => ({ code: r.code, org_id: r.org_id, applies_to: r.applies_to, definition: r.definition }), run: (_r, v, key) => call.post('model', '/admin/pipelines', v.body, key) },
      ]}
    />
  );
}
