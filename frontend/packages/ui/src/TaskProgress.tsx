import { useRealtimeConnected, useRealtimeEvent, useSubscription } from '@basira/realtime';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { Alert, Progress, Space, Tag } from 'antd';
import { useTranslation } from 'react-i18next';

export type TaskStatus = 'QUEUED' | 'RUNNING' | 'SUCCEEDED' | 'PARTIAL' | 'FAILED' | 'CANCELLED';

export interface TaskView {
  id: string;
  status: TaskStatus | string;
  progress?: number | null;
  error?: string | null;
}

const COLOR: Record<string, string> = {
  QUEUED: 'default',
  RUNNING: 'processing',
  SUCCEEDED: 'success',
  PARTIAL: 'warning',
  FAILED: 'error',
  CANCELLED: 'default',
};
const FINAL = new Set(['SUCCEEDED', 'PARTIAL', 'FAILED', 'CANCELLED']);

/**
 * 异步任务进度（5.1）：订阅 task.progress 推送；WebSocket 不可用时每 5 秒轮询。
 */
export function TaskProgress({ taskId, fetchTask }: { taskId: string; fetchTask: (id: string) => Promise<TaskView> }) {
  const { t } = useTranslation();
  const qc = useQueryClient();
  const connected = useRealtimeConnected();
  const key = ['task', taskId];
  const q = useQuery({
    queryKey: key,
    queryFn: () => fetchTask(taskId),
    refetchInterval: (query) => {
      const s = query.state.data?.status;
      if (s && FINAL.has(s)) return false;
      return connected ? false : 5_000;
    },
  });
  useSubscription('task', taskId, !!q.data && !FINAL.has(q.data.status));
  useRealtimeEvent('task.progress', (m) => {
    if (m.task_id === taskId || m.id === taskId) {
      qc.setQueryData<TaskView>(key, (old) => ({ ...(old ?? { id: taskId }), ...(m as Partial<TaskView>), id: taskId }) as TaskView);
    }
  });
  const v = q.data;
  if (!v) return null;
  return (
    <Space direction="vertical" style={{ width: '100%' }}>
      <Space>
        <Tag color={COLOR[v.status] ?? 'default'}>{t(`task.${v.status}`, { defaultValue: v.status })}</Tag>
        {!connected && !FINAL.has(v.status) && <span>{t('task.polling')}</span>}
      </Space>
      {v.progress != null && !FINAL.has(v.status) && <Progress percent={Math.round(v.progress * 100)} size="small" />}
      {(v.status === 'FAILED' || v.status === 'PARTIAL') && v.error && <Alert type="error" message={v.error} showIcon />}
    </Space>
  );
}
