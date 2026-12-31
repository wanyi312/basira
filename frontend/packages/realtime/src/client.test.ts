import { backoff, RealtimeClient } from './client';

class FakeSocket {
  static all: FakeSocket[] = [];
  readyState = 0;
  sent: string[] = [];
  onopen: (() => void) | null = null;
  onclose: (() => void) | null = null;
  onmessage: ((e: { data: string }) => void) | null = null;
  onerror: (() => void) | null = null;
  constructor(
    public url: string,
    public protocols: string[],
  ) {
    FakeSocket.all.push(this);
  }
  send(s: string) {
    this.sent.push(s);
  }
  close() {
    this.readyState = 3;
  }
  open() {
    this.readyState = 1;
    this.onopen?.();
  }
  drop() {
    this.readyState = 3;
    this.onclose?.();
  }
  push(m: object) {
    this.onmessage?.({ data: JSON.stringify(m) });
  }
}

describe('RealtimeClient', () => {
  beforeEach(() => {
    vi.useFakeTimers();
    FakeSocket.all = [];
  });
  afterEach(() => vi.useRealTimers());

  const make = (token = 'T1') =>
    new RealtimeClient({
      url: 'ws://x/api/ntf/ws',
      getToken: () => token,
      socketFactory: (u, p) => new FakeSocket(u, p) as unknown as WebSocket,
    });

  it('令牌放在子协议中，重连间隔指数增长且不超过 30 秒', () => {
    expect([0, 1, 2, 3, 4, 5, 6].map(backoff)).toEqual([1000, 2000, 4000, 8000, 16000, 30000, 30000]);
    const c = make();
    c.start();
    expect(FakeSocket.all[0].protocols).toEqual(['basira.v1', 'T1']);
    FakeSocket.all[0].drop();
    vi.advanceTimersByTime(999);
    expect(FakeSocket.all).toHaveLength(1);
    vi.advanceTimersByTime(1);
    expect(FakeSocket.all).toHaveLength(2);
    FakeSocket.all[1].drop();
    vi.advanceTimersByTime(2000);
    expect(FakeSocket.all).toHaveLength(3);
    c.stop();
  });

  it('重连后重新订阅并发出 reconnected；订阅按引用计数', () => {
    const c = make();
    const seen: string[] = [];
    c.on('reconnected', () => seen.push('re'));
    c.on('counter', (m) => seen.push(`counter:${m.unread}`));
    c.start();
    const s1 = FakeSocket.all[0];
    s1.open();
    const off1 = c.subscribe('task', 'TSK-1');
    const off2 = c.subscribe('task', 'TSK-1');
    expect(s1.sent.filter((x) => x.includes('subscribe'))).toHaveLength(1);
    s1.push({ type: 'counter', unread: 3 });
    s1.drop();
    vi.advanceTimersByTime(1000);
    const s2 = FakeSocket.all[1];
    s2.open();
    expect(s2.sent).toContain(JSON.stringify({ type: 'subscribe', topic: 'task', id: 'TSK-1' }));
    expect(seen).toEqual(['counter:3', 're']);
    off1();
    expect(s2.sent.some((x) => x.includes('unsubscribe'))).toBe(false);
    off2();
    expect(s2.sent).toContain(JSON.stringify({ type: 'unsubscribe', topic: 'task', id: 'TSK-1' }));
    c.reauth('T2');
    expect(s2.sent).toContain(JSON.stringify({ type: 'reauth', token: 'T2' }));
    c.stop();
  });
});
