import { api } from '@basira/api';
import { logout, onTokenChange, useSession } from '@basira/auth';
import { RealtimeClient, setRealtimeClient } from '@basira/realtime';
import { create } from 'zustand';

/** 未读消息数和待办数（右上角角标）。 */
export const useCounters = create<{ unread: number; todos: number }>(() => ({ unread: 0, todos: 0 }));

export async function reloadCounters(): Promise<void> {
  try {
    const c = await api.get<{ unread: number; todos: number }>('/api/ntf/counters');
    useCounters.setState({ unread: c.unread ?? 0, todos: c.todos ?? 0 });
  } catch {
    /* 角标失败不影响页面 */
  }
}

/** 登录后建立推送连接，退出时断开；刷新令牌后发送 reauth（3.2）。 */
export function startRealtime(): RealtimeClient {
  const client = new RealtimeClient({ getToken: () => useSession.getState().accessToken });
  setRealtimeClient(client);
  useSession.subscribe((s, prev) => {
    if (s.status === 'authenticated' && prev.status !== 'authenticated') {
      client.start();
      void reloadCounters();
    } else if (s.status !== 'authenticated' && prev.status === 'authenticated') {
      client.stop();
    }
  });
  onTokenChange((t) => client.reauth(t));
  client.on('counter', (m) => useCounters.setState({ unread: Number(m.unread ?? 0), todos: Number(m.todos ?? 0) }));
  // 重连后拉取一次未读数和待办数（5.3）
  client.on('reconnected', () => void reloadCounters());
  client.on('session', (m) => {
    // 被强制下线：所有标签页立即退出（3.2）
    if (m.state === 'revoked' || m.state === 'expired') void logout(m.state === 'revoked' ? 'REVOKED' : 'EXPIRED', false);
  });
  return client;
}
