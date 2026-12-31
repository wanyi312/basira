import { Form, Input } from 'antd';
import { useTranslation } from 'react-i18next';

/** 只读 JSON（配置、证据等），固定从左到右。 */
export function JsonView({ value, maxHeight = 360 }: { value: unknown; maxHeight?: number }) {
  return (
    <pre
      dir="ltr"
      style={{ maxHeight, overflow: 'auto', background: 'var(--basira-code-bg)', padding: 12, borderRadius: 4, fontSize: 12, margin: 0 }}
    >
      {JSON.stringify(value, null, 2)}
    </pre>
  );
}

export function parseJson(text: string): unknown {
  return JSON.parse(text);
}

/** JSON 文本输入项：提交前校验格式。 */
export function JsonField({ name, label, rows = 10, required }: { name: string; label: string; rows?: number; required?: boolean }) {
  const { t } = useTranslation();
  return (
    <Form.Item
      name={name}
      label={label}
      rules={[
        { required, message: t('form.required') },
        {
          validator: async (_, v: string) => {
            if (!v) return;
            try {
              JSON.parse(v);
            } catch {
              throw new Error(t('form.badJson'));
            }
          },
        },
      ]}
    >
      <Input.TextArea rows={rows} dir="ltr" style={{ fontFamily: 'monospace', fontSize: 12 }} />
    </Form.Item>
  );
}
