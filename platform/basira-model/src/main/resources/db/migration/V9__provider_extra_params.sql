-- 提供方的附加请求参数（《模型引擎服务详细设计》16.8）：JSON 对象，调用对话、向量接口时合并进请求体，
-- 用于各家 OpenAI 兼容接口的私有参数，例如关闭思考 {"thinking": {"type": "disabled"}}。值为 null 的键表示去掉默认参数。
ALTER TABLE me_provider ADD COLUMN extra_params JSONB;
ALTER TABLE me_provider ADD CONSTRAINT ck_provider_extra_params
  CHECK (extra_params IS NULL OR (jsonb_typeof(extra_params) = 'object' AND octet_length(extra_params::text) <= 4096));
