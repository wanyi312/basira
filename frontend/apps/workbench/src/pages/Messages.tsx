import { api, type Row } from '@basira/api';
import { ActionButton, DateTime, PageHeader, useUrlParam } from '@basira/ui';
import { useQuery } from '@tanstack/react-query';
import { Badge, List, Segmented, Select, Space, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { reloadCounters } from '../realtime';

export const MESSAGE_CATEGORIES = ['approval', 'alert', 'report', 'assessment', 'system', 'security'];

/** 消息（6.1）：按类别筛选、标记已读、全部已读。 */
export default function Messages() {
  const { t } = useTranslation('wb');
  const [unreadParam, setUnread] = useUrlParam('show', 'all');
  const unread = unreadParam === 'unread' ? 'unread' : 'all';
  const [category, setCategory] = useUrlParam('category');
  const q = useQuery({
    queryKey: ['messages', unread, category],
    queryFn: () => api.get<Row[]>('/api/ntf/messages', { unread: unread === 'unread' ? true : undefined, category, limit: 100 }),
  });
  const read = async (id: string) => {
    await api.post(`/api/ntf/messages/${id}/read`);
    void q.refetch();
    void reloadCounters();
  };
  return (
    <>
      <PageHeader
        title={t('messages.title')}
        extra={
          <Space>
            <Segmented value={unread} onChange={(v) => setUnread(v as 'all' | 'unread')} options={[{ value: 'all', label: t('messages.all') }, { value: 'unread', label: t('messages.unread') }]} />
            <Select allowClear aria-label={t('messages.category')} placeholder={t('messages.category')} style={{ width: 140 }} value={category} onChange={setCategory} options={MESSAGE_CATEGORIES.map((c) => ({ value: c, label: t(`messages.cat.${c}`, { defaultValue: c }) }))} />
            <ActionButton
              label={t('messages.readAll')}
              direct
              onSubmit={(_, key) => api.post('/api/ntf/messages:read-all', {}, { idempotencyKey: key })}
              onDone={() => {
                void q.refetch();
                void reloadCounters();
              }}
            />
          </Space>
        }
      />
      <List
        loading={q.isLoading}
        dataSource={q.data ?? []}
        renderItem={(m) => (
          <List.Item
            onClick={() => !m.read_at && void read(String(m.id))}
            style={{ cursor: m.read_at ? undefined : 'pointer' }}
            extra={<DateTime value={m.created_at as string} />}
          >
            <List.Item.Meta
              title={
                <Space>
                  {!m.read_at && <Badge status="processing" />}
                  <span dir="auto">{String(m.title ?? '')}</span>
                  <Typography.Text type="secondary">{t(`messages.cat.${String(m.category)}`, { defaultValue: String(m.category ?? '') })}</Typography.Text>
                </Space>
              }
              description={<span dir="auto">{String(m.summary ?? '')}</span>}
            />
          </List.Item>
        )}
      />
    </>
  );
}
