import { Can, usePerm } from "@basira/auth";
import { api } from "@basira/api";
import { ActionButton, DateTime } from "@basira/ui";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  Alert,
  App,
  Button,
  Empty,
  Form,
  Input,
  Segmented,
  Select,
  Space,
  Table,
  Tag,
  Tooltip,
  Typography,
} from "antd";
import { useTranslation } from "react-i18next";
import { Link } from "react-router";
import { biz } from "../biz";
import { EntitySelect } from "./pickers";
import {
  canEnroll,
  duration,
  enrolledFrom,
  type Speaker,
  speakerColor,
  type Voiceprint,
} from "../voiceprint";

/**
 * 说话人（说话人分离的结果）和声纹库中声音相似的人物。候选只是“声音相似，待确认”，不能作为身份结论（模型引擎第 6 章）。
 * 审核员可以把一个说话人登记为某个人物的声纹。{@code onShowLines}：在转写中只看该说话人的发言。
 */
export function SpeakersPanel({
  assetId,
  onShowLines,
}: {
  assetId: string;
  onShowLines?: (label: string) => void;
}) {
  const { t } = useTranslation("wb");
  const qc = useQueryClient();
  // 有图谱编辑权限时，登记窗口里可以直接新建人物实体（图谱里还没有这个人时）
  const canCreate = usePerm("biz.graph:edit");
  const canReadVp = usePerm("me.voiceprint:read");
  const canConfirm = usePerm("biz.speaker:confirm");
  const { message } = App.useApp();
  // 与“声纹库”页共用缓存：用来标出从本条录音哪个说话人登记过声纹
  const vps = useQuery({
    queryKey: ["voiceprints", false],
    queryFn: () =>
      api.get<Voiceprint[]>("/api/model/voiceprints", { include_revoked: false }),
    enabled: canReadVp,
  });
  const refresh = () => {
    void qc.invalidateQueries({ queryKey: ["asset", assetId, "speakers"] });
  };
  const speakers = useQuery({
    queryKey: ["asset", assetId, "speakers"],
    queryFn: () => biz.get<Speaker[]>(`/assets/${assetId}/speakers`),
  });
  const rows = speakers.data ?? [];
  if (!speakers.isLoading && rows.length === 0) {
    return <Empty description={t("speakers.none")} />;
  }
  return (
    <>
      <Alert
        type="info"
        showIcon
        style={{ marginBlockEnd: 8 }}
        message={t("speakers.caveat")}
      />
      <Table<Speaker>
        size="small"
        rowKey="id"
        loading={speakers.isLoading}
        dataSource={rows}
        pagination={false}
        columns={[
          {
            title: t("speakers.label"),
            dataIndex: "label",
            width: 200,
            render: (v: string, s: Speaker) => (
              <Space wrap size={4}>
                <Tag color={speakerColor(v)}>{v}</Tag>
                {s.identity && (
                  <Tooltip
                    title={
                      <>
                        {s.identity.current
                          ? t("speakers.confirmedHint")
                          : t("speakers.staleHint")}
                        <br />
                        {t("speakers.confirmedAt")}: <DateTime value={s.identity.confirmed_at} />
                        <br />
                        {t("speakers.confirmedBy")}: {s.identity.confirmed_by}
                        <br />
                        {t("speakers.reason")}: {s.identity.reason}
                      </>
                    }
                  >
                    <Tag color={s.identity.current ? "success" : "warning"}>
                      {s.identity.current
                        ? t("speakers.confirmedAs", { person: s.identity.entity_label })
                        : t("speakers.stale", { person: s.identity.entity_label })}
                    </Tag>
                  </Tooltip>
                )}
                {s.identity && (
                  <Link to={`/graph?entity=${encodeURIComponent(s.identity.entity_id)}`}>
                    {t("speakers.inGraph")}
                  </Link>
                )}
              </Space>
            ),
          },
          {
            title: t("speakers.duration"),
            width: 100,
            render: (_, s) => duration(s.total_ms),
          },
          {
            title: t("speakers.segments"),
            dataIndex: "segment_count",
            width: 90,
          },
          {
            title: t("speakers.candidates"),
            render: (_, s) =>
              s.candidates.length === 0 ? (
                <Typography.Text type="secondary">—</Typography.Text>
              ) : (
                <Space wrap size={4}>
                  {s.candidates.map((c) => (
                    <Tooltip
                      key={c.voiceprint_id}
                      title={t("speakers.similarHint")}
                    >
                      <Tag color="gold">
                        {t("speakers.similar")} ·{" "}
                        {c.entity_id ? (
                          <Link to={`/entities/${c.entity_id}`}>
                            {c.label ?? c.entity_id}
                          </Link>
                        ) : (
                          c.label
                        )}{" "}
                        {Math.round(c.score * 100)}%
                      </Tag>
                    </Tooltip>
                  ))}
                  {!s.identity &&
                    canConfirm &&
                    s.candidates
                      .filter((c) => c.entity_id)
                      .map((c) => (
                        <ActionButton
                          key={`confirm-${c.voiceprint_id}`}
                          label={
                            s.candidates.length > 1
                              ? t("speakers.confirmNamed", { person: c.label ?? c.entity_id })
                              : t("speakers.confirm")
                          }
                          title={t("speakers.confirmTitle", { speaker: s.label, person: c.label ?? c.entity_id })}
                          description={t("speakers.confirmDesc", { speaker: s.label, person: c.label ?? c.entity_id })}
                          reason="required"
                          button={{ size: "small", type: "link" }}
                          onSubmit={(v, key) =>
                            biz.post(
                              `/assets/${assetId}/speakers/${encodeURIComponent(s.label)}:confirm`,
                              { entity_id: c.entity_id, reason: v.reason },
                              key,
                            )
                          }
                          onDone={(r) => {
                            refresh();
                            const rels = (r as { graph?: { relations?: unknown[] } } | undefined)?.graph?.relations?.length ?? 0;
                            void message.success({
                              content: rels > 0
                                ? t("speakers.confirmedGraphRel", { person: c.label ?? c.entity_id, count: rels })
                                : t("speakers.confirmedGraph", { person: c.label ?? c.entity_id }),
                              duration: 6,
                            });
                          }}
                        />
                      ))}
                </Space>
              ),
          },
          {
            title: t("speakers.enrolledCol"),
            width: 160,
            render: (_, s) => {
              const mine = enrolledFrom(vps.data, assetId, s.label);
              return mine.length === 0 ? (
                <Typography.Text type="secondary">—</Typography.Text>
              ) : (
                <Space wrap size={4}>
                  {mine.map((v) => (
                    <Tooltip key={v.id} title={<DateTime value={v.enrolled_at} />}>
                      <Tag color="blue">{t("speakers.enrolledAs", { person: v.label })}</Tag>
                    </Tooltip>
                  ))}
                </Space>
              );
            },
          },
          {
            title: "",
            width: 280,
            render: (_, s) => (
              <Space size={4} wrap>
                {onShowLines && (
                  <Button
                    size="small"
                    type="link"
                    onClick={() => onShowLines(s.label)}
                  >
                    {t("speakers.showLines")}
                  </Button>
                )}
                {s.identity && (
                  <Can perm="biz.speaker:confirm" write>
                    <ActionButton
                      label={t("speakers.unconfirm")}
                      description={t("speakers.unconfirmDesc", { speaker: s.label, person: s.identity.entity_label })}
                      reason="required"
                      button={{ size: "small", type: "link", danger: true }}
                      onSubmit={(v, key) =>
                        biz.post(
                          `/assets/${assetId}/speakers/${encodeURIComponent(s.label)}:unconfirm`,
                          { reason: v.reason },
                          key,
                        )
                      }
                      onDone={() => {
                        refresh();
                        void message.info({ content: t("speakers.unconfirmedGraph"), duration: 6 });
                      }}
                    />
                  </Can>
                )}
                <Can perm="me.voiceprint:enroll" write>
                  <ActionButton
                    label={t("speakers.enroll")}
                    title={t("speakers.enrollTitle", { speaker: s.label })}
                    description={t("speakers.enrollDesc")}
                    reason="none"
                    disabledReason={
                      canEnroll(s) ? null : t("speakers.tooShort")
                    }
                    button={{ size: "small" }}
                    initialValues={{ mode: "existing" }}
                    fields={() => (
                      <>
                        {canCreate && (
                          <Form.Item name="mode">
                            <Segmented
                              options={[
                                { value: "existing", label: t("speakers.pickExisting") },
                                { value: "new", label: t("speakers.newPerson") },
                              ]}
                            />
                          </Form.Item>
                        )}
                        <Form.Item noStyle dependencies={["mode"]}>
                          {({ getFieldValue }) =>
                            getFieldValue("mode") === "new" ? (
                              <>
                                <Form.Item
                                  name="name"
                                  label={t("speakers.personName")}
                                  rules={[{ required: true, whitespace: true, max: 200 }]}
                                >
                                  <Input dir="auto" />
                                </Form.Item>
                                <Form.Item
                                  name="aliases"
                                  label={t("speakers.aliases")}
                                  extra={t("speakers.aliasesHint")}
                                >
                                  <Select mode="tags" open={false} tokenSeparators={[",", "，"]} />
                                </Form.Item>
                              </>
                            ) : (
                              <Form.Item
                                name="entity_id"
                                label={t("speakers.entity")}
                                rules={[{ required: true }]}
                              >
                                <EntitySelect ownOnly style={{ width: "100%" }} />
                              </Form.Item>
                            )
                          }
                        </Form.Item>
                      </>
                    )}
                    onSubmit={async (v, key) => {
                      let entityId = v.entity_id as string | undefined;
                      if (v.mode === "new") {
                        // 先在图谱里建人物（同一幂等键：重试时不会重复建），再登记声纹
                        const r = await biz.post<{ entities: { id: string }[] }>(
                          "/graph/changes",
                          {
                            reason: t("speakers.newPersonReason", { speaker: s.label, asset: assetId }),
                            entities: [
                              {
                                ref: "person",
                                type: "person",
                                label: String(v.name).trim(),
                                aliases: ((v.aliases as string[] | undefined) ?? []).map((a) => a.trim()).filter(Boolean),
                                origin: "MANUAL",
                              },
                            ],
                          },
                          key,
                        );
                        entityId = r.entities[0]?.id;
                      }
                      return api.post(
                        "/api/model/voiceprints",
                        {
                          asset_id: assetId,
                          speaker_label: s.label,
                          entity_id: entityId,
                        },
                        { idempotencyKey: key },
                      );
                    }}
                    onDone={() => {
                      void qc.invalidateQueries({ queryKey: ["voiceprints"] });
                      void qc.invalidateQueries({ queryKey: ["asset", assetId] });
                      void message.success({ content: t("speakers.enrolledHint"), duration: 6 });
                    }}
                  />
                </Can>
              </Space>
            ),
          },
        ]}
      />
    </>
  );
}
