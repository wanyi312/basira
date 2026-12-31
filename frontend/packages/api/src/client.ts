/**
 * 所有后端请求的统一入口（《前端详细设计》2.1）。
 * 同源相对路径 /api/<服务>/...；自动加令牌、语言、幂等键；令牌过期时刷新一次后重试；会话失效时交给会话模块处理。
 */

export interface SessionBridge {
  /** 当前内存中的 access_token。 */
  getToken(): string | null;
  /** 刷新令牌（会话模块保证多个请求同时过期时只刷新一次）。成功返回 true。 */
  refresh(): Promise<boolean>;
  /** 会话已失效：清空令牌并回到登录页。 */
  onInvalid(code: string): void;
  /** 权限点已变化（IAM-AUTH-0006），需要重新拉取 /me。 */
  onPermissionsChanged?(): void;
}

let bridge: SessionBridge = {
  getToken: () => null,
  refresh: async () => false,
  onInvalid: () => {},
};
let languageOf: () => string = () => 'zh-CN';

export function configureSession(b: SessionBridge): void {
  bridge = b;
}

export function configureLanguage(fn: () => string): void {
  languageOf = fn;
}

/** 需要刷新令牌后重试的错误码。 */
export const REFRESH_CODES = new Set(['GW-AUTH-0002', 'IAM-AUTH-0002', 'IAM-AUTH-0006']);
/** 会话已失效、必须重新登录的错误码。 */
export const INVALID_CODES = new Set([
  'GW-AUTH-0001',
  'GW-AUTH-0003',
  'GW-AUTH-0004',
  'IAM-AUTH-0001',
  'IAM-AUTH-0003',
  'IAM-AUTH-0015',
]);
export const CONFLICT_CODE = 'SDK-CONFLICT-0001';

export class ApiError extends Error {
  readonly code: string;
  readonly status: number;
  readonly traceId?: string;
  readonly data?: unknown;

  constructor(code: string, message: string, status: number, traceId?: string, data?: unknown) {
    super(message);
    this.name = 'ApiError';
    this.code = code;
    this.status = status;
    this.traceId = traceId;
    this.data = data;
  }

  /** 错误码第二段是 SYS 的为系统错误（显示 trace_id 便于报告问题）。 */
  get isSystem(): boolean {
    return this.code.split('-')[1] === 'SYS' || this.status >= 500;
  }

  get isConflict(): boolean {
    return this.code === CONFLICT_CODE;
  }
}

/** 网络不通、网关不可达时的错误码（前端自定义）。 */
export const NETWORK_ERROR = 'FE-NET-0001';

export type Query = Record<string, string | number | boolean | null | undefined>;

export interface RequestOptions {
  query?: Query;
  body?: unknown;
  /** 写请求的幂等键。在用户发起操作时生成，同一次操作的重试使用同一个键；不传时本次调用自动生成一个。 */
  idempotencyKey?: string;
  signal?: AbortSignal;
  /** 返回原始响应体（PDF 等二进制）。 */
  blob?: boolean;
  /** 不带令牌（登录类接口）。 */
  anonymous?: boolean;
  /** 接受 SSE 流（问答、报告起草）。 */
  stream?: boolean;
  /** 条件请求：带上次的 ETag，未变化时服务端返回 304。 */
  ifNoneMatch?: string | null;
}

const WRITE = new Set(['POST', 'PUT', 'PATCH', 'DELETE']);

export function newIdempotencyKey(): string {
  if (typeof crypto !== 'undefined' && 'randomUUID' in crypto) {
    return crypto.randomUUID();
  }
  return `k-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 12)}`;
}

/** 操作原因（确认框中填写），按幂等键登记，随该次写请求以 X-Operation-Reason 头发出，服务端记入审计（评审 Z22）。 */
const reasons = new Map<string, string>();

export function attachReason(idempotencyKey: string, reason: unknown): void {
  if (typeof reason === 'string' && reason.trim()) reasons.set(idempotencyKey, reason.trim().slice(0, 2000));
  else reasons.delete(idempotencyKey);
}

export function releaseReason(idempotencyKey: string): void {
  reasons.delete(idempotencyKey);
}

export function buildUrl(path: string, query?: Query): string {
  if (!query) return path;
  const p = new URLSearchParams();
  for (const [k, v] of Object.entries(query)) {
    if (v !== undefined && v !== null && v !== '') p.append(k, String(v));
  }
  const s = p.toString();
  return s ? `${path}${path.includes('?') ? '&' : '?'}${s}` : path;
}

interface Envelope<T> {
  code: string;
  message?: string;
  data: T;
  trace_id?: string;
}

async function once(method: string, path: string, opts: RequestOptions, key: string | undefined): Promise<Response> {
  const headers: Record<string, string> = {
    Accept: opts.blob ? '*/*' : opts.stream ? 'text/event-stream, application/json' : 'application/json',
    'Accept-Language': languageOf(),
    // 网关要求登录类接口带此头（跨站表单无法设置自定义请求头）
    'X-Basira-Client': 'web',
  };
  const token = opts.anonymous ? null : bridge.getToken();
  if (token) headers.Authorization = `Bearer ${token}`;
  if (key) headers['Idempotency-Key'] = key;
  const reason = key ? reasons.get(key) : undefined;
  if (reason) headers['X-Operation-Reason'] = encodeURIComponent(reason);
  if (opts.ifNoneMatch) headers['If-None-Match'] = opts.ifNoneMatch;
  let body: BodyInit | undefined;
  if (opts.body !== undefined) {
    headers['Content-Type'] = 'application/json';
    body = JSON.stringify(opts.body);
  } else if (WRITE.has(method)) {
    headers['Content-Type'] = 'application/json';
    body = '{}';
  }
  try {
    return await fetch(buildUrl(path, opts.query), {
      method,
      headers,
      body,
      signal: opts.signal,
      credentials: 'same-origin',
    });
  } catch (e) {
    if ((e as Error).name === 'AbortError') throw e;
    throw new ApiError(NETWORK_ERROR, (e as Error).message || 'network error', 0);
  }
}

async function errorOf(res: Response): Promise<ApiError> {
  try {
    const env = (await res.json()) as Partial<Envelope<unknown>>;
    if (env && typeof env.code === 'string') {
      return new ApiError(env.code, env.message ?? env.code, res.status, env.trace_id, env.data);
    }
  } catch {
    /* 非 JSON 响应 */
  }
  return new ApiError(res.status >= 500 ? 'FE-SYS-0001' : `HTTP-${res.status}`, res.statusText || `HTTP ${res.status}`, res.status);
}

/** 发出请求；令牌过期时刷新一次后重试，会话失效时交给会话模块。返回成功的响应，失败时抛出 {@link ApiError}。 */
async function send(method: string, path: string, opts: RequestOptions): Promise<Response> {
  const key = WRITE.has(method) ? (opts.idempotencyKey ?? newIdempotencyKey()) : undefined;
  let res = await once(method, path, opts, key);
  if (res.status === 304) return res;
  if (!res.ok && !opts.anonymous) {
    const err = await errorOf(res.clone());
    if (REFRESH_CODES.has(err.code)) {
      const ok = await bridge.refresh();
      if (!ok) {
        bridge.onInvalid(err.code);
        throw err;
      }
      if (err.code === 'IAM-AUTH-0006') bridge.onPermissionsChanged?.();
      // 重试一次，幂等键不变
      res = await once(method, path, opts, key);
    } else if (INVALID_CODES.has(err.code)) {
      bridge.onInvalid(err.code);
      throw err;
    }
  }
  if (!res.ok && res.status !== 304) {
    const err = await errorOf(res);
    if (INVALID_CODES.has(err.code) && !opts.anonymous) bridge.onInvalid(err.code);
    throw err;
  }
  return res;
}

export async function request<T = unknown>(method: string, path: string, opts: RequestOptions = {}): Promise<T> {
  const res = await send(method, path, opts);
  if (opts.blob) return (await res.blob()) as T;
  if (res.status === 204) return undefined as T;
  const env = (await res.json()) as Envelope<T>;
  if (env && typeof env === 'object' && 'code' in env) {
    if (env.code !== 'OK') throw new ApiError(env.code, env.message ?? env.code, res.status, env.trace_id, env.data);
    return env.data;
  }
  return env as T;
}

/** 当前登录令牌（地图瓦片等由第三方库发出的请求需要自行加上）。 */
export function currentToken(): string | null {
  return bridge.getToken();
}

/**
 * 条件读取原始 JSON（不是统一响应格式的接口，例如态势图层）：带上次的 ETag，未变化时返回 {@code changed: false}。
 */
export async function getIfChanged<T = unknown>(
  path: string,
  query: Query | undefined,
  etag: string | null,
  signal?: AbortSignal,
): Promise<{ changed: boolean; etag: string | null; data?: T }> {
  const res = await send('GET', path, { query, signal, ifNoneMatch: etag });
  if (res.status === 304) return { changed: false, etag };
  return { changed: true, etag: res.headers.get('ETag'), data: (await res.json()) as T };
}

/** 一个 SSE 事件。{@code data} 已按 JSON 解析（不是 JSON 时为原始字符串）。 */
export interface SseEvent {
  event: string;
  data: unknown;
}

/**
 * 解析 SSE 文本：返回完整的事件和剩余（不完整）的部分。事件之间以空行分隔，{@code data:} 可以有多行。
 */
export function parseSse(buffer: string): { events: SseEvent[]; rest: string } {
  const events: SseEvent[] = [];
  const normalized = buffer.replace(/\r\n/g, '\n');
  const blocks = normalized.split('\n\n');
  const rest = blocks.pop() ?? '';
  for (const block of blocks) {
    let event = 'message';
    const data: string[] = [];
    for (const line of block.split('\n')) {
      if (line.startsWith('event:')) event = line.slice(6).trim();
      else if (line.startsWith('data:')) data.push(line.slice(5).replace(/^ /, ''));
    }
    if (data.length === 0) continue;
    const raw = data.join('\n');
    let parsed: unknown = raw;
    try {
      parsed = JSON.parse(raw);
    } catch {
      /* 不是 JSON */
    }
    events.push({ event, data: parsed });
  }
  return { events, rest };
}

/**
 * POST 并按 SSE 读取响应（问答、报告起草）。开始前的错误（校验、权限、配额）以 {@link ApiError} 抛出；
 * 服务端没有返回事件流时（不应发生）把统一响应当作一个 {@code done} 事件。
 */
export async function stream(path: string, body: unknown, onEvent: (e: SseEvent) => void, signal?: AbortSignal): Promise<void> {
  const res = await send('POST', path, { body, signal, stream: true });
  if (!(res.headers.get('Content-Type') ?? '').startsWith('text/event-stream') || !res.body) {
    const env = (await res.json()) as Envelope<unknown>;
    onEvent({ event: 'done', data: env?.data ?? env });
    return;
  }
  const reader = res.body.getReader();
  const decoder = new TextDecoder();
  let buffer = '';
  for (;;) {
    const { value, done } = await reader.read();
    if (done) break;
    buffer += decoder.decode(value, { stream: true });
    const r = parseSse(buffer);
    buffer = r.rest;
    r.events.forEach(onEvent);
  }
  buffer += decoder.decode();
  parseSse(buffer + '\n\n').events.forEach(onEvent);
}

export const api = {
  get: <T = unknown>(path: string, query?: Query, signal?: AbortSignal) => request<T>('GET', path, { query, signal }),
  post: <T = unknown>(path: string, body?: unknown, opts: Omit<RequestOptions, 'body'> = {}) =>
    request<T>('POST', path, { ...opts, body }),
  put: <T = unknown>(path: string, body?: unknown, opts: Omit<RequestOptions, 'body'> = {}) =>
    request<T>('PUT', path, { ...opts, body }),
  del: <T = unknown>(path: string, opts: RequestOptions = {}) => request<T>('DELETE', path, opts),
  blob: (path: string, query?: Query) => request<Blob>('GET', path, { query, blob: true }),
};

/** 带 partial / truncated 标记的响应（2.1）。 */
export interface Flags {
  partial?: boolean;
  missing?: string[];
  truncated?: boolean;
}
