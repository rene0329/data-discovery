package org.example.factory;

import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.api.model.Container;
import org.example.entity.EdgeManagement;
import org.example.entity.NodeManagement;
import org.example.mapper.EdgeManagementMapper;
import org.example.mapper.NodeManagementMapper;
import org.example.service.DataTransferAddressResolver;
import org.example.service.NetworkTopologyService;
import org.example.service.NodeAvailabilityService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class K8sJobFactoryTopologyTest {
    private K8sJobFactory factory;
    private EdgeManagement accessLink;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setup() {
        NodeManagementMapper nodes = mock(NodeManagementMapper.class);
        EdgeManagementMapper edges = mock(EdgeManagementMapper.class);
        NodeAvailabilityService availability = new NodeAvailabilityService(300);
        NodeManagement hz = node(4, "cluster-hz-1"), bj = node(6, "cluster-bj-1");
        when(nodes.getNodeByName("cluster-hz-1")).thenReturn(hz);
        when(nodes.getNodeByName("cluster-bj-1")).thenReturn(bj);
        when(nodes.selectAllNodes()).thenReturn(Arrays.asList(node(1, "master-141"), node(3, "master-40"), hz, bj));
        when(nodes.getComputeCapableNodes()).thenReturn(Collections.singletonList(bj));
        accessLink = edge(4, 1, 20, 50);
        when(edges.selectAllMetrics()).thenReturn(Arrays.asList(accessLink, edge(1, 3, 8, 60), edge(1, 6, 30, 40)));
        NetworkTopologyService topology = new NetworkTopologyService(edges, nodes, availability, 1800);
        factory = new K8sJobFactory("unused", nodes, "cluster.local",
                "curl:test", "python:test", "discovery", "default", 8080, "", 1, topology, availability);
        Map<String, KubernetesClient> clients = (Map<String, KubernetesClient>) ReflectionTestUtils.getField(factory, "clusterClients");
        KubernetesClient client = mock(KubernetesClient.class);
        io.fabric8.kubernetes.client.dsl.NonNamespaceOperation<io.fabric8.kubernetes.api.model.Node,
                io.fabric8.kubernetes.api.model.NodeList,
                io.fabric8.kubernetes.client.dsl.Resource<io.fabric8.kubernetes.api.model.Node>> operation =
                mock(io.fabric8.kubernetes.client.dsl.NonNamespaceOperation.class);
        io.fabric8.kubernetes.client.dsl.Resource<io.fabric8.kubernetes.api.model.Node> resource =
                mock(io.fabric8.kubernetes.client.dsl.Resource.class);
        when(client.nodes()).thenReturn(operation);
        when(operation.withName("cluster-bj-1")).thenReturn(resource);
        when(resource.get()).thenReturn(new io.fabric8.kubernetes.api.model.NodeBuilder().withNewStatus().addNewCondition().withType("Ready").withStatus("True").endCondition()
                .addToAllocatable("cpu", new io.fabric8.kubernetes.api.model.Quantity("4"))
                .addToAllocatable("memory", new io.fabric8.kubernetes.api.model.Quantity("8Gi"))
                .addToAllocatable("ephemeral-storage", new io.fabric8.kubernetes.api.model.Quantity("100Gi"))
                .endStatus().build());
        io.fabric8.kubernetes.client.dsl.MixedOperation<io.fabric8.kubernetes.api.model.Pod,
                io.fabric8.kubernetes.api.model.PodList, io.fabric8.kubernetes.client.dsl.PodResource> pods =
                mock(io.fabric8.kubernetes.client.dsl.MixedOperation.class, RETURNS_SELF);
        when(client.pods()).thenReturn(pods);
        doReturn(new io.fabric8.kubernetes.api.model.PodListBuilder().withItems(Collections.emptyList()).build())
                .when(pods).list();
        clients.put("cluster-a", client);
    }

    @Test
    void automaticSchedulingIncludesMultiHopCandidateWithPathMetrics() {
        List<?> candidates = ReflectionTestUtils.invokeMethod(
                factory, "gatherAvailableNodes", 0.5, 1.0, "cluster-hz-1");
        assertEquals(1, candidates.size());
        assertEquals("cluster-bj-1", ReflectionTestUtils.getField(candidates.get(0), "name"));
        assertEquals(50.0, ((Number) ReflectionTestUtils.getField(candidates.get(0), "latencyMs")).doubleValue());
        assertEquals(40.0, ((Number) ReflectionTestUtils.getField(candidates.get(0), "bandwidthMbps")).doubleValue());
    }

    @Test
    void disconnectedCandidateIsSkippedByAutomaticSelectionButAnExplicitTargetStillRuns() {
        accessLink.setStatus("inactive");
        List<?> candidates = ReflectionTestUtils.invokeMethod(
                factory, "gatherAvailableNodes", 0.5, 1.0, "cluster-hz-1");
        assertTrue(candidates.isEmpty());
        JobCreationResult forced = factory.createDataProcessingJob(
                "test-job", "cluster-hz-1", "test.npz", "/dataset/test.npz", "cluster-bj-1", null, 0.5, 1.0);
        assertEquals("cluster-bj-1", forced.getSelectedNodeName());
    }

    @Test
    void dataPreparationCommandEmitsMeasuredBytesAndSha256() {
        String command = ReflectionTestUtils.invokeMethod(factory, "buildWgetCommand",
                "/data/test.npz", "http://source/test.npz", "");

        assertNotNull(command);
        assertTrue(command.contains("wc -c"));
        assertTrue(command.contains("sha256sum"));
        assertTrue(command.contains("INPUT_BYTES="));
        assertTrue(command.contains("INPUT_SHA256="));
    }

    @Test
    void scopedReadTokenIsInjectedAsAnEnvironmentVariableAndNotLoggedInCommandText() {
        String token = "signed.secret.token";
        JobCreationResult result = factory.createDataProcessingJob(
                "authorized-job", "cluster-hz-1", "test.npz", "/dataset/test.npz",
                "cluster-bj-1", null, 0.5, 1.0, null, null, token);
        Container transfer = result.getJob().getSpec().getTemplate().getSpec().getInitContainers().get(0);
        String command = transfer.getCommand().get(2);

        assertTrue(command.contains("Authorization: Bearer ${DATASET_ACCESS_TOKEN}"));
        assertFalse(command.contains(token));
        assertEquals(token, transfer.getEnv().stream()
                .filter(env -> "DATASET_ACCESS_TOKEN".equals(env.getName()))
                .findFirst().orElseThrow(AssertionError::new).getValue());
    }

    @Test
    void sameNodeOverrideCreatesTheInPlaceJobOnTheSourceNode() {
        JobCreationResult result = factory.createDataProcessingJob(
                "in-place-job", "cluster-hz-1", "test.npz", "/dataset/test.npz",
                "cluster-hz-1", null, 0.5, 1.0, null, null, "scoped-read-token");

        assertEquals("cluster-hz-1", result.getSelectedNodeName());
        io.fabric8.kubernetes.api.model.PodSpec spec = result.getJob().getSpec().getTemplate().getSpec();
        assertNull(spec.getNodeName());
        assertEquals("metadata.name", spec.getAffinity().getNodeAffinity()
                .getRequiredDuringSchedulingIgnoredDuringExecution().getNodeSelectorTerms().get(0)
                .getMatchFields().get(0).getKey());
        assertEquals(Collections.singletonList("cluster-hz-1"), spec.getAffinity().getNodeAffinity()
                .getRequiredDuringSchedulingIgnoredDuringExecution().getNodeSelectorTerms().get(0)
                .getMatchFields().get(0).getValues());
    }

    @Test
    void sameSiteTransferDownloadsFromTheSourcePrivateAddress() {
        NodeManagementMapper nodes = mock(NodeManagementMapper.class);
        EdgeManagementMapper edges = mock(EdgeManagementMapper.class);
        NodeAvailabilityService availability = new NodeAvailabilityService(300);
        NodeManagement sh3 = node(5, "cluster-sh-3"), sh1 = node(11, "cluster-sh-1"), center = node(3, "master-40");
        when(nodes.getNodeByName("cluster-sh-3")).thenReturn(sh3);
        when(nodes.getNodeByName("cluster-sh-1")).thenReturn(sh1);
        when(nodes.getNodeByName("master-40")).thenReturn(center);
        when(nodes.selectAllNodes()).thenReturn(Arrays.asList(center, sh3, sh1));
        when(edges.selectAllMetrics()).thenReturn(Arrays.asList(edge(5, 11, 1, 1000), edge(3, 5, 15, 100)));
        K8sJobFactory lanFactory = new K8sJobFactory("unused", nodes, "cluster.local",
                "curl:test", "python:test", "discovery", "default", 8080, "", 1,
                new NetworkTopologyService(edges, nodes, availability, 1800), availability,
                new DataTransferAddressResolver("cluster-sh-1:172.28.241.199,cluster-sh-3:172.28.241.196"));
        @SuppressWarnings("unchecked")
        Map<String, KubernetesClient> clients = (Map<String, KubernetesClient>)
                ReflectionTestUtils.getField(lanFactory, "clusterClients");
        clients.put("cluster-a", mock(KubernetesClient.class));

        String inPlace = lanFactory.createDataProcessingJob("in-place-job", "cluster-sh-3", "test.npz",
                "/dataset/test.npz", "cluster-sh-1", null, 0.5, 1.0)
                .getJob().getSpec().getTemplate().getSpec().getInitContainers().get(0).getCommand().get(2);
        String centralized = lanFactory.createDataProcessingJob("centralized-job", "cluster-sh-3", "test.npz",
                "/dataset/test.npz", "master-40", null, 0.5, 1.0)
                .getJob().getSpec().getTemplate().getSpec().getInitContainers().get(0).getCommand().get(2);

        assertTrue(inPlace.contains("'http://172.28.241.196:8080/data-discovery/download/dataset/test.npz'"));
        assertTrue(centralized.contains("'http://10.0.0.5:8080/data-discovery/download/dataset/test.npz'"));
        assertFalse(inPlace.contains("--limit-rate"));

        ReflectionTestUtils.setField(lanFactory, "pathRateLimits",
                PathRateLimits.parse("*->master-215=2560k,*->master-40=1536k,*->cluster-sh-1=1408k"));
        String limited = lanFactory.createDataProcessingJob("centralized-job", "cluster-sh-3", "test.npz",
                "/dataset/test.npz", "master-40", null, 0.5, 1.0)
                .getJob().getSpec().getTemplate().getSpec().getInitContainers().get(0).getCommand().get(2);
        String local = lanFactory.createDataProcessingJob("in-place-job", "cluster-sh-3", "test.npz",
                "/dataset/test.npz", "cluster-sh-1", null, 0.5, 1.0)
                .getJob().getSpec().getTemplate().getSpec().getInitContainers().get(0).getCommand().get(2);
        assertTrue(limited.contains(" --limit-rate 1536k"));
        assertTrue(local.contains(" --limit-rate 1408k"));

        ReflectionTestUtils.setField(lanFactory, "hostShapedSources",
                java.util.Collections.singleton("cluster-sh-3"));
        String hostShaped = lanFactory.createDataProcessingJob("host-shaped-job", "cluster-sh-3", "test.npz",
                "/dataset/test.npz", "master-40", null, 0.5, 1.0)
                .getJob().getSpec().getTemplate().getSpec().getInitContainers().get(0).getCommand().get(2);
        assertTrue(hostShaped.contains("'http://10.0.0.5:8080/data-discovery/download/dataset/test.npz'"));
        assertFalse(hostShaped.contains("--limit-rate"));

        ReflectionTestUtils.setField(lanFactory, "hostShapedSources",
                new java.util.HashSet<>(Arrays.asList("cluster-sh-3", "cluster-sh-1")));
        String shapedVpc = lanFactory.createDataProcessingJob("vpc-job", "cluster-sh-3", "test.npz",
                "/dataset/test.npz", "cluster-sh-1", null, 0.5, 1.0)
                .getJob().getSpec().getTemplate().getSpec().getInitContainers().get(0).getCommand().get(2);
        assertTrue(shapedVpc.contains("'http://172.28.241.196:8080/data-discovery/download/dataset/test.npz'"));
        assertFalse(shapedVpc.contains("--limit-rate"));

        center.setSiteCode("core");
        ReflectionTestUtils.setField(lanFactory, "hostShapedSources", Collections.emptySet());
        ReflectionTestUtils.setField(lanFactory, "pathRateLimits", PathRateLimits.parse("*->*=1408k"));

        String centerReplica = lanFactory.createDataProcessingJob("center-source-job", "master-40", "test.npz",
                "/dataset/test.npz", "cluster-sh-1", null, 0.5, 1.0)
                .getJob().getSpec().getTemplate().getSpec().getInitContainers().get(0).getCommand().get(2);
        String sameNode = lanFactory.createDataProcessingJob("same-node-job", "cluster-sh-3", "test.npz",
                "/dataset/test.npz", "cluster-sh-3", null, 0.5, 1.0)
                .getJob().getSpec().getTemplate().getSpec().getInitContainers().get(0).getCommand().get(2);
        assertTrue(centerReplica.contains("'http://10.0.0.3:8080/data-discovery/download/dataset/test.npz'"));
        assertTrue(sameNode.contains("'http://10.0.0.5:8080/data-discovery/download/dataset/test.npz'"));
        assertFalse(centerReplica.contains("--limit-rate"));
        assertFalse(sameNode.contains("--limit-rate"));
    }

    @Test
    void everyContainerHasCpuMemoryAndStorageBoundsMatchingAdmissionDemand() {
        JobCreationResult result = factory.createDataProcessingJob("bounded-job", "cluster-hz-1",
                "test.npz", "/dataset/test.npz", "cluster-bj-1", null,
                2.0, 4.0, 1.0, null, "token", null, 30.0);
        io.fabric8.kubernetes.api.model.PodSpec spec = result.getJob().getSpec().getTemplate().getSpec();
        List<Container> all = new java.util.ArrayList<>(spec.getInitContainers());
        all.addAll(spec.getContainers());
        for (Container container : all) {
            assertEquals(container.getResources().getRequests().get("cpu"), container.getResources().getLimits().get("cpu"));
            assertEquals(container.getResources().getRequests().get("memory"), container.getResources().getLimits().get("memory"));
            assertEquals("30.0Gi", container.getResources().getRequests().get("ephemeral-storage").toString());
            assertEquals(container.getResources().getRequests().get("ephemeral-storage"),
                    container.getResources().getLimits().get("ephemeral-storage"));
        }
        assertArrayEquals(new double[]{2, 4, 1, 30},
                org.example.service.NodeResourceService.resourceRequests(spec), 1e-9);
        assertEquals("30.0Gi", spec.getVolumes().get(0).getEmptyDir().getSizeLimit().toString());
    }

    @Test
    void invalidResourceSpecificationsAreRejectedBeforeSubmission() {
        for (Double cpu : Arrays.asList(0.0, -1.0, Double.NaN, Double.POSITIVE_INFINITY))
            assertThrows(IllegalArgumentException.class, () -> factory.createDataProcessingJob("bad-job",
                    "cluster-hz-1", "test.npz", "/dataset/test.npz", "cluster-bj-1", null, cpu, 1.0));
        assertThrows(IllegalArgumentException.class, () -> factory.createDataProcessingJob("bad-gpu",
                "cluster-hz-1", "test.npz", "/dataset/test.npz", "cluster-bj-1", null,
                1.0, 1.0, 0.5, null));
    }

    private NodeManagement node(int id, String name) {
        return NodeManagement.builder().nodeId(id).nodeName(name).cluster("cluster-a")
                .internalIp("10.0.0." + id)
                .maxCpu(4.0).maxMemory(8.0).enabled(true).registrationStatus("ACTIVE")
                .observedStatus("ONLINE").lastSeenAt(LocalDateTime.now(ZoneOffset.UTC)).build();
    }

    private EdgeManagement edge(int source, int target, double latency, long bandwidth) {
        return EdgeManagement.builder().sourceId(source).targetId(target).latency(latency).bandwidth(bandwidth)
                .status("active").measurementTime(Timestamp.from(Instant.now())).build();
    }
}
