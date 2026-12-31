import { App, Typography } from 'antd';
import { useCallback } from 'react';
import { useTranslation } from 'react-i18next';

/** 一次性显示服务客户端密钥：只在创建、轮换后出现一次。 */
export function useShowSecret() {
  const { modal } = App.useApp();
  const { t } = useTranslation('admin');
  return useCallback(
    (r: unknown) => {
      const s = r as { client_id?: string; client_secret?: string; previous_valid_until?: string } | null;
      if (!s?.client_secret) return;
      modal.info({
        title: t('serviceClients.secretTitle'),
        width: 560,
        content: (
          <>
            <Typography.Paragraph>{t('serviceClients.secretBody')}</Typography.Paragraph>
            <Typography.Paragraph dir="ltr">client_id: <Typography.Text code>{s.client_id}</Typography.Text></Typography.Paragraph>
            <Typography.Text code copyable dir="ltr" style={{ fontSize: 14, wordBreak: 'break-all' }}>
              {s.client_secret}
            </Typography.Text>
            {s.previous_valid_until && (
              <Typography.Paragraph type="secondary" style={{ marginTop: 12 }}>
                {t('serviceClients.graceUntil', { at: s.previous_valid_until })}
              </Typography.Paragraph>
            )}
          </>
        ),
      });
    },
    [modal, t],
  );
}
