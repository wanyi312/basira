import { ActionButton, errorText, PageHeader } from '@basira/ui';
import { useQuery } from '@tanstack/react-query';
import { Alert, Descriptions, Tag } from 'antd';
import { useTranslation } from 'react-i18next';
import { call } from '../../api';

interface Settings {
  workbench_watermark: boolean;
}

/** 组织设置（组织管理员）：目前只有工作台水印（待确认问题第 31 项）。成员下次登录或刷新页面后生效。 */
export default function OrgSettings() {
  const { t } = useTranslation('admin');
  const q = useQuery({ queryKey: ['iam-org-settings'], queryFn: () => call.get<Settings>('iam', '/org/settings') });
  const on = !!q.data?.workbench_watermark;
  return (
    <>
      <PageHeader title={t('orgSettings.title')} sub={t('orgSettings.sub')} />
      {q.error ? <Alert type="error" showIcon message={errorText(q.error)} /> : null}
      <Descriptions bordered column={1} style={{ maxWidth: 720 }}>
        <Descriptions.Item label={t('orgSettings.watermark')}>
          <Tag color={on ? 'green' : 'default'}>{on ? t('orgSettings.on') : t('orgSettings.off')}</Tag>
          <ActionButton
            label={on ? t('orgSettings.turnOff') : t('orgSettings.turnOn')}
            description={t('orgSettings.watermarkHint')}
            reason="none"
            button={{ size: 'small' }}
            onSubmit={(_v, key) => call.put('iam', '/org/settings', { workbench_watermark: !on }, key)}
            onDone={() => void q.refetch()}
          />
        </Descriptions.Item>
      </Descriptions>
    </>
  );
}
