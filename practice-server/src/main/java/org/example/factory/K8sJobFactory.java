package org.example.factory;

import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.batch.v1.Job;
import io.fabric8.kubernetes.api.model.batch.v1.JobBuilder;
import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.DefaultKubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import lombok.extern.slf4j.Slf4j;
import org.example.entity.NodeManagement;
import org.example.entity.RuntimeImage;
import org.example.service.DataTransferAddressResolver;
import org.example.service.DataTransferRateLimitService;
import org.example.service.JobResourceDemand;
import org.example.service.NodeResourceService;
import org.example.service.NodeResourceLedger;
import org.example.service.NetworkTopologyService;
import org.example.mapper.NodeManagementMapper;
import org.example.service.NodeAvailabilityService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.util.UriUtils;
import org.yaml.snakeyaml.Yaml;

import javax.annotation.PostConstruct;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

@Component
@Slf4j
public class K8sJobFactory {

    private final Map<String, KubernetesClient> clusterClients = new ConcurrentHashMap<>();
    private final String kubeconfigPath;
    private final NodeManagementMapper nodeManagementMapper;
    private final NetworkTopologyService networkTopologyService;
    private final String clusterDomain;
    private final String initContainerImage;
    private final String mainContainerImage;
    private final String discoveryService;
    private final String discoveryNamespace;
    private final int discoveryPort;
    private final String wgetLimitRate;
    private final NodeAvailabilityService nodeAvailabilityService;
    private final DataTransferAddressResolver transferAddresses;
    private final DataTransferRateLimitService rateLimitConfigurations;

    /** 路径级限速规则，格式见 {@link PathRateLimits}；init() 时解析。 */
    @Value("${dispatch.job.curl.limit-rate.paths:}")
    private String limitRatePaths;
    private PathRateLimits pathRateLimits = PathRateLimits.parse(null);

    @Value("${dispatch.job.curl.limit-rate.host-shaped-sources:}")
    private String hostShapedSourceNames;
    private Set<String> hostShapedSources = Collections.emptySet();

    @Value("${dispatch.scheduler.weight.cpuFreePct:0.5}")
    private double weightCpuFreePct;

    @Value("${dispatch.scheduler.weight.memFreePct:0.4}")
    private double weightMemFreePct;

    @Value("${dispatch.scheduler.weight.sameClusterBonus:1.0}")
    private double sameClusterBonus;

    @Value("${dispatch.scheduler.weight.crossClusterPenalty:0.5}")
    private double crossClusterPenalty;

    @Value("${dispatch.scheduler.weight.datasetPenalty:0.0}")
    private double datasetPenalty;

    /** 数据亲和性加分：候选节点 = 数据所在源节点时额外加分，确保亲和性调度稳定选中源节点 */
    @Value("${dispatch.scheduler.weight.dataAffinityBonus:5.0}")
    private double dataAffinityBonus;

    /** 网络延迟惩罚权重：延迟越高的节点评分越低，促使亲和性调度优先选择距数据更近的节点 */
    @Value("${dispatch.scheduler.weight.networkLatency:0.3}")
    private double weightNetworkLatency;

    /** 延迟归一化参考值（ms），超过此值时惩罚权值=1.0 */
    @Value("${dispatch.scheduler.networkLatency.refMs:20.0}")
    private double networkLatencyRefMs;

    /** 带宽评分权重：带宽越高的节点评分越高，促使调度器优先选择高带宽链路 */
    @Value("${dispatch.scheduler.weight.bandwidth:0.3}")
    private double weightBandwidth;

    /** 带宽归一化参考值（Mbps），等于当前拓扑中最大边带宽 */
    @Value("${dispatch.scheduler.bandwidth.refMbps:10.0}")
    private double bandwidthRefMbps;

    @Value("${dispatch.scheduler.threshold.cpuHeadroom:0.1}")
    private double cpuHeadroom;

    @Value("${dispatch.scheduler.threshold.memHeadroom:0.1}")
    private double memHeadroom;

    @Value("${dispatch.job.curl.connect-timeout-seconds:5}")
    private int curlConnectTimeoutSeconds;

    @Value("${dispatch.job.curl.max-time-seconds:2700}")
    private int curlMaxTimeSeconds;

    @Value("${dispatch.job.curl.retry-count:3}")
    private int curlRetryCount;

    @Value("${dispatch.job.curl.retry-delay-seconds:2}")
    private int curlRetryDelaySeconds;

    @Value("${dispatch.job.curl.speed-limit-bytes:1024}")
    private int curlSpeedLimitBytes;

    @Value("${dispatch.job.curl.speed-time-seconds:30}")
    private int curlSpeedTimeSeconds;

    @Value("${dispatch.job.active-deadline-seconds:1800}")
    private long jobActiveDeadlineSeconds;

    @Value("${dispatch.job.ttl-seconds-after-finished:300}")
    private int jobTtlSecondsAfterFinished;

    private int nEpochs;

    // <-- 这里是 CandidateNode 的定义，已添加回来
    private static class CandidateNode {
        private final String name;
        private final String clusterId;
        private final double maxCpu;
        private final double maxMemGi;
        private final double cpuFree;
        private final double memFreeGi;
        private final int datasetCount;
        private final double latencyMs;    // 数据源节点到本节点的网络延迟(ms)，0=未知
        private final double bandwidthMbps; // 数据源节点到本节点的带宽，0=未知
        public CandidateNode(String name, String clusterId, double maxCpu, double maxMemGi, double cpuFree, double memFreeGi, int datasetCount, double latencyMs, double bandwidthMbps) {
            this.name = name; this.clusterId = clusterId; this.maxCpu = maxCpu; this.maxMemGi = maxMemGi; this.cpuFree = cpuFree; this.memFreeGi = memFreeGi; this.datasetCount = datasetCount; this.latencyMs = latencyMs; this.bandwidthMbps = bandwidthMbps;
        }
        public String getName() { return name; }
        public String getClusterId() { return clusterId; }
        public double getMaxCpu() { return maxCpu; }
        public double getMaxMemGi() { return maxMemGi; }
        public double getCpuFree() { return cpuFree; }
        public double getMemFreeGi() { return memFreeGi; }
        public int getDatasetCount() { return datasetCount; }
        public double getLatencyMs() { return latencyMs; }
        public double getBandwidthMbps() { return bandwidthMbps; }
    }
    // <-- CandidateNode 定义结束

    /** 测试与兼容构造器：不配置同站点内网地址，所有传输都使用 internal_ip。 */
    public K8sJobFactory(String kubeconfigPath, NodeManagementMapper nodeManagementMapper,
                         String clusterDomain, String initContainerImage, String mainContainerImage,
                         String discoveryService, String discoveryNamespace, int discoveryPort,
                         String wgetLimitRate, int nEpochs, NetworkTopologyService networkTopologyService,
                         NodeAvailabilityService nodeAvailabilityService) {
        this(kubeconfigPath, nodeManagementMapper, clusterDomain, initContainerImage, mainContainerImage,
                discoveryService, discoveryNamespace, discoveryPort, wgetLimitRate, nEpochs,
                networkTopologyService, nodeAvailabilityService, new DataTransferAddressResolver(""), null);
    }

    /** 测试与兼容构造器：允许显式指定同站点数据传输地址规则。 */
    public K8sJobFactory(String kubeconfigPath, NodeManagementMapper nodeManagementMapper,
                         String clusterDomain, String initContainerImage, String mainContainerImage,
                         String discoveryService, String discoveryNamespace, int discoveryPort,
                         String wgetLimitRate, int nEpochs, NetworkTopologyService networkTopologyService,
                         NodeAvailabilityService nodeAvailabilityService,
                         DataTransferAddressResolver transferAddresses) {
        this(kubeconfigPath, nodeManagementMapper, clusterDomain, initContainerImage, mainContainerImage,
                discoveryService, discoveryNamespace, discoveryPort, wgetLimitRate, nEpochs,
                networkTopologyService, nodeAvailabilityService, transferAddresses, null);
    }

    @Autowired
    public K8sJobFactory(
            @Value("${dispatch.kubeconfig.path:C:/Users/xuty/.kube/config}") String kubeconfigPath,
            NodeManagementMapper nodeManagementMapper,
            @Value("${dispatch.cluster.domain:cluster.local}") String clusterDomain,
            @Value("${dispatch.job.image.init:busybox:1.35}") String initContainerImage,
            @Value("${dispatch.job.image.main:python:3.9-slim}") String mainContainerImage,
            @Value("${dispatch.data-discovery.service:data-discovery-svc}") String discoveryService,
            @Value("${dispatch.data-discovery.namespace:default}") String discoveryNamespace,
            @Value("${dispatch.data-discovery.port:8080}") int discoveryPort,
            @Value("${dispatch.job.curl.limit-rate.default:}") String wgetLimitRate,
            @Value("${dispatch.training.n-epochs:15}") int nEpochs,
            NetworkTopologyService networkTopologyService,
            NodeAvailabilityService nodeAvailabilityService,
            DataTransferAddressResolver transferAddresses,
            DataTransferRateLimitService rateLimitConfigurations
    ) {
        this.kubeconfigPath = kubeconfigPath;
        this.nodeManagementMapper = nodeManagementMapper;
        this.networkTopologyService = networkTopologyService;
        this.clusterDomain = clusterDomain;
        this.initContainerImage = initContainerImage;
        this.mainContainerImage = mainContainerImage;
        this.discoveryService = discoveryService;
        this.discoveryNamespace = discoveryNamespace;
        this.discoveryPort = discoveryPort;
        this.wgetLimitRate = wgetLimitRate;
        this.nEpochs = nEpochs;
        this.nodeAvailabilityService = nodeAvailabilityService;
        this.transferAddresses = transferAddresses;
        this.rateLimitConfigurations = rateLimitConfigurations;
    }

    @PostConstruct
    public void init() {
        pathRateLimits = PathRateLimits.parse(limitRatePaths);
        hostShapedSources = Arrays.stream(hostShapedSourceNames == null ? new String[0] : hostShapedSourceNames.split(","))
                .map(String::trim)
                .filter(name -> !name.isEmpty())
                .collect(Collectors.toSet());
        log.debug("传输配置: default='{}', paths='{}'", wgetLimitRate, pathRateLimits);
        // --- 优先尝试 In-Cluster 配置（仅当检测到 K8s 环境变量时） ---
        boolean inClusterEnv = System.getenv("KUBERNETES_SERVICE_HOST") != null;
        if (inClusterEnv) {
            try {
                KubernetesClient inClusterClient = new DefaultKubernetesClient();
                String inClusterContextName;
                try {
                    inClusterContextName = inClusterClient.getConfiguration().getCurrentContext().getName();
                } catch (Exception e) {
                    inClusterContextName = "in-cluster-default";
                }
                clusterClients.put(inClusterContextName, inClusterClient);
                log.info("K8sJobFactory 成功初始化 In-Cluster 客户端 ({})。", inClusterContextName);
            } catch (KubernetesClientException e) {
                log.warn("K8sJobFactory 无法初始化 In-Cluster 客户端（{}），将尝试加载外部 kubeconfig 文件。", e.getMessage());
            } catch (Exception e) {
                log.error("K8sJobFactory 尝试初始化 In-Cluster 客户端时发生未知错误，将尝试加载外部 kubeconfig 文件。", e);
            }
        } else {
            log.info("未检测到 K8s In-Cluster 环境变量，跳过 In-Cluster，直接加载外部 kubeconfig。");
        }

        // --- 回退到加载外部 kubeconfig 文件 ---
        if (clusterClients.isEmpty()) {
            log.info("回退：尝试从外部文件加载 kubeconfig: {}", kubeconfigPath);
            try (InputStream is = new FileInputStream(kubeconfigPath)) {
                Yaml yaml = new Yaml();
                Map<String, Object> kubeconfig = yaml.load(is);
                List<Map<String, Object>> contexts = (List<Map<String, Object>>) kubeconfig.get("contexts");

                if (contexts == null || contexts.isEmpty()) {
                    log.warn("外部 kubeconfig 文件中没有找到任何 contexts。");
                    return;
                }

                for (Map<String, Object> contextMeta : contexts) {
                    String contextName = (String) contextMeta.get("name");
                    try {
                        Config config = Config.fromKubeconfig(null, yaml.dump(kubeconfig), contextName);
                        KubernetesClient client = new DefaultKubernetesClient(config);
                        clusterClients.put(contextName, client);
                        log.info("成功初始化并添加集群'{}'的Kubernetes客户端。", contextName);
                    } catch (Exception e) {
                        log.error("初始化集群 '{}' 的客户端时失败。", contextName, e);
                    }
                }
                log.info("K8sJobFactory 从外部文件初始化完成，共管理 {} 个集群的客户端。", clusterClients.size());
            } catch (FileNotFoundException e) {
                log.error("外部 Kubeconfig 文件未找到: {}。确保路径正确或已部署在K8s集群中。", kubeconfigPath, e);
            } catch (Exception e) {
                log.error("加载和解析外部 Kubeconfig 时发生错误。", e);
            }
        }

        if (clusterClients.isEmpty()) {
            log.error("K8sJobFactory 初始化失败：既无法使用 In-Cluster 认证，也无法加载外部 kubeconfig 文件。没有可用的 Kubernetes 客户端。");
        }
    }

    public JobCreationResult createDataProcessingJob(String jobName,
                                                     String sourceNodeName,
                                                     String dataFileName,
                                                     String dataFilePath,
                                                     String overrideTargetNode,
                                                     String excludedTargetNode,
                                                     Double cpuRequest,
                                                     Double memoryRequest) {

        return createDataProcessingJob(jobName, sourceNodeName, dataFileName, dataFilePath,
                overrideTargetNode, excludedTargetNode, cpuRequest, memoryRequest, null, null, null);
    }

    public JobCreationResult createDataProcessingJob(String jobName,
                                                     String sourceNodeName,
                                                     String dataFileName,
                                                     String dataFilePath,
                                                     String overrideTargetNode,
                                                     String excludedTargetNode,
                                                     Double cpuRequest,
                                                     Double memoryRequest,
                                                     Double gpuRequest,
                                                     RuntimeImage runtimeImage) {
        return createDataProcessingJob(jobName, sourceNodeName, dataFileName, dataFilePath,
                overrideTargetNode, excludedTargetNode, cpuRequest, memoryRequest,
                gpuRequest, runtimeImage, null);
    }

    public JobCreationResult createDataProcessingJob(String jobName,
                                                     String sourceNodeName,
                                                     String dataFileName,
                                                     String dataFilePath,
                                                     String overrideTargetNode,
                                                     String excludedTargetNode,
                                                     Double cpuRequest,
                                                     Double memoryRequest,
                                                     Double gpuRequest,
                                                     RuntimeImage runtimeImage,
                                                     String datasetAccessToken) {
        return createDataProcessingJob(jobName, sourceNodeName, dataFileName, dataFilePath,
                overrideTargetNode, excludedTargetNode, cpuRequest, memoryRequest,
                gpuRequest, runtimeImage, datasetAccessToken, null);
    }

    public JobCreationResult createDataProcessingJob(String jobName, String sourceNodeName,
                                                     String dataFileName, String dataFilePath,
                                                     String overrideTargetNode, String excludedTargetNode,
                                                     Double cpuRequest, Double memoryRequest, Double gpuRequest,
                                                     RuntimeImage runtimeImage, String datasetAccessToken,
                                                     String comparisonNode) {
        return createDataProcessingJob(jobName, sourceNodeName, dataFileName, dataFilePath,
                overrideTargetNode, excludedTargetNode, cpuRequest, memoryRequest, gpuRequest,
                runtimeImage, datasetAccessToken, comparisonNode, JobResourceDemand.DEFAULT_EPHEMERAL_STORAGE_GI);
    }

    /** Explicit storage request must match the admission coordinator's Pod demand. */
    public JobCreationResult createDataProcessingJob(String jobName, String sourceNodeName,
                                                     String dataFileName, String dataFilePath,
                                                     String overrideTargetNode, String excludedTargetNode,
                                                     Double cpuRequest, Double memoryRequest, Double gpuRequest,
                                                     RuntimeImage runtimeImage, String datasetAccessToken,
                                                     String comparisonNode, Double ephemeralStorageGi) {

        // 未显式传入 runtimeImage 时，不再按数据集文件名猜测训练配置（旧的 training_profile
        // 关键字匹配已随注册中心的 RuntimeImage 体系下线），一律用固定的通用默认值。
        Double requestedGpu = gpuRequest != null ? gpuRequest
                : (runtimeImage != null ? runtimeImage.getDefaultGpu() : null);
        JobResourceDemand demand = JobResourceDemand.of(cpuRequest, memoryRequest, requestedGpu, ephemeralStorageGi);
        double effectiveCpu = demand.getCpu();
        double effectiveMem = demand.getMemoryGi();
        double effectiveGpu = demand.getGpu();
        String storageQuantity = demand.getEphemeralStorageGi() + "Gi";
        String selectedMainImage = runtimeImage != null
                ? immutableImageRef(runtimeImage.getImageRef(), runtimeImage.getResolvedDigest())
                : mainContainerImage;
        String selectedEntrypoint = "/app/train.py";
        String selectedDataPath = renderDataPath(runtimeImage != null ? runtimeImage.getDataPathTemplate() : null, dataFileName);
        String selectedTaskType = runtimeImage != null ? runtimeImage.getTaskType() : "default";
        String selectedModelType = runtimeImage != null ? runtimeImage.getModelType() : "default";
        List<String> selectedCommand = runtimeImage != null && runtimeImage.getCommand() != null
                && !runtimeImage.getCommand().isEmpty()
                ? renderArguments(runtimeImage.getCommand(), dataFileName, selectedDataPath)
                : Arrays.asList("python", selectedEntrypoint);
        List<String> selectedArgs = runtimeImage != null
                ? renderArguments(runtimeImage.getArgsTemplate(), dataFileName, selectedDataPath)
                : Collections.emptyList();

        NodeManagement sourceNodeInfo = nodeManagementMapper.getNodeByName(sourceNodeName);
        if (sourceNodeInfo == null) {
            throw new IllegalStateException("在数据库中找不到源节点信息: " + sourceNodeName);
        }
        String sourceClusterId = sourceNodeInfo.getCluster();

        String overrideTargetClusterId = null;
        if (overrideTargetNode != null && !overrideTargetNode.isEmpty()) {
            NodeManagement targetNodeInfo = nodeManagementMapper.getNodeByName(overrideTargetNode);
            if (targetNodeInfo == null) {
                throw new IllegalStateException("在数据库中找不到目标节点信息: " + overrideTargetNode);
            }
            if (!nodeAvailabilityService.isSchedulable(targetNodeInfo)) {
                throw new IllegalStateException("目标节点当前不可用于调度: " + overrideTargetNode);
            }
            // An explicit target is not bound to the logical topology: the transfer itself
            // goes over the node addresses (VPC within a site, otherwise via the hub).
            overrideTargetClusterId = targetNodeInfo.getCluster();
        }

        if (clusterClients.isEmpty()) {
            throw new IllegalStateException("没有任何可用的Kubernetes集群客户端，无法调度Job。");
        }

        // 若 DB 中 cluster 字段为空、或与 clusterClients 中的 key 不匹配，单集群环境下自动回退到唯一可用客户端的 key
        String fallbackClusterId = clusterClients.size() == 1 ? clusterClients.keySet().iterator().next() : null;
        if ((sourceClusterId == null || sourceClusterId.isEmpty() || !clusterClients.containsKey(sourceClusterId)) && fallbackClusterId != null) {
            sourceClusterId = fallbackClusterId;
        }
        if (overrideTargetNode != null && !overrideTargetNode.isEmpty() && fallbackClusterId != null
                && (overrideTargetClusterId == null || overrideTargetClusterId.isEmpty() || !clusterClients.containsKey(overrideTargetClusterId))) {
            overrideTargetClusterId = fallbackClusterId;
        }

        CandidateNode bestNode;
        if (overrideTargetNode != null && !overrideTargetNode.isEmpty() && overrideTargetClusterId != null && !overrideTargetClusterId.isEmpty()) {
            log.info("JOB_TARGET_ASSIGNED 按已确定的调度结果创建 Job: jobName={} cluster={} targetNode={}",
                    jobName, overrideTargetClusterId, overrideTargetNode);
            bestNode = new CandidateNode(overrideTargetNode, overrideTargetClusterId, 0.0, 0.0, 0.0, 0.0, 0, 0.0, 0.0);
        } else {
            log.info("===== [智能调度流程开始] Job: {} =====", jobName);
            List<CandidateNode> allAvailableNodes = gatherAvailableNodes(demand, sourceNodeName);
            if (excludedTargetNode != null && !excludedTargetNode.trim().isEmpty()) {
                List<CandidateNode> alternatives = allAvailableNodes.stream()
                        .filter(node -> !excludedTargetNode.equalsIgnoreCase(node.getName()))
                        .collect(Collectors.toList());
                if (!alternatives.isEmpty()) {
                    log.info("对照实验约束: 从亲和性候选节点中排除中心节点 '{}'", excludedTargetNode);
                    allAvailableNodes = alternatives;
                } else {
                    log.warn("对照实验约束无法应用: 除中心节点 '{}' 外没有满足资源要求的计算节点", excludedTargetNode);
                }
            }
            if (allAvailableNodes.isEmpty()) {
                throw new IllegalStateException("在所有已知的集群中，没有找到任何可用的'compute'角色的节点。");
            }
            log.info("汇集阶段完成: 从 {} 个集群中找到 {} 个可用的计算节点。", clusterClients.size(), allAvailableNodes.size());
            bestNode = selectBestNode(allAvailableNodes, sourceClusterId, sourceNodeName);
            if (bestNode == null) {
                throw new IllegalStateException("决策阶段失败: 无法从可用节点中选择一个最佳节点。");
            }
            log.info("决策阶段完成: 选择节点 '{}' (位于集群 '{}') 来运行Job。", bestNode.getName(), bestNode.getClusterId());
        }

        KubernetesClient targetClient = clusterClients.get(bestNode.getClusterId());
        if (targetClient == null) {
            throw new IllegalStateException("找不到目标集群 '" + bestNode.getClusterId() + "' 的客户端。");
        }

        // data-discovery 使用 hostNetwork: true，Pod IP = 节点 IP，直接用节点地址访问，不依赖 DNS；
        // 同站点节点之间走内网地址，其余走 internalIp（见 DataTransferAddressResolver）。
        // 下载路径使用 DB 中的 filePath（完整宿主机路径），去掉 dataDirectory 前缀得到相对路径
        String sourceIp = transferAddresses.sourceAddress(sourceNodeInfo,
                nodeManagementMapper.getNodeByName(bestNode.getName()));
        if (sourceIp == null || sourceIp.isEmpty()) {
            throw new IllegalStateException("源节点 " + sourceNodeName + " 未配置 internalIp，无法构建数据下载 URL");
        }
        // filePath 形如 /dataset/catdog/npz/catdog.npz，去掉开头的 / 作为 URL 路径中的相对部分
        String downloadRelPath = (dataFilePath != null && !dataFilePath.isEmpty())
                ? dataFilePath.replaceAll("^/+", "")
                : dataFileName;
        String encodedDownloadRelPath = Arrays.stream(downloadRelPath.split("/"))
                .map(segment -> UriUtils.encodePathSegment(segment, StandardCharsets.UTF_8))
                .collect(Collectors.joining("/"));
        String dataSourceUrl = String.format("http://%s:%d/data-discovery/download/%s",
                sourceIp, discoveryPort, encodedDownloadRelPath);
        log.info("执行阶段: 将在集群 '{}' 中创建Job，数据源URL为: {}", bestNode.getClusterId(), dataSourceUrl);

        // Center replicas and same-node HTTP downloads have no bandwidth cap.
        // Cross-node cloud downloads omit the curl cap when the host shapes them.
        boolean sameNode = sourceNodeName.equals(bestNode.getName());
        boolean hostShaped = discoveryPort == 8080
                && hostShapedSources.contains(sourceNodeName)
                && (sourceIp.equals(sourceNodeInfo.getInternalIp()) || hostShapedSources.contains(bestNode.getName()));
        boolean skipCurlLimit = sameNode || "core".equals(sourceNodeInfo.getSiteCode()) || hostShaped;

        Job jobToCreate = new JobBuilder()
                .withApiVersion("batch/v1")
                .withKind("Job")
                .withNewMetadata()
                .withName(jobName)
                .withNamespace("default")
                .endMetadata()
                .withNewSpec()
                .withNewTemplate()
                .withNewMetadata()
                .addToLabels("app", jobName)
                .endMetadata()
                .withNewSpec()
                .withImagePullSecrets(runtimeImage != null && runtimeImage.getPullSecretRef() != null
                        && !runtimeImage.getPullSecretRef().trim().isEmpty()
                        ? Collections.singletonList(new io.fabric8.kubernetes.api.model.LocalObjectReferenceBuilder()
                            .withName(runtimeImage.getPullSecretRef().trim()).build())
                        : Collections.emptyList())
                .addNewVolume()
                .withName("shared-data")
                .withNewEmptyDir().withSizeLimit(new Quantity(storageQuantity)).endEmptyDir()
                .endVolume()

                .addNewInitContainer()
                .withName("data-transfer-container")
                .withNewResources()
                .addToRequests("cpu", new Quantity(String.valueOf(effectiveCpu)))
                .addToRequests("memory", new Quantity(effectiveMem + "Gi"))
                .addToRequests("ephemeral-storage", new Quantity(storageQuantity))
                .addToLimits("cpu", new Quantity(String.valueOf(effectiveCpu)))
                .addToLimits("memory", new Quantity(effectiveMem + "Gi"))
                .addToLimits("ephemeral-storage", new Quantity(storageQuantity))
                .endResources()
                .withImage(initContainerImage)
                .withImagePullPolicy("IfNotPresent")
                .withCommand("sh", "-c", buildWgetCommand(selectedDataPath, dataSourceUrl,
                        skipCurlLimit ? null : resolveAndLogLimitRate(sourceNodeName, bestNode.getName(), jobName, comparisonNode),
                        datasetAccessToken != null && !datasetAccessToken.trim().isEmpty()))
                .addNewVolumeMount()
                .withName("shared-data")
                .withMountPath("/data")
                .endVolumeMount()
                .endInitContainer()

                .addNewContainer()
                .withName("processing-container")
                .withImage(selectedMainImage)
                .withCommand(selectedCommand)
                .withArgs(selectedArgs)
                .addNewEnv().withName("TASK_TYPE").withValue(selectedTaskType).endEnv()
                .addNewEnv().withName("MODEL_TYPE").withValue(selectedModelType).endEnv()
                .addNewEnv().withName("DATA_NAME").withValue(dataFileName).endEnv()
                .addNewEnv().withName("DATA_PATH").withValue(selectedDataPath).endEnv()
                .addNewEnv().withName("OUTPUT_DIR").withValue("/data/output").endEnv()
                .addNewEnv().withName("N_EPOCHS").withValue(String.valueOf(nEpochs)).endEnv()
                .addNewEnv().withName("PYTHONUNBUFFERED").withValue("1").endEnv()
                .withNewResources()
                .addToRequests("cpu", new Quantity(String.valueOf(effectiveCpu)))
                .addToRequests("memory", new Quantity(String.valueOf(effectiveMem) + "Gi"))
                .addToRequests("ephemeral-storage", new Quantity(storageQuantity))
                .addToLimits("cpu", new Quantity(String.valueOf(effectiveCpu)))
                .addToLimits("memory", new Quantity(effectiveMem + "Gi"))
                .addToLimits("ephemeral-storage", new Quantity(storageQuantity))
                .endResources()
                .addNewVolumeMount()
                .withName("shared-data")
                .withMountPath("/data")
                .endVolumeMount()
                .endContainer()

                .withRestartPolicy("Never")
                .withNewAffinity().withNewNodeAffinity()
                .withNewRequiredDuringSchedulingIgnoredDuringExecution()
                .addNewNodeSelectorTerm()
                .addNewMatchField().withKey("metadata.name").withOperator("In")
                .withValues(bestNode.getName()).endMatchField()
                .endNodeSelectorTerm()
                .endRequiredDuringSchedulingIgnoredDuringExecution()
                .endNodeAffinity().endAffinity()
                .endSpec()
                .endTemplate()
                .withBackoffLimit(2)
                .withActiveDeadlineSeconds(Math.max(60L, jobActiveDeadlineSeconds))
                .withTtlSecondsAfterFinished(Math.max(60, jobTtlSecondsAfterFinished))
                .endSpec()
                .build();

        if (datasetAccessToken != null && !datasetAccessToken.trim().isEmpty()) {
            io.fabric8.kubernetes.api.model.Container transferContainer =
                    jobToCreate.getSpec().getTemplate().getSpec().getInitContainers().stream()
                    .filter(container -> "data-transfer-container".equals(container.getName()))
                    .findFirst().orElseThrow(() -> new IllegalStateException("data transfer container is missing"));
            if (transferContainer.getEnv() == null) transferContainer.setEnv(new ArrayList<>());
            transferContainer.getEnv().add(new io.fabric8.kubernetes.api.model.EnvVarBuilder()
                    .withName("DATASET_ACCESS_TOKEN").withValue(datasetAccessToken).build());
        }

        if (effectiveGpu > 0) {
            io.fabric8.kubernetes.api.model.Container processingContainer = jobToCreate.getSpec()
                    .getTemplate().getSpec().getContainers().stream()
                    .filter(container -> "processing-container".equals(container.getName()))
                    .findFirst().orElseThrow(() -> new IllegalStateException("processing container is missing"));
            Quantity gpuQuantity = new Quantity(String.valueOf(effectiveGpu));
            processingContainer.getResources().getRequests().put("nvidia.com/gpu", gpuQuantity);
            processingContainer.getResources().getLimits().put("nvidia.com/gpu", gpuQuantity);
        }

        return new JobCreationResult(jobToCreate, targetClient, bestNode.getName(), selectedDataPath);
    }

    private String immutableImageRef(String imageRef, String digest) {
        if (digest == null || digest.trim().isEmpty()) return imageRef;
        if (imageRef.contains("@")) return imageRef.substring(0, imageRef.indexOf('@')) + "@" + digest;
        int slash = imageRef.lastIndexOf('/');
        int colon = imageRef.lastIndexOf(':');
        String repository = colon > slash ? imageRef.substring(0, colon) : imageRef;
        return repository + "@" + digest;
    }

    private List<String> renderArguments(List<String> values, String datasetName, String dataPath) {
        if (values == null) return Collections.emptyList();
        return values.stream()
                .map(value -> value == null ? "" : value
                        .replace("{dataset}", datasetName == null ? "dataset" : datasetName)
                        .replace("{dataPath}", dataPath))
                .collect(Collectors.toList());
    }

    private String renderDataPath(String template, String dataFileName) {
        String safeName = dataFileName == null || dataFileName.isEmpty() ? "dataset.bin" : dataFileName;
        String t = (template == null || template.isEmpty()) ? "/data/{dataset}" : template;
        return t.replace("{dataset}", safeName);
    }

    /** 解析限速；详细配置仅写入 DEBUG 日志。 */
    private String resolveAndLogLimitRate(String srcNode, String destNode, String jobName, String comparisonNode) {
        String rate;
        if (rateLimitConfigurations != null) {
            DataTransferRateLimitService.Resolution resolution = comparisonNode == null ? rateLimitConfigurations.resolve(srcNode, destNode)
                    : rateLimitConfigurations.resolve(srcNode, destNode, comparisonNode);
            rate = resolution.getRate();
            log.debug("Job '{}' 传输配置: {} → {} = '{}' ({} v{}, bandwidth={}Mbps, target={})",
                    jobName, srcNode, destNode, rate != null ? rate : "(未配置)",
                    resolution.getSource(), resolution.getVersion(),
                    resolution.getBasisBandwidthMbps() == null ? "-" : resolution.getBasisBandwidthMbps(),
                    resolution.getTargetRatio() == null ? "-" : resolution.getTargetRatio());
        } else {
            rate = resolveLimitRate(srcNode, destNode);
            log.debug("Job '{}' 传输配置: {} → {} = '{}'", jobName, srcNode, destNode,
                    rate != null ? rate : "(未配置)");
        }
        return rate;
    }

    /**
     * 根据源节点和目标节点解析应使用的 --limit-rate 字符串。
     * 优先级: 路径级配置 > 全局配置 > 不限速。
     */
    private String resolveLimitRate(String srcNode, String destNode) {
        String pathRate = srcNode == null || destNode == null ? null : pathRateLimits.resolve(srcNode, destNode);
        if (pathRate != null) return pathRate;
        return isValidRate(wgetLimitRate) ? wgetLimitRate : null;
    }

    private boolean isValidRate(String rate) {
        return rate != null && !rate.isEmpty() && !"0".equals(rate);
    }

    /**
     * 构建 init container curl 命令（curlimages/curl 镜像，原生支持 --limit-rate）。
     * 使用 curl --write-out '%{time_total}' 获取微秒级传输时间，精度 ~1ms，
     * 避免依赖 /proc/uptime（仅 10ms 精度）。
     * 在 stdout 输出 TRANSFER_MS=<ms>，供 Java 从 pod 日志中提取。
     */
    private String buildWgetCommand(String destPath, String srcUrl, String limitRate) {
        return buildWgetCommand(destPath, srcUrl, limitRate, false);
    }

    private String buildWgetCommand(String destPath, String srcUrl, String limitRate,
                                    boolean includeAuthorization) {
        String limitRateArg = isValidRate(limitRate) ? " --limit-rate " + limitRate : "";
        String authorizationArg = includeAuthorization
                ? " -H \"Authorization: Bearer ${DATASET_ACCESS_TOKEN}\"" : "";
        String reliabilityArgs = " --connect-timeout " + Math.max(1, curlConnectTimeoutSeconds)
                + " --max-time " + Math.max(1, curlMaxTimeSeconds)
                + " --retry " + Math.max(0, curlRetryCount)
                + " --retry-delay " + Math.max(0, curlRetryDelaySeconds)
                + " --retry-all-errors"
                + " --speed-limit " + Math.max(1, curlSpeedLimitBytes)
                + " --speed-time " + Math.max(1, curlSpeedTimeSeconds);
        return "mkdir -p \"$(dirname '" + destPath + "')\" && "
                + "_t=$(curl -fsSL" + reliabilityArgs + limitRateArg + authorizationArg
                + " -o '" + destPath + "' --write-out '%{time_total}' '" + srcUrl + "') && "
                + "_bytes=$(wc -c < '" + destPath + "' | tr -d ' ') && "
                + "_checksum=$(sha256sum '" + destPath + "' | awk '{print $1}') && "
                + "echo \"TRANSFER_MS=$(echo $_t | awk '{printf \"%d\", $1*1000}')\" && "
                + "echo \"INPUT_BYTES=$_bytes\" && echo \"INPUT_SHA256=$_checksum\"";
    }

    private List<CandidateNode> gatherAvailableNodes(double cpuRequest, double memoryRequestGi, String sourceNodeName) {
        return gatherAvailableNodes(JobResourceDemand.of(cpuRequest, memoryRequestGi), sourceNodeName);
    }

    private List<CandidateNode> gatherAvailableNodes(JobResourceDemand demand, String sourceNodeName) {
        double cpuRequest = demand.getCpu();
        double memoryRequestGi = demand.getMemoryGi();
        List<CandidateNode> allNodes = new ArrayList<>();
        // 直接从 DB 查询所有具备计算能力的节点（含双角色节点），不再依赖 K8s label
        List<NodeManagement> computeNodes = nodeManagementMapper.getComputeCapableNodes();
        String singleClusterKey = clusterClients.size() == 1 ? clusterClients.keySet().iterator().next() : null;

        NodeManagement source = nodeManagementMapper.getNodeByName(sourceNodeName);
        Map<Integer, NetworkTopologyService.NetworkPath> paths = source == null
                ? Collections.emptyMap() : networkTopologyService.pathsFrom(source.getNodeId());

        for (NodeManagement nm : computeNodes) {
            if (!nodeAvailabilityService.isSchedulable(nm)) {
                continue;
            }
            String clusterId = nm.getCluster();
            // DB cluster 字段为空时，单集群环境下自动回退到唯一集群
            if (clusterId == null || clusterId.isEmpty()) {
                if (singleClusterKey != null) {
                    clusterId = singleClusterKey;
                } else {
                    continue;
                }
            }
            // 该节点所在集群必须有可用的 K8s 客户端（防止跨集群找不到 kubeconfig）
            // 单集群环境下，若 DB 中 cluster 名与客户端 key 不匹配，自动回退到唯一客户端
            if (!clusterClients.containsKey(clusterId)) {
                if (singleClusterKey != null) {
                    clusterId = singleClusterKey;
                } else {
                    continue;
                }
            }
            NodeResourceLedger resources = new NodeResourceService(clusterClients.get(clusterId))
                    .snapshot(Collections.singletonList(nm));
            String resourceKey = NodeResourceLedger.key(nm);
            Double availableCpu = resources.availableCpu(resourceKey);
            Double availableMemory = resources.availableMemoryGi(resourceKey);
            if (availableCpu == null || availableMemory == null) continue;
            double maxCpu = resources.capacityCpu(resourceKey);
            double maxMemGi = resources.capacityMemoryGi(resourceKey);
            double cpuFree = Math.max(0.0, availableCpu);
            double memFreeGi = Math.max(0.0, availableMemory);
            boolean cpuOk = cpuFree >= cpuRequest * (1.0 + cpuHeadroom);
            boolean memOk = memFreeGi >= memoryRequestGi * (1.0 + memHeadroom);
            if (cpuOk && memOk && resources.fits(resourceKey, demand)) {
                boolean localData = sourceNodeName != null && sourceNodeName.equals(nm.getNodeName());
                NetworkTopologyService.NetworkPath path = paths.get(nm.getNodeId());
                if (path == null) {
                    log.info("候选节点 '{}' 跳过：数据源 '{}' 到该节点没有可用逻辑路径",
                            nm.getNodeName(), sourceNodeName);
                    continue;
                }
                int datasetCount = nm.getNumDataset() != null ? nm.getNumDataset() : 0;
                double latencyMs = localData ? 0.0 : path.getLatencyMs();
                double bandwidthMbps = localData ? 0.0 : path.getBandwidthMbps();
                log.info("候选节点 '{}' (nodeId={}): latency={}ms, bandwidth={}, cpuFree={}/{}, memFree={}/{}",
                        nm.getNodeName(), nm.getNodeId(), latencyMs, bandwidthMbps,
                        String.format("%.1f", cpuFree), String.format("%.0f", maxCpu),
                        String.format("%.1f", memFreeGi), String.format("%.0f", maxMemGi));
                allNodes.add(new CandidateNode(nm.getNodeName(), clusterId, maxCpu, maxMemGi, cpuFree, memFreeGi, datasetCount, latencyMs, bandwidthMbps));
            }
        }
        return allNodes;
    }

    private double scoreNode(CandidateNode node, String sourceClusterId, String dataSourceNodeName) {
        double base = node.getClusterId().equals(sourceClusterId) ? sameClusterBonus : -crossClusterPenalty;
        double cpuTerm = node.getMaxCpu() > 0 ? weightCpuFreePct * (node.getCpuFree() / node.getMaxCpu()) : 0.0;
        double memTerm = node.getMaxMemGi() > 0 ? weightMemFreePct * (node.getMemFreeGi() / node.getMaxMemGi()) : 0.0;
        double datasetTerm = datasetPenalty * node.getDatasetCount();
        // 数据亲和性加分：候选节点与数据所在节点相同时，给予大权重加分，确保亲和性调度稳定选择数据源节点
        double affinityTerm = (dataSourceNodeName != null && dataSourceNodeName.equals(node.getName())) ? dataAffinityBonus : 0.0;
        // 网络延迟惩罚：延迟越高评分越低，促使亲和性调度选择距数据源更近（低延迟）的节点
        double latencyTerm = node.getLatencyMs() > 0 ? weightNetworkLatency * (node.getLatencyMs() / networkLatencyRefMs) : 0.0;
        // 带宽奖励：带宽越高评分越高，促使调度器优先选择高吞吐量路径（对大文件传输影响更大）
        double bandwidthTerm = (node.getBandwidthMbps() > 0 && bandwidthRefMbps > 0)
                ? weightBandwidth * Math.min(node.getBandwidthMbps(), bandwidthRefMbps) / bandwidthRefMbps
                : 0.0;
        double score = base + cpuTerm + memTerm - datasetTerm + affinityTerm - latencyTerm + bandwidthTerm;
        log.info("节点 '{}' 评分: {} [base={} cpu={} mem={} dst_pen=-{} affinity={} lat=-{} bw=+{}]",
                node.getName(), String.format("%.4f", score),
                String.format("%.3f", base), String.format("%.3f", cpuTerm), String.format("%.3f", memTerm),
                String.format("%.3f", datasetTerm), String.format("%.3f", affinityTerm),
                String.format("%.3f", latencyTerm), String.format("%.3f", bandwidthTerm));
        return score;
    }

    private CandidateNode selectBestNode(List<CandidateNode> availableNodes, String sourceClusterId, String dataSourceNodeName) {
        if (availableNodes.isEmpty()) {
            return null;
        }
        return availableNodes.stream()
                .sorted((a, b) -> Double.compare(scoreNode(b, sourceClusterId, dataSourceNodeName), scoreNode(a, sourceClusterId, dataSourceNodeName)))
                .findFirst()
                .orElse(null);
    }

    public Map<String, KubernetesClient> getClusterClients() {
        return Collections.unmodifiableMap(clusterClients);
    }
}
