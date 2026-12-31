import { ApiError, attachReason, configureSession, parseSse, releaseReason, request } from './client';

type Call = { url: string; init: RequestInit };

function mockFetch(responses: Array<(c: Call) => Response>) {
  const calls: Call[] = [];
  globalThis.fetch = vi.fn(async (url: RequestInfo | URL, init?: RequestInit) => {
    const c = { url: String(url), init: init ?? {} };
    calls.push(c);
    const next = responses.shift();
    if (!next) throw new Error('unexpected fetch');
    return next(c);
  }) as typeof fetch;
  return calls;
}

const json = (status: number, body: unknown) => new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } });
const header = (c: Call, h: string) => (c.init.headers as Record<string, string>)[h];

describe('request', () => {
  let token = 'T1';
  const onInvalid = vi.fn();
  const refresh = vi.fn(async () => {
    token = 'T2';
    return true;
  });
  beforeEach(() => {
    token = 'T1';
    onInvalid.mockReset();
    refresh.mockClear();
    configureSession({ getToken: () => token, refresh, onInvalid });
  });

  it('操作原因按幂等键随写请求发出（URL 编码），释放后不再携带', async () => {
    const calls = mockFetch([() => json(200, { code: 'OK', data: null }), () => json(200, { code: 'OK', data: null })]);
    attachReason('K-1', ' 离职停用 ');
    await request('POST', '/api/iam/accounts/A/disable', { idempotencyKey: 'K-1' });
    expect(decodeURIComponent(header(calls[0], 'X-Operation-Reason'))).toBe('离职停用');
    releaseReason('K-1');
    await request('POST', '/api/iam/accounts/A/disable', { idempotencyKey: 'K-1' });
    expect(header(calls[1], 'X-Operation-Reason')).toBeUndefined();
  });

  it('加令牌、语言、客户端标识；写请求带幂等键；解开统一响应', async () => {
    const calls = mockFetch([() => json(200, { code: 'OK', data: { id: 'X' } })]);
    const r = await request<{ id: string }>('POST', '/api/biz/reports', { body: { title: 'a' } });
    expect(r.id).toBe('X');
    expect(header(calls[0], 'Authorization')).toBe('Bearer T1');
    expect(header(calls[0], 'X-Basira-Client')).toBe('web');
    expect(header(calls[0], 'Idempotency-Key')).toMatch(/.{8,}/);
    expect(header(calls[0], 'Accept-Language')).toBeTruthy();
  });

  it('令牌过期：刷新一次后用新令牌、同一个幂等键重试', async () => {
    const calls = mockFetch([
      () => json(401, { code: 'GW-AUTH-0002', message: 'expired' }),
      () => json(200, { code: 'OK', data: 1 }),
    ]);
    await request('POST', '/api/biz/x', { idempotencyKey: 'K1' });
    expect(refresh).toHaveBeenCalledTimes(1);
    expect(header(calls[1], 'Authorization')).toBe('Bearer T2');
    expect(header(calls[0], 'Idempotency-Key')).toBe('K1');
    expect(header(calls[1], 'Idempotency-Key')).toBe('K1');
  });

  it('刷新失败或会话失效时交给会话模块，并抛出错误码', async () => {
    refresh.mockImplementationOnce(async () => false);
    mockFetch([() => json(401, { code: 'GW-AUTH-0002', message: 'expired' })]);
    await expect(request('GET', '/api/biz/x')).rejects.toMatchObject({ code: 'GW-AUTH-0002' });
    expect(onInvalid).toHaveBeenCalledWith('GW-AUTH-0002');

    mockFetch([() => json(401, { code: 'GW-AUTH-0004', message: 'ended' })]);
    await expect(request('GET', '/api/biz/x')).rejects.toBeInstanceOf(ApiError);
    expect(onInvalid).toHaveBeenLastCalledWith('GW-AUTH-0004');
  });

  it('业务错误保留错误码、trace_id；冲突和系统错误可识别', async () => {
    mockFetch([() => json(409, { code: 'SDK-CONFLICT-0001', message: '冲突', trace_id: 'tr-1' })]);
    const e = (await request('PUT', '/api/biz/x').catch((x) => x)) as ApiError;
    expect(e.isConflict).toBe(true);
    expect(e.traceId).toBe('tr-1');
    mockFetch([() => new Response('oops', { status: 502 })]);
    const s = (await request('GET', '/api/biz/x').catch((x) => x)) as ApiError;
    expect(s.isSystem).toBe(true);
    expect(onInvalid).not.toHaveBeenCalled();
  });

  it('网络不通时给出前端错误码', async () => {
    globalThis.fetch = vi.fn(async () => {
      throw new TypeError('Failed to fetch');
    }) as typeof fetch;
    await expect(request('GET', '/api/biz/x')).rejects.toMatchObject({ code: 'FE-NET-0001' });
  });
});

describe('parseSse', () => {
  it('按空行切分事件，解析 JSON，保留不完整的部分', () => {
    const r = parseSse('event:sources\ndata:{"sources":[]}\n\nevent: delta\ndata: {"text":"你"}\n\nevent:delta\ndata:{"te');
    expect(r.events).toEqual([
      { event: 'sources', data: { sources: [] } },
      { event: 'delta', data: { text: '你' } },
    ]);
    expect(r.rest).toBe('event:delta\ndata:{"te');
    const r2 = parseSse(r.rest + 'xt":"好"}\r\n\r\ndata:plain\n\n');
    expect(r2.events).toEqual([
      { event: 'delta', data: { text: '好' } },
      { event: 'message', data: 'plain' },
    ]);
  });
});

