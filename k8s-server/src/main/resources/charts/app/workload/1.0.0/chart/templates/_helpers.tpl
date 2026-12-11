{{- define "app.name" -}}
{{ .Values.app.slug }}-{{ .Values.workload.key }}
{{- end -}}

{{- define "app.labels" -}}
app.kubernetes.io/name: {{ .Values.app.slug | quote }}
app.kubernetes.io/managed-by: k8s-cloud-platform
platform.coding/app: {{ .Values.app.id | quote }}
platform.coding/app-node: {{ .Values.workload.key | quote }}
platform.coding/managed: "true"
{{- end -}}

{{- define "app.selector" -}}
platform.coding/app: {{ .Values.app.id | quote }}
platform.coding/app-node: {{ .Values.workload.key | quote }}
{{- end -}}

{{- define "app.revision" -}}
platform.coding/revision: {{ .Values.app.revision | quote }}
{{- end -}}

{{/* Identifies already-created Pods on retry. Routing, desired scale and release number do not change a Pod. */}}
{{- define "app.gpuTemplateHash" -}}
{{- pick .Values.workload "mode" "image" "imagePullPolicy" "port" "command" "args" "env" "secretEnv" "inlineEnv" "imagePullSecrets" "configFiles" "configHash" "resources" "persistence" "probe" "podAnnotations" "podLabels" "extraEnv" "nodeSelector" "tolerations" "affinity" "extraVolumes" "extraVolumeMounts" "logVolume" | toJson | sha256sum -}}
{{- end -}}
