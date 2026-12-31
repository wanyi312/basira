/**
 * 实时推送（《前端详细设计》5.3）：每个标签页一个连接 /api/ntf/ws，令牌放在子协议中（basira.v1, <token>）。
 * 断线后按 1、2、4、8……最多 30 秒重连；重连后发出 reconnected，由页面重新拉取未读数和待办数。
 * 刷新令牌后用 reauth 消息发送新令牌。
 */

export type Push = { type: string; [k: string]: unknown };
type Handler = (m: Push) => void;

export interface RealtimeOptions {
  url?: string;
  getToken: () => string | null;
  /** 测试注入。 */
  socketFactory?: (url: string, protocols: string[]) => WebSocket;
  pingMs?: number;
}

export const BACKOFF_MAX_MS = 30_000;

export function backoff(attempt: number): number {
  return Math.min(BACKOFF_MAX_MS, 1000 * 2 ** Math.max(0, attempt));
}

function topicKey(topic: string, id?: string): string {
  return id ? `${topic}:${id}` : topic;
}

export class RealtimeClient {
  private ws: WebSocket | null = null;
  private attempt = 0;
  private stopped = true;
  private reconnectTimer: ReturnType<typeof setTimeout> | null = null;
  private pingTimer: ReturnType<typeof setInterval> | null = null;
  private readonly handlers = new Map<string, Set<Handler>>();
  private readonly subs = new Map<string, { topic: string; id?: string; refs: number }>();
  private readonly stateListeners = new Set<(connected: boolean) => void>();
  private connectedFlag = false;
  private hadConnection = false;

  constructor(private readonly opts: RealtimeOptions) {}

  get connected(): boolean {
    return this.connectedFlag;
  }

  start(): void {
    if (!this.stopped) return;
    this.stopped = false;
    this.attempt = 0;
    this.open();
  }

  stop(): void {
    this.stopped = true;
    if (this.reconnectTimer) clearTimeout(this.reconnectTimer);
    this.reconnectTimer = null;
    this.clearPing();
    const ws = this.ws;
    this.ws = null;
    ws?.close(1000);
    this.setConnected(false);
  }

  /** 令牌刷新后调用；没有连接时下次连接自动使用新令牌。 */
  reauth(token: string | null): void {
    if (!token) {
      this.stop();
      return;
    }
    this.send({ type: 'reauth', token });
  }

  on(type: string, h: Handler): () => void {
    let set = this.handlers.get(type);
    if (!set) {
      set = new Set();
      this.handlers.set(type, set);
    }
    set.add(h);
    return () => set!.delete(h);
  }

  onState(fn: (connected: boolean) => void): () => void {
    this.stateListeners.add(fn);
    return () => this.stateListeners.delete(fn);
  }

  /** 订阅主题（task 进度、告警流）。多个组件订阅同一主题时只发一次。 */
  subscribe(topic: string, id?: string): () => void {
    const key = topicKey(topic, id);
    const s = this.subs.get(key);
    if (s) {
      s.refs++;
    } else {
      this.subs.set(key, { topic, id, refs: 1 });
      this.send({ type: 'subscribe', topic, ...(id ? { id } : {}) });
    }
    return () => {
      const cur = this.subs.get(key);
      if (!cur) return;
      if (--cur.refs <= 0) {
        this.subs.delete(key);
        this.send({ type: 'unsubscribe', topic, ...(id ? { id } : {}) });
      }
    };
  }

  private url(): string {
    if (this.opts.url) return this.opts.url;
    const proto = location.protocol === 'https:' ? 'wss' : 'ws';
    return `${proto}://${location.host}/api/ntf/ws`;
  }

  private open(): void {
    const token = this.opts.getToken();
    if (!token) {
      this.scheduleReconnect();
      return;
    }
    const factory = this.opts.socketFactory ?? ((u, p) => new WebSocket(u, p));
    let ws: WebSocket;
    try {
      ws = factory(this.url(), ['basira.v1', token]);
    } catch {
      this.scheduleReconnect();
      return;
    }
    this.ws = ws;
    ws.onopen = () => {
      if (this.ws !== ws) return;
      this.attempt = 0;
      for (const s of this.subs.values()) this.send({ type: 'subscribe', topic: s.topic, ...(s.id ? { id: s.id } : {}) });
      this.startPing();
      this.setConnected(true);
      if (this.hadConnection) this.dispatch({ type: 'reconnected' });
      this.hadConnection = true;
    };
    ws.onmessage = (e: MessageEvent) => {
      if (this.ws !== ws) return;
      let m: Push;
      try {
        m = JSON.parse(String(e.data)) as Push;
      } catch {
        return;
      }
      if (m && typeof m.type === 'string') this.dispatch(m);
    };
    ws.onclose = () => {
      if (this.ws !== ws) return;
      this.ws = null;
      this.clearPing();
      this.setConnected(false);
      this.scheduleReconnect();
    };
    ws.onerror = () => {
      /* onclose 会随后触发 */
    };
  }

  private scheduleReconnect(): void {
    if (this.stopped || this.reconnectTimer) return;
    const delay = backoff(this.attempt++);
    this.reconnectTimer = setTimeout(() => {
      this.reconnectTimer = null;
      if (!this.stopped) this.open();
    }, delay);
  }

  private startPing(): void {
    this.clearPing();
    this.pingTimer = setInterval(() => this.send({ type: 'ping' }), this.opts.pingMs ?? 25_000);
  }

  private clearPing(): void {
    if (this.pingTimer) clearInterval(this.pingTimer);
    this.pingTimer = null;
  }

  private send(m: Record<string, unknown>): void {
    if (this.ws && this.ws.readyState === 1) this.ws.send(JSON.stringify(m));
  }

  private setConnected(v: boolean): void {
    if (this.connectedFlag === v) return;
    this.connectedFlag = v;
    this.stateListeners.forEach((l) => l(v));
  }

  private dispatch(m: Push): void {
    this.handlers.get(m.type)?.forEach((h) => h(m));
    this.handlers.get('*')?.forEach((h) => h(m));
  }
}
