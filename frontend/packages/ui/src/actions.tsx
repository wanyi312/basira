import { ApiError, attachReason, newIdempotencyKey, releaseReason } from '@basira/api';
import { useReadOnly } from '@basira/auth';
import { Alert, Button, Form, Input, Modal, Tooltip, type ButtonProps, type FormInstance } from 'antd';
import { useRef, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { errorText } from './errors';

export interface ActionButtonProps {
  label: ReactNode;
  /** 确认框标题，默认同 label。 */
  title?: ReactNode;
  /** 确认框中写明操作对象和影响范围（6.4）。 */
  description?: ReactNode;
  reason?: 'required' | 'optional' | 'none';
  reasonLabel?: string;
  /** 额外的表单项（antd Form.Item），值随原因一起交给 onSubmit。 */
  fields?: (form: FormInstance) => ReactNode;
  initialValues?: Record<string, unknown>;
  /** 不弹确认框，直接执行（仍使用同一个幂等键防止双击）。 */
  direct?: boolean;
  onSubmit: (values: Record<string, unknown> & { reason?: string }, idempotencyKey: string) => Promise<unknown>;
  onDone?: (result: unknown) => void;
  /** 有权限但当前状态不允许时显示为禁用，并说明原因（3.3）。 */
  disabledReason?: string | null;
  /** 写操作：代管只读会话中不显示。默认 true。 */
  write?: boolean;
  button?: Omit<ButtonProps, 'onClick' | 'disabled'>;
  okText?: ReactNode;
  /** 确认框宽度，表单项多时加宽。 */
  width?: number;
}

/**
 * 发起一次操作：打开确认框时生成幂等键，同一次操作的重试使用同一个键；用户修改内容后再提交时生成新键（2.1）。
 * 提交中按钮不可再点，双击只产生一次请求。
 */
export function ActionButton(p: ActionButtonProps) {
  const { t } = useTranslation();
  const ro = useReadOnly();
  const [open, setOpen] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const key = useRef<string>('');
  const failed = useRef(false);
  const [form] = Form.useForm();
  const reason = p.reason ?? 'none';

  if (ro && p.write !== false) return null;

  const run = async (values: Record<string, unknown>) => {
    if (busy) return;
    setBusy(true);
    setError(null);
    const k = key.current;
    attachReason(k, values.reason);
    try {
      const r = await p.onSubmit(values, k);
      releaseReason(k);
      setOpen(false);
      form.resetFields();
      p.onDone?.(r);
    } catch (e) {
      failed.current = true;
      setError(e);
    } finally {
      setBusy(false);
    }
  };

  const start = () => {
    key.current = newIdempotencyKey();
    failed.current = false;
    setError(null);
    if (p.direct) {
      void run({});
    } else {
      setOpen(true);
    }
  };

  const disabled = !!p.disabledReason;
  const btn = (
    <Button {...p.button} disabled={disabled} loading={p.direct ? busy : undefined} onClick={start}>
      {p.label}
    </Button>
  );

  return (
    <>
      {disabled ? <Tooltip title={p.disabledReason}>{btn}</Tooltip> : btn}
      {p.direct && error != null && (
        <Modal open onCancel={() => setError(null)} footer={null} title={t('action.failed')}>
          <Alert type="error" showIcon message={errorText(error)} />
        </Modal>
      )}
      <Modal
        open={open}
        title={p.title ?? p.label}
        okText={p.okText ?? t('action.confirm')}
        cancelText={t('action.cancel')}
        confirmLoading={busy}
        onOk={() => form.submit()}
        onCancel={() => !busy && setOpen(false)}
        destroyOnHidden
        width={p.width}
        okButtonProps={{ danger: p.button?.danger }}
      >
        {p.description && <div style={{ marginBlockEnd: 12 }}>{p.description}</div>}
        <Form
          form={form}
          layout="vertical"
          initialValues={p.initialValues}
          onFinish={run}
          onValuesChange={() => {
            // 失败后修改了内容：视为新的操作
            if (failed.current) {
              key.current = newIdempotencyKey();
              failed.current = false;
            }
          }}
        >
          {p.fields?.(form)}
          {reason !== 'none' && (
            <Form.Item
              name="reason"
              label={p.reasonLabel ?? t('action.reason')}
              rules={reason === 'required' ? [{ required: true, whitespace: true, message: t('action.reasonRequired') }] : []}
            >
              <Input.TextArea rows={3} maxLength={2000} showCount dir="auto" />
            </Form.Item>
          )}
        </Form>
        {error != null && (
          <Alert
            type="error"
            showIcon
            message={errorText(error)}
            description={error instanceof ApiError && error.isConflict ? t('conflict.hint') : undefined}
          />
        )}
      </Modal>
    </>
  );
}

/** 表格中打开详情的按钮：整行可点时，用它让键盘也能打开（Tab 聚焦、回车打开）。 */
export function OpenButton({ onOpen, children }: { onOpen: () => void; children: ReactNode }) {
  return (
    <Button
      type="link"
      size="small"
      style={{ padding: 0, height: 'auto', textAlign: 'start', whiteSpace: 'normal' }}
      onClick={(e) => {
        e.stopPropagation();
        onOpen();
      }}
    >
      {children}
    </Button>
  );
}
