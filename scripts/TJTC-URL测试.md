# TJTC 1.1.1.37–1.1.1.42 的 HTTP 测试入口

在 `data-discovery` 仓库目录使用 Python 3.6 或更新版本。将 `TOPIC4_API_URL` 设置为平台的根 URL，也可以在每条命令上使用 `--base-url`。部署启用了直接登录时，脚本自动获取会话。其他部署通过环境变量 `TOPIC4_TOKEN` 提供管理员会话令牌。测试证据目录不会保存会话令牌。

```bash
export TOPIC4_API_URL='http://10.15.16.40:30482'
python3 -B scripts/tjtc-run.py 37
python3 -B scripts/tjtc-run.py 38 --runtime-image-id 8
python3 -B scripts/tjtc-run.py 39 --runtime-image-id 8
python3 -B scripts/tjtc-run.py 40 --runtime-image-id 4
python3 -B scripts/tjtc-run.py 41 --runtime-image-id 4
python3 -B scripts/tjtc-run.py 42 --runtime-image-id 4
```

| 编号 | 执行内容 |
|---|---|
| 37 | 记录 T0、节点和逻辑链路，核对 12 个数据集的名称、大小、副本位置及相关节点连通性。 |
| 38 | 提交 UCI HIGGS 集中式计算，核对 `cluster-hz-1 → master-40` 和实际执行、输入校验证据。 |
| 39 | 提交 UCI HIGGS 原位计算，核对从杭州副本读取和实际执行节点。保留候选节点评估及调度事件。用 `--in-place-target cluster-sh-1` 复现文档预期节点。 |
| 40 | 仅对 Tiny ImageNet 提交双模式任务，观察任务读取产生的温度变化和达到阈值后的迁移方案。 |
| 41 | 在 `owner-a` 身份下提交未授权任务并核对 403 和对应审计，申请 60 分钟授权后重新提交，验证两种模式完成。 |
| 42 | 串行运行 1 轮 nlpcc2013 和 6 轮 catdog（单次加五轮重复）。每轮都提交一个双模式任务，核对源、目标、大小和 SHA-256，以有效耗时 T1/T2 逐轮判断是否严格大于 1.2。后端返回给页面的耗时与加速比及其差值保留在证据中。 |

用例 40 的默认命令会创建 Tiny ImageNet 计算任务，记录温度变化并保存该数据集的迁移预览。预览中的其他条目不影响用例判定。可选的迁移验证仅在全局计划只有一条 Tiny ImageNet 迁移项时提交，衰减观察读取平台定时更新后的值。例如按记录中的 6 小时 42 分 32 秒执行：

```bash
python3 -B scripts/tjtc-run.py 40 --runtime-image-id 4 --apply-migration --decay-seconds 24152
```

执行前核对预览中的迁移项只有 Tiny ImageNet，并且方向为 `cluster-hz-1 → master-141`。完成后验证副本位置、同一原位计算节点的路径时延和无新增访问时的衰减。温度下限与半衰期默认取 10 和 24 小时，可用 `--heat-floor` 和 `--heat-half-life` 匹配测试部署。用例 40 会改变副本位置，复测 37 或 40 前应恢复文档指定的初始布局。

用例 41 默认使用管理员身份切换接口，也可通过 `TOPIC4_LIMITED_TOKEN` 提供受限用户令牌。重复执行时，等待上次授权到期，或通过 `--limited-user` 指定尚未获授权的受限测试用户。

示例使用 ZJ 历史验收任务的镜像编号，UCI HIGGS 为 8，其余为 4。其他部署应使用对应的镜像编号。省略参数时使用数据集绑定的默认镜像。可通过 `--runtime-image-id` 和 `--resources '{"cpu":2,"memoryGi":2}'` 指定测试配置。`--output` 指定新建的证据目录，默认按用例编号和运行标识命名。`--timeout` 设置单个任务或迁移计划的轮询上限，默认 7200 秒。退出码 0 表示通过，1 表示缺少前置条件、调用失败或判定失败，2 表示用例 40 的可选迁移已验证，尚未观察衰减。任务提交记录会立即写入证据目录，超时后可用其中的任务 ID 继续查询。

测试期间保持网络、缓存及数据布局一致。执行入口只调用平台 HTTP API，可在能访问该 URL 的机器上运行。

若本机无法访问内网地址，可以在单独的终端打开转发，然后把平台 URL 设置为 `http://127.0.0.1:38482`：

```bash
ssh -N -L 127.0.0.1:38482:10.15.16.40:30482 ZJ
```

## 复现用例 39 的中心节点 CPU 不足情形

从能访问后端 URL 和 Kubernetes API 的机器运行。下例由本机通过 `ssh ZJ` 执行 `kubectl`。在 ZJ 上运行时可省略 `--kube-ssh ZJ`。平台 URL 和 Kubernetes 须指向同一个测试集群。

```bash
# 读取当前资源并请求 Kubernetes 服务端校验清单。
python3 -B scripts/tjtc-run.py 39 --kube-ssh ZJ --reservation-dry-run

# 预留中心 CPU，提交原位计算并等待结果。
python3 -B scripts/tjtc-run.py 39 --kube-ssh ZJ --reserve-center
```

执行模式会确认 Topic4 没有未完成任务，然后动态计算 `master-40`、`master-215` 上的 CPU 预留量，各留约 25 毫核。临时 Pod 使用非抢占 PriorityClass，默认取 ZJ 的 `topic4-rc-47-48`，可用 `--reservation-priority-class` 指定其他非抢占类。所需 Kubernetes 权限包括读取节点、全局 Pod 和 PriorityClass，以及在 `topic4-1` 创建、查询和删除本轮 Pod。

两台中心节点剩余 CPU 均低于 2 核后，脚本通过 HTTP 提交 UCI HIGGS 任务，默认使用镜像 8、2 核和 2 GiB 内存。确认作业实际绑定到 `cluster-sh-1` 后立即释放 Pod，继续轮询计算结果。创建失败、绑定超时或脚本收到中断信号时也会清理本轮 Pod。若进程被强制杀死或无法连接 Kubernetes，Pod 的 900 秒运行期限会终止资源占用。证据目录保存预留前后的 CPU、Pod 清单、作业绑定和释放记录。
