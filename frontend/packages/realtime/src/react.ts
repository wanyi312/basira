import { useEffect, useRef, useSyncExternalStore } from 'react';
import { RealtimeClient, type Push } from './client';

let client: RealtimeClient | null = null;

export function setRealtimeClient(c: RealtimeClient | null): void {
  client = c;
}

export function realtime(): RealtimeClient | null {
  return client;
}

/** 收到某类推送时调用 handler（handler 可以每次渲染都变化）。 */
export function useRealtimeEvent(type: string, handler: (m: Push) => void): void {
  const ref = useRef(handler);
  ref.current = handler;
  useEffect(() => client?.on(type, (m) => ref.current(m)), [type]);
}

export function useSubscription(topic: string, id?: string, enabled = true): void {
  useEffect(() => {
    if (!enabled || !client) return;
    return client.subscribe(topic, id);
  }, [topic, id, enabled]);
}

export function useRealtimeConnected(): boolean {
  return useSyncExternalStore(
    (cb) => client?.onState(cb) ?? (() => {}),
    () => client?.connected ?? false,
    () => false,
  );
}
