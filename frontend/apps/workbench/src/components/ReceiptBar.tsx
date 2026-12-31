import { api, type Row } from '@basira/api';
import { DateTime, errorText } from '@basira/ui';
import { useQuery } from '@tanstack/react-query';
import { Alert, App, Button } from 'antd';
import { useEffect, useRef } from 'react';
import { useTranslation } from 'react-i18next';

/**
 * 接收人的回执（第 2 批实测第 19 项，评审 Z29）：打开已签发的报告即记为已读；要求回执时显示“确认已阅”。
 * 没有交付给本人（作者、未在接收范围内）时不显示。
 */
export function ReceiptBar({ reportId }: { reportId: string }) {
  const { t } = useTranslation('wb');
  const { message } = App.useApp();
  const q = useQuery({
    queryKey: ['my-delivery', reportId],
    queryFn: () => api.get<Row | null>('/api/ntf/deliveries/mine', { report_id: reportId }),
    retry: false,
  });
  const d = q.data;
  const marked = useRef(false);
  useEffect(() => {
    if (d && d.status === 'DELIVERED' && !marked.current) {
      marked.current = true;
      void api.post(`/api/ntf/deliveries/${String(d.id)}/read`, {}).then(() => q.refetch()).catch(() => undefined);
    }
  }, [d]); // eslint-disable-line react-hooks/exhaustive-deps
  if (!d || !d.require_ack) return null;
  if (d.acked_at) {
    return <Alert type="success" showIcon style={{ marginBlockEnd: 12 }} message={<>{t('report.receiptDone')} <DateTime value={String(d.acked_at)} /></>} />;
  }
  return (
    <Alert type="warning" showIcon style={{ marginBlockEnd: 12 }} message={t('report.receiptRequired')}
      action={
        <Button type="primary" size="small" onClick={async () => {
          try {
            await api.post(`/api/ntf/deliveries/${String(d.id)}/ack`, {});
            void q.refetch();
          } catch (e) {
            void message.error(errorText(e));
          }
        }}>{t('report.receiptAck')}</Button>
      } />
  );
}
