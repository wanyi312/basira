# 部署文件

说明见 `doc/部署与运维设计.md`，多架构见其中 4.5。

| 路径 | 用途 |
| --- | --- |
| `build-images.sh` | 构建并推送全部镜像（linux/amd64 + linux/arm64） |
| `check-arch.sh` | 检查镜像是否包含要求的架构 |
| `third-party-images.txt` | 第三方镜像清单（交付前固定到摘要） |
| `package-offline.sh` / `import-offline.sh` | 生成离线包中的镜像归档 / 现场导入 Harbor |
| `images/jre-ffmpeg`、`images/jre-fonts`、`images/postgres` | 自建基础镜像 |
| `images/web` | 前端镜像（Dockerfile、nginx 配置） |
| `helm/basira` | 应用 Chart（中间件由各自 Operator 安装） |
| `infra/` | 中间件：`gen-secrets.sh`（随机密码 → Secret）、`postgres.yaml`（CloudNativePG）、`kafka.yaml`（Strimzi）、`stores.yaml`（Redis、Elasticsearch、Neo4j、ClamAV）、`seaweedfs.yaml`（对象存储，代替 MinIO）。验证服务器上的部署记录见《部署与运维设计》4.7 |

## 典型步骤

```bash
# 1. 构建（需要 docker buildx 支持两种平台、JDK 21、已登录仓库；字体先放到 images/jre-fonts/fonts/）
REGISTRY=harbor.example/basira TAG=0.1.0-a1b2c3d deploy/build-images.sh

# 2. 第三方镜像架构检查
deploy/check-arch.sh --list deploy/third-party-images.txt

# 3. 离线包（只交付 ARM 现场时加 PLATFORMS=linux/arm64）
REGISTRY=harbor.example/basira TAG=0.1.0-a1b2c3d deploy/package-offline.sh out/

# 4. 现场导入并安装
TARGET=harbor.customer.local/basira deploy/import-offline.sh out/images
helm upgrade --install basira deploy/helm/basira -n basira-app -f values-<现场>.yaml
```

## 尚未完成（服务器上验证时补充）

- 本地没有 Docker 和 Helm，镜像构建、Chart 渲染还没有实际执行过，需要在服务器上跑一遍 `build-images.sh` 和 `helm template`。
- Flyway 目前在服务启动时执行；设计（O7）要求改为 Helm 升级前的 Job，需要补一个 pre-upgrade Job 模板。
- Ingress、网络策略、KEDA 扩缩容尚未编写。中间件清单已写（`infra/`），已在验证服务器上部署并通过检查。
- 第三方镜像的版本号是编写时的选择，交付前用 `check-arch.sh` 确认并固定摘要。
