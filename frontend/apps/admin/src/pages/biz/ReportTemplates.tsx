import type { Row } from '@basira/api';
import { useTranslation } from 'react-i18next';
import { call, itemsOf } from '../../api';
import { ConfigTable } from '../../components/ConfigTable';

const TEMPLATE = {
  name: '',
  sections: [
    { key: 'summary', title: '', content: '' },
    { key: 'findings', title: '', content: '' },
  ],
};

/** 报告模板（6.4 组织管理员）：章节结构，新建报告时按模板生成章节。 */
export default function ReportTemplates() {
  const { t } = useTranslation('admin');
  return (
    <ConfigTable
      title={t('reportTemplates.title')}
      queryKey={['report-templates']}
      load={async () => itemsOf<Row>(await call.get('biz', '/report-templates'))}
      columns={['id', 'name', { key: 'sections', render: (v) => (Array.isArray(v) ? v.length : '—') }, 'platform_default', 'version', 'updated_at']}
      create={{ template: TEMPLATE, run: (v, key) => call.post('biz', '/report-templates', v.body, key) }}
      actions={[
        {
          label: t('edit'),
          show: (r) => !r.platform_default,
          json: (r) => ({ name: r.name, sections: r.sections }),
          run: (r, v, key) => call.put('biz', `/report-templates/${r.id}`, v.body, key),
        },
      ]}
    />
  );
}
