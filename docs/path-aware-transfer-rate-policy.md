# 数据集下载带宽

数据集下载使用网络路径提供的带宽。实验环境在阿里云节点通过主机 `tc` 为匹配的 8080 下载流量配置速率。主机规则及部署脚本位于 Topic4 工作区的 `tools/cluster-network/download-shaping`。

应用仍记录传输耗时、文件大小和 SHA-256。主动带宽探测使用独立的 `APP_NETWORK_BANDWIDTH_PROBE_ENABLED` 开关，并避开正在传输业务数据的链路。
