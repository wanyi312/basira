import type { Row } from '@basira/api';
import { useTranslation } from 'react-i18next';
import { call } from '../../api';
import { ConfigTable } from '../../components/ConfigTable';

/** 提示词版本（6.4）：新建为草稿；发布后成为该能力（及模型家族）的当前版本；旧版本可退役。 */
export default function Prompts() {
  const { t } = useTranslation('admin');
  return (
    <ConfigTable
      title={t('prompts.title')}
      queryKey={['me-prompts']}
      load={() => call.get<Row[]>('model', '/admin/prompts')}
      columns={['capability', 'model_family', 'version', 'status', 'created_by', 'created_at']}
      create={{
        template: { capability: 'extract.entity', model_family: null, system_text: '', user_template: '' },
        run: (v, key) => call.post('model', '/admin/prompts', v.body, key),
      }}
      actions={[
        { label: t('publish'), reason: 'optional', show: (r) => r.status === 'DRAFT', run: (r, _v, key) => call.post('model', `/admin/prompts/${r.id}/publish`, {}, key) },
        { label: t('retire'), danger: true, reason: 'required', show: (r) => r.status === 'PUBLISHED', run: (r, _v, key) => call.post('model', `/admin/prompts/${r.id}/retire`, {}, key) },
      ]}
    />
  );
}
