{{- define "basira.image" -}}
{{- printf "%s/%s:%s" .root.Values.global.imageRegistry .image (.tag | default .root.Values.global.tag) -}}
{{- end -}}

{{/* 节点架构：部署单元的 arch 优先，其次 global.arch；为空时不限制（多架构镜像，按节点架构拉取） */}}
{{- define "basira.nodeSelector" -}}
{{- $arch := .unit.arch | default .root.Values.global.arch -}}
{{- if $arch }}
{{- if not (has $arch (list "amd64" "arm64")) }}{{ fail (printf "arch must be amd64 or arm64, got %s" $arch) }}{{ end }}
nodeSelector:
  kubernetes.io/arch: {{ $arch }}
{{- end }}
{{- end -}}

{{- define "basira.labels" -}}
app.kubernetes.io/name: {{ .name }}
app.kubernetes.io/part-of: basira
app.kubernetes.io/instance: {{ .root.Release.Name }}
{{- end -}}
