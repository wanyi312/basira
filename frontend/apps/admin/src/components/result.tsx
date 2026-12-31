import { App, Typography } from 'antd';
import { useCallback } from 'react';
import { useTranslation } from 'react-i18next';

/** 一次性显示初始密码：只在此处出现一次，关闭后无法再查看。 */
export function useShowPassword() {
  const { modal } = App.useApp();
  const { t } = useTranslation('admin');
  return useCallback(
    (r: unknown) => {
      const pw = (r as { initial_password?: string } | null)?.initial_password;
      if (!pw) return;
      modal.info({
        title: t('password.title'),
        content: (
          <>
            <Typography.Paragraph>{t('password.body')}</Typography.Paragraph>
            <Typography.Text code copyable dir="ltr" style={{ fontSize: 16 }}>
              {pw}
            </Typography.Text>
          </>
        ),
      });
    },
    [modal, t],
  );
}
