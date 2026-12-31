import type { Row } from '@basira/api';
import { usePerm } from '@basira/auth';
import { useTranslation } from 'react-i18next';
import { call } from '../../api';
import { ConfigTable } from '../../components/ConfigTable';

/** 能力设置（6.4）：公开数据是否允许交给外部提供方处理（安全管理员 me.external:allow）。 */
export default function Capabilities() {
  const { t } = useTranslation('admin');
  const allow = usePerm('me.external:allow');
  return (
    <ConfigTable
      title={t('capabilities.title')}
      sub={t('capabilities.sub')}
      queryKey={['me-capabilities']}
      rowKey="capability"
      load={() => call.get<Row[]>('model', '/admin/capabilities')}
      columns={['capability', 'external_public_allowed', 'updated_by', 'updated_at']}
      actions={
        allow
          ? [
              {
                label: t('capabilities.toggle'),
                reason: 'required',
                description: (r) => t(r.external_public_allowed ? 'capabilities.offImpact' : 'capabilities.onImpact', { cap: String(r.capability) }),
                run: (r, _v, key) => call.put('model', `/admin/capabilities/${r.capability}`, { external_public_allowed: !r.external_public_allowed }, key),
              },
            ]
          : []
      }
    />
  );
}
