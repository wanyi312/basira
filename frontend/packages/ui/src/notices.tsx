import { Alert, Button, Space } from 'antd';
import { useTranslation } from 'react-i18next';

/** 部分结果（2.1）：显示已有部分，缺失部分提示并提供重试。 */
export function PartialNotice({ missing, onRetry }: { missing?: string[]; onRetry?: () => void }) {
  const { t } = useTranslation();
  if (!missing || missing.length === 0) return null;
  return (
    <Alert
      type="warning"
      showIcon
      message={t('partial.title')}
      description={
        <Space wrap>
          {missing.map((m) => t(`partial.part.${m}`, { defaultValue: m })).join('、')}
          {onRetry && (
            <Button size="small" onClick={onRetry}>
              {t('action.retry')}
            </Button>
          )}
        </Space>
      }
    />
  );
}

export function TruncatedNotice({ truncated }: { truncated?: boolean }) {
  const { t } = useTranslation();
  if (!truncated) return null;
  return <Alert type="info" showIcon message={t('truncated')} />;
}
