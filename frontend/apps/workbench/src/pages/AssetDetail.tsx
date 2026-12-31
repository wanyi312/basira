import { type Row } from "@basira/api";
import { formatBytes } from "@basira/i18n";
import {
  ClassificationTag,
  DateTime,
  MachineTag,
  PageHeader,
  StatusTag,
  useFormat,
} from "@basira/ui";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  Card,
  Col,
  Descriptions,
  Empty,
  List,
  Row as AntRow,
  Select,
  Space,
  Switch,
  Table,
  Tabs,
  Tag,
  Typography,
} from "antd";
import { useEffect, useMemo, useRef, useState } from "react";
import { useTranslation } from "react-i18next";
import { useLocation, useParams, useSearchParams } from "react-router";
import { biz, itemsOf } from "../biz";
import { languageName } from "../analysis/model";
import { JobStatusBar } from "../components/JobStatusBar";
import { AcquisitionPanel, CorrectAssetButton } from "../components/AssetCorrection";
import { SpeakersPanel } from "../components/SpeakersPanel";
import { translationFor, useUiLang } from "../translation";
import { type Speaker, speakerColor, speakerNames } from "../voiceprint";
import { SnippetCheck } from '../components/SnippetCheck';

interface Segment {
  id: string;
  seq: number;
  start_ms?: number | null;
  end_ms?: number | null;
  speaker_label?: string | null;
  text: string;
  language?: string | null;
  translation?: string | null;
  translation_lang?: string | null;
  translations?: Record<string, string> | null;
  model_name?: string;
  model_version?: string;
}

/** 机器结果的处理记录：每个步骤用的提供方、模型、网络（数据服务计算 external）。 */
interface Processing {
  external: boolean;
  steps: {
    step?: string;
    capability?: string;
    provider?: string;
    model?: string;
    network: "INTERNAL" | "EXTERNAL";
  }[];
}

interface Mention {
  id: string;
  segment_id?: string;
  text: string;
  entity_type: string;
  char_start?: number;
  char_end?: number;
  confidence?: number;
}

export function timecode(ms?: number | null): string {
  if (ms == null) return "";
  const s = Math.floor(ms / 1000);
  const h = Math.floor(s / 3600);
  const m = Math.floor((s % 3600) / 60);
  const sec = s % 60;
  return `${h > 0 ? `${h}:` : ""}${String(m).padStart(2, "0")}:${String(sec).padStart(2, "0")}`;
}

/** 在原文中高亮实体提及（按字符位置）。 */
export function markMentions(text: string, mentions: Mention[]) {
  const ms = mentions
    .filter(
      (m) =>
        m.char_start != null &&
        m.char_end != null &&
        m.char_end! > m.char_start! &&
        m.char_end! <= text.length,
    )
    .sort((a, b) => a.char_start! - b.char_start!);
  const out: (string | { m: Mention; text: string })[] = [];
  let pos = 0;
  for (const m of ms) {
    if (m.char_start! < pos) continue;
    out.push(text.slice(pos, m.char_start!));
    out.push({ m, text: text.slice(m.char_start!, m.char_end!) });
    pos = m.char_end!;
  }
  out.push(text.slice(pos));
  return out;
}

/**
 * 素材详情（6.1）：音频播放与转写段同步（点击转写段跳到对应时间），原文和译文并排，实体提及高亮，处理记录。
 * 说话人按编号着色；可以只看某个说话人的发言（转写上方的筛选，或说话人页的“查看发言”）。波形显示尚未实现。
 */
export default function AssetDetail() {
  const { id = "" } = useParams();
  const { t } = useTranslation("wb");
  const uiLang = useUiLang();
  const f = useFormat();
  const asset = useQuery({
    queryKey: ["asset", id],
    queryFn: () => biz.get<Row>(`/assets/${id}`),
  });
  const segs = useQuery({
    queryKey: ["asset", id, "segments"],
    queryFn: () => biz.get<unknown>(`/assets/${id}/segments`),
  });
  const ments = useQuery({
    queryKey: ["asset", id, "mentions"],
    queryFn: () => biz.get<unknown>(`/assets/${id}/mentions`),
  });
  const asserts = useQuery({
    queryKey: ["asset", id, "assertions"],
    queryFn: () => biz.get<unknown>(`/assets/${id}/assertions`),
  });
  const isMedia = useMemo(
    () => /^(audio|video)\//.test(String(asset.data?.mime_type ?? "")),
    [asset.data],
  );
  const media = useQuery({
    queryKey: ["asset", id, "url"],
    queryFn: () => biz.get<{ url: string }>(`/assets/${id}/download-url`),
    enabled: isMedia,
    staleTime: 60_000,
  });
  // 与“说话人”页共用缓存；分析员确认过身份的说话人用实体名称代替 S1、S2 显示
  const spk = useQuery({
    queryKey: ["asset", id, "speakers"],
    queryFn: () => biz.get<Speaker[]>(`/assets/${id}/speakers`),
    enabled: isMedia,
  });
  const names = useMemo(() => speakerNames(spk.data), [spk.data]);
  const nameOf = (label: string) => names.get(label) ?? label;
  const audio = useRef<HTMLAudioElement>(null);
  const [now, setNow] = useState(0);
  const [sideBySide, setSideBySide] = useState(true);
  const [tab, setTab] = useState("text");
  const [speaker, setSpeaker] = useState<string | null>(null);
  // 引用定位（评审 Z41）：问答、起草、属性来源的引用带 ?segment= 或 #seg-，打开时跳到该段并高亮
  const [params] = useSearchParams();
  const { hash } = useLocation();
  const target = params.get("segment") ?? (hash.startsWith("#seg-") ? decodeURIComponent(hash.slice(5)) : null);

  const segments = itemsOf<Segment>(segs.data).sort((a, b) => a.seq - b.seq);
  const targetSeg = target ? segments.find((s) => s.id === target) : undefined;
  useEffect(() => {
    if (!targetSeg) return;
    setTab("text");
    setSpeaker(null);
    // 等列表渲染后再滚动；音频定位到该段开头（不自动播放）
    const timer = window.setTimeout(() => {
      document.getElementById(`seg-${targetSeg.id}`)?.scrollIntoView({ block: "center", behavior: "smooth" });
      if (audio.current && targetSeg.start_ms != null) audio.current.currentTime = targetSeg.start_ms / 1000;
    }, 50);
    return () => window.clearTimeout(timer);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [targetSeg?.id]);
  const speakerLabels = [
    ...new Set(
      segments.map((s) => s.speaker_label).filter((x): x is string => !!x),
    ),
  ];
  const shown = speaker
    ? segments.filter((s) => s.speaker_label === speaker)
    : segments;
  const hasTranslation = segments.some(
    (s) => !!translationFor(s, uiLang, s.language),
  );
  const mentions = itemsOf<Mention>(ments.data);
  const bySeg = useMemo(() => {
    const m = new Map<string, Mention[]>();
    mentions.forEach(
      (x) =>
        x.segment_id &&
        m.set(x.segment_id, [...(m.get(x.segment_id) ?? []), x]),
    );
    return m;
  }, [mentions]);

  if (asset.isError)
    return <Alert type="error" message={t("common:loadFailed")} />;
  const a = asset.data;
  const processing = (a?.processing ?? null) as Processing | null;
  // 新的处理结果带处理记录；旧结果没有记录，不能断定是否经外部模型（显示“未知”）
  const external = processing ? processing.external : false;

  return (
    <>
      <PageHeader
        title={<span dir="auto">{String(a?.title ?? id)}</span>}
        extra={
          <>
            <ClassificationTag value={a?.classification as string} />
            <StatusTag value={a?.status as string} />
            {id && a && (
              <CorrectAssetButton
                assetId={id}
                classification={a.classification as string}
                language={a.language as string | null}
                onDone={() => void asset.refetch()}
              />
            )}
          </>
        }
      />
      <Descriptions size="small" bordered column={{ xs: 1, md: 3 }}>
        <Descriptions.Item label="ID">
          <bdi>{id}</bdi>
        </Descriptions.Item>
        <Descriptions.Item label={t("search.sourceType")}>
          {String(a?.source_type ?? "")}
        </Descriptions.Item>
        <Descriptions.Item label={t("search.language")}>
          {String(a?.language ?? "")}
        </Descriptions.Item>
        <Descriptions.Item label={t("search.captured")}>
          <DateTime value={a?.captured_at as string} />
          {(a?.metadata as { captured_at_unknown?: boolean } | undefined)?.captured_at_unknown === true && (
            <Tag style={{ marginInlineStart: 8 }} title={t("upload.capturedAtUnknownHint")}>{t("upload.capturedAtUnknown")}</Tag>
          )}
        </Descriptions.Item>
        <Descriptions.Item label={t("upload.size")}>
          {a?.size_bytes ? formatBytes(Number(a.size_bytes)) : ""}
        </Descriptions.Item>
        <Descriptions.Item label={t("asset.mime")}>
          <bdi>{String(a?.mime_type ?? "")}</bdi>
        </Descriptions.Item>
      </Descriptions>
      {id && <JobStatusBar assetId={id} onChanged={() => void asset.refetch()} />}

      {isMedia && media.data?.url && (
        <Card size="small" style={{ marginBlockStart: 16 }}>
          <audio
            ref={audio}
            controls
            src={media.data.url}
            style={{ width: "100%" }}
            dir="ltr"
            onTimeUpdate={(e) =>
              setNow((e.target as HTMLAudioElement).currentTime * 1000)
            }
          />
        </Card>
      )}

      {target && segs.isSuccess && !targetSeg && (
        <Alert type="warning" showIcon style={{ marginBlockEnd: 12 }} message={t("asset.citedSegmentGone")} />
      )}
      <Tabs
        style={{ marginBlockStart: 16 }}
        activeKey={tab}
        onChange={setTab}
        items={[
          {
            key: "text",
            label: t("asset.transcript"),
            children: (
              <>
                <Space style={{ marginBlockEnd: 8 }} wrap>
                  <Switch checked={sideBySide} onChange={setSideBySide} />
                  {t("asset.sideBySide")}
                  {segments.length > 0 && (
                    <MachineTag
                      model={segments[0].model_name}
                      external={external}
                    />
                  )}
                  {sideBySide && hasTranslation && (
                    <Tag color="cyan">
                      {t("asset.mt", { lang: languageName(uiLang, uiLang) })}
                    </Tag>
                  )}
                  {speakerLabels.length > 0 && (
                    <Select
                      allowClear
                      size="small"
                      style={{ minWidth: 150 }}
                      value={speaker ?? undefined}
                      onChange={(v) => setSpeaker(v ?? null)}
                      placeholder={t("asset.allSpeakers")}
                      aria-label={t("asset.filterSpeaker")}
                      options={speakerLabels.map((l) => ({
                        value: l,
                        label: (
                          <Tag color={speakerColor(l)}>
                            {names.has(l) ? `${nameOf(l)}（${l}）` : l}
                          </Tag>
                        ),
                      }))}
                    />
                  )}
                </Space>
                {segments.length === 0 ? (
                  <Empty description={t("asset.noSegments")} />
                ) : (
                  <List
                    size="small"
                    dataSource={shown}
                    renderItem={(s) => {
                      const active =
                        s.start_ms != null &&
                        s.end_ms != null &&
                        now >= s.start_ms &&
                        now < s.end_ms;
                      return (
                        <List.Item
                          id={`seg-${s.id}`}
                          className={s.id === target ? "basira-seg-cited" : undefined}
                          aria-current={s.id === target ? "location" : undefined}
                          style={{
                            background: active
                              ? "var(--basira-active-bg)"
                              : s.id === target
                                ? "var(--basira-cited-bg, rgba(250, 173, 20, 0.15))"
                                : undefined,
                            cursor: s.start_ms != null ? "pointer" : undefined,
                          }}
                          onClick={() => {
                            if (audio.current && s.start_ms != null) {
                              audio.current.currentTime = s.start_ms / 1000;
                              void audio.current.play();
                            }
                          }}
                        >
                          <AntRow gutter={16} style={{ width: "100%" }}>
                            <Col flex={speakerLabels.length ? "0 0 160px" : "80px"} dir="ltr">
                              <Typography.Text type="secondary">
                                {timecode(s.start_ms)}
                              </Typography.Text>
                              {s.speaker_label && (
                                <Tag
                                  color={speakerColor(s.speaker_label)}
                                  style={{
                                    marginInlineStart: 4,
                                    cursor: "pointer",
                                    maxWidth: 100,
                                    overflow: "hidden",
                                    textOverflow: "ellipsis",
                                    verticalAlign: "middle",
                                  }}
                                  title={
                                    names.has(s.speaker_label)
                                      ? t("asset.confirmedSpeaker", { label: s.speaker_label })
                                      : t("asset.filterSpeaker")
                                  }
                                  onClick={(e) => {
                                    e.stopPropagation();
                                    setSpeaker(
                                      speaker === s.speaker_label
                                        ? null
                                        : (s.speaker_label ?? null),
                                    );
                                  }}
                                >
                                  {nameOf(s.speaker_label)}
                                </Tag>
                              )}
                            </Col>
                            <Col flex="1" dir="auto">
                              {markMentions(s.text, bySeg.get(s.id) ?? []).map(
                                (p, i) =>
                                  typeof p === "string" ? (
                                    <span key={i}>{p}</span>
                                  ) : (
                                    <mark
                                      key={i}
                                      title={p.m.entity_type}
                                      style={{
                                        background: "var(--basira-mark-bg)",
                                        color: "var(--basira-mark-fg)",
                                      }}
                                    >
                                      {p.text}
                                    </mark>
                                  ),
                              )}
                            </Col>
                            {sideBySide &&
                              translationFor(s, uiLang, s.language) && (
                                <Col
                                  flex="1"
                                  dir="auto"
                                  lang={uiLang}
                                  style={{ color: "var(--basira-text-muted)" }}
                                >
                                  {translationFor(s, uiLang, s.language)}
                                </Col>
                              )}
                          </AntRow>
                        </List.Item>
                      );
                    }}
                  />
                )}
              </>
            ),
          },
          ...(String(asset.data?.mime_type ?? "").startsWith("audio/")
            ? [
                {
                  key: "speakers",
                  label: t("speakers.tab"),
                  children: (
                    <SpeakersPanel
                      assetId={id as string}
                      onShowLines={(label) => {
                        setSpeaker(label);
                        setTab("text");
                      }}
                    />
                  ),
                },
              ]
            : []),
          {
            key: "mentions",
            label: t("asset.mentions", { count: mentions.length }),
            children: (
              <Table<Mention>
                size="small"
                rowKey="id"
                dataSource={mentions}
                columns={[
                  {
                    title: t("asset.mention"),
                    render: (_, m) => <span dir="auto">{m.text}</span>,
                  },
                  { title: t("common:field.type"), dataIndex: "entity_type" },
                  {
                    title: t("asset.confidence"),
                    render: (_, m) => f.number(m.confidence, 2),
                  },
                ]}
              />
            ),
          },
          {
            key: "assertions",
            label: t("asset.assertions"),
            children: (
              <Table<Row>
                size="small"
                rowKey={(r) => String(r.id)}
                dataSource={itemsOf<Row>(asserts.data)}
                columns={[
                  { title: t("common:field.type"), dataIndex: "relation_type" },
                  {
                    title: t("asset.snippet"),
                    render: (_, r) => (
                      <span dir="auto">{String(r.snippet ?? "")}<SnippetCheck verified={r.snippet_verified} /></span>
                    ),
                  },
                  {
                    title: t("asset.confidence"),
                    render: (_, r) => f.number(r.confidence as number, 2),
                  },
                ]}
              />
            ),
          },
          {
            key: "acquisitions",
            label: t("asset.acq.tab"),
            children: id ? <AcquisitionPanel assetId={id} /> : null,
          },
          {
            key: "meta",
            label: t("asset.processing"),
            children: (
              <>
                <Descriptions size="small" column={1} bordered>
                  <Descriptions.Item label={t("asset.model")}>
                    <bdi>
                      {segments[0]
                        ? `${segments[0].model_name ?? ""} ${segments[0].model_version ?? ""}`
                        : "—"}
                    </bdi>
                  </Descriptions.Item>
                  <Descriptions.Item label={t("asset.external")}>
                    {!processing ? (
                      <Typography.Text type="secondary">
                        {t("asset.externalUnknown")}
                      </Typography.Text>
                    ) : external ? (
                      <Tag color="orange">{t("common:yes")}</Tag>
                    ) : (
                      t("common:no")
                    )}
                  </Descriptions.Item>
                  <Descriptions.Item label={t("asset.ingested")}>
                    <DateTime value={a?.ingested_at as string} />
                  </Descriptions.Item>
                </Descriptions>
                {processing ? (
                  <Table
                    style={{ marginBlockStart: 12 }}
                    size="small"
                    pagination={false}
                    rowKey={(r, i) => `${r.step ?? ""}-${i}`}
                    dataSource={processing.steps}
                    columns={[
                      {
                        title: t("asset.step"),
                        render: (_, r) =>
                          t(`asset.stepNames.${r.step}`, {
                            defaultValue: r.step ?? "",
                          }),
                      },
                      {
                        title: t("asset.provider"),
                        render: (_, r) => <bdi>{r.provider ?? "—"}</bdi>,
                      },
                      {
                        title: t("asset.model"),
                        render: (_, r) => <bdi>{r.model ?? "—"}</bdi>,
                      },
                      {
                        title: t("asset.network"),
                        render: (_, r) =>
                          r.network === "EXTERNAL" ? (
                            <Tag color="orange">
                              {t("asset.networkExternal")}
                            </Tag>
                          ) : (
                            <Tag>{t("asset.networkInternal")}</Tag>
                          ),
                      },
                    ]}
                  />
                ) : (
                  segments.length > 0 && (
                    <Typography.Paragraph
                      type="secondary"
                      style={{ marginBlockStart: 12 }}
                    >
                      {t("asset.noProcessing")}
                    </Typography.Paragraph>
                  )
                )}
              </>
            ),
          },
        ]}
      />
    </>
  );
}
