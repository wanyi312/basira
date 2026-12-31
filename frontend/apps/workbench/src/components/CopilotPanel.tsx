import { DeleteOutlined, SendOutlined, StopOutlined } from '@ant-design/icons';
import { ApiError, stream, type SseEvent } from '@basira/api';
import { errorText } from '@basira/ui';
import { Alert, Button, Drawer, Empty, Flex, Input, Popover, Space, Spin, Tag, Typography } from 'antd';
import { useEffect, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useLocation } from 'react-router';
import { contextOf, refLink, splitAnswer, type CopilotRef } from '../copilot';

interface Turn {
  question: string;
  answer: string;
  sources: CopilotRef[];
  citations: CopilotRef[];
  status?: 'OK' | 'NO_SOURCES';
  unsupported?: boolean;
  error?: string;
  done: boolean;
}

/** 来源标注：悬停显示片段，点击跳到素材段落或图谱对象。 */
export function SourceTag({ r }: { r: CopilotRef }) {
  const { t } = useTranslation('wb');
  const link = refLink(r);
  const label = r.page ? t('copilot.sourcePage', { id: r.id, page: r.page }) : r.id;
  const content = (
    <div style={{ maxWidth: 360 }}>
      {r.title && (
        <Typography.Text strong>
          <bdi>{r.title}</bdi>
        </Typography.Text>
      )}
      <Typography.Paragraph type="secondary" style={{ margin: 0 }}>
        <bdi>{r.snippet}</bdi>
      </Typography.Paragraph>
    </div>
  );
  const tag = (
    <Tag color="blue" style={{ marginInlineEnd: 4, cursor: link ? 'pointer' : 'default' }}>
      {label}
    </Tag>
  );
  return <Popover content={content}>{link ? <Link to={link}>{tag}</Link> : tag}</Popover>;
}

/** 回答正文：每句后面列出引用；完成后没有引用的句子标“无来源”。 */
export function AnswerText({ answer, sources, done }: { answer: string; sources: CopilotRef[]; done: boolean }) {
  const { t } = useTranslation('wb');
  const byId = new Map(sources.map((s) => [s.id, s]));
  return (
    <Typography.Paragraph style={{ whiteSpace: 'pre-wrap', marginBottom: 4 }}>
      {splitAnswer(answer).map((s, i) => (
        <span key={i}>
          <bdi>{s.text}</bdi>{' '}
          {s.cites.map((c) => (byId.get(c) ? <SourceTag key={c} r={byId.get(c)!} /> : null))}
          {done && s.unsourced && (
            <Tag color="default" style={{ marginInlineEnd: 4 }}>
              {t('copilot.unsourced')}
            </Tag>
          )}
        </span>
      ))}
    </Typography.Paragraph>
  );
}

/**
 * 问答面板（《前端详细设计》5.5）：右侧抽屉（RTL 下在左侧），任何页面都可以打开；当前页面的对象自动作为上下文；
 * 回答以 SSE 流式显示。同一面板内的连续提问属于一个会话（服务端保留上下文和记录 90 天）。
 */
export function CopilotPanel({ open, onClose }: { open: boolean; onClose: () => void }) {
  const { t, i18n } = useTranslation('wb');
  const { pathname } = useLocation();
  const context = contextOf(pathname);
  const [turns, setTurns] = useState<Turn[]>([]);
  const [question, setQuestion] = useState('');
  const [sessionId, setSessionId] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const abort = useRef<AbortController | null>(null);
  const bottom = useRef<HTMLDivElement>(null);

  // 新版浏览器的 scrollIntoView 返回 Promise：不能作为 effect 的返回值（React 会把它当清理函数调用）
  useEffect(() => {
    bottom.current?.scrollIntoView({ block: 'end' });
  }, [turns]);
  useEffect(() => () => abort.current?.abort(), []);

  const update = (fn: (t: Turn) => Turn) => setTurns((ts) => [...ts.slice(0, -1), fn(ts[ts.length - 1])]);

  const ask = async () => {
    const q = question.trim();
    if (!q || busy) return;
    setQuestion('');
    setBusy(true);
    setTurns((ts) => [...ts, { question: q, answer: '', sources: [], citations: [], done: false }]);
    const ctl = new AbortController();
    abort.current = ctl;
    const lang = i18n.language.startsWith('ar') ? 'ar' : i18n.language.startsWith('en') ? 'en' : 'zh';
    try {
      await stream(
        '/api/biz/copilot',
        { question: q, session_id: sessionId ?? undefined, language: lang, context: context ? [context] : undefined },
        (e: SseEvent) => {
          const d = e.data as Record<string, unknown>;
          if (e.event === 'sources') {
            if (typeof d.session_id === 'string') setSessionId(d.session_id);
            update((x) => ({ ...x, sources: (d.sources as CopilotRef[]) ?? [] }));
          } else if (e.event === 'delta') {
            update((x) => ({ ...x, answer: x.answer + String(d.text ?? '') }));
          } else if (e.event === 'done') {
            update((x) => ({
              ...x,
              answer: String(d.answer ?? x.answer),
              citations: (d.citations as CopilotRef[]) ?? [],
              status: d.status as Turn['status'],
              unsupported: Boolean(d.unsupported),
              done: true,
            }));
          } else if (e.event === 'error') {
            update((x) => ({ ...x, error: errorText(new ApiError(String(d.code), String(d.code), 503)), done: true }));
          }
        },
        ctl.signal,
      );
    } catch (err) {
      if ((err as Error).name !== 'AbortError') update((x) => ({ ...x, error: errorText(err), done: true }));
      else update((x) => ({ ...x, done: true }));
    } finally {
      setBusy(false);
      abort.current = null;
    }
  };

  const reset = () => {
    abort.current?.abort();
    setTurns([]);
    setSessionId(null);
  };

  return (
    <Drawer
      title={t('copilot.title')}
      open={open}
      onClose={onClose}
      width={460}
      placement={i18n.dir() === 'rtl' ? 'left' : 'right'}
      mask={false}
      extra={
        <Button size="small" icon={<DeleteOutlined />} onClick={reset} disabled={turns.length === 0}>
          {t('copilot.newSession')}
        </Button>
      }
      footer={
        <Space.Compact style={{ width: '100%' }}>
          <Input.TextArea
            value={question}
            onChange={(e) => setQuestion(e.target.value)}
            placeholder={t('copilot.placeholder')}
            autoSize={{ minRows: 1, maxRows: 5 }}
            maxLength={2000}
            onPressEnter={(e) => {
              if (!e.shiftKey) {
                e.preventDefault();
                void ask();
              }
            }}
          />
          {busy ? (
            <Button icon={<StopOutlined />} onClick={() => abort.current?.abort()} aria-label={t('copilot.stop')} />
          ) : (
            <Button type="primary" icon={<SendOutlined />} onClick={() => void ask()} aria-label={t('copilot.send')} />
          )}
        </Space.Compact>
      }
    >
      {context && (
        <Alert type="info" showIcon style={{ marginBottom: 12 }} message={t('copilot.context', { type: t(`copilot.type.${context.type}`), id: context.id })} />
      )}
      {turns.length === 0 && <Empty description={t('copilot.empty')} />}
      <Flex vertical gap={16}>
        {turns.map((x, i) => (
          <div key={i}>
            <Typography.Text strong>
              <bdi>{x.question}</bdi>
            </Typography.Text>
            <div style={{ marginTop: 6 }}>
              {!x.done && !x.answer && <Spin size="small" />}
              {x.answer && <AnswerText answer={x.answer} sources={x.done ? x.citations : x.sources} done={x.done} />}
              {x.status === 'NO_SOURCES' && <Alert type="warning" showIcon message={t('copilot.noSources')} />}
              {x.done && x.unsupported && x.status === 'OK' && <Alert type="warning" showIcon message={t('copilot.unsupported')} />}
              {x.error && <Alert type="error" showIcon message={x.error} />}
            </div>
          </div>
        ))}
        <div ref={bottom} />
      </Flex>
    </Drawer>
  );
}
