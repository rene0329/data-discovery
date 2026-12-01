"""Temporary Kubernetes CPU reservations for the historical TJTC case 39."""
from contextlib import contextmanager
from decimal import Decimal, ROUND_FLOOR
import json
import re
import shlex
import subprocess
import time

CENTER_NODES = ('master-40', 'master-215')
NAMESPACE = 'topic4-1'
LABEL = 'topic4.io/tjtc-reservation'
HEADROOM_MCPU = 25
DEADLINE_SECONDS = 900
IMAGE = 'busybox@sha256:98ad9d1a2be345201bb0709b0d38655eb1b370145c7d94ca1fe9c421f76e245a'


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def cpu_milli(value):
    value = str(value or '0')
    for suffix, scale in (('n', '0.000001'), ('u', '0.001'), ('m', '1')):
        if value.endswith(suffix):
            return Decimal(value[:-1]) * Decimal(scale)
    return Decimal(value) * 1000


def pod_cpu(spec):
    def requested(container):
        return cpu_milli(container.get('resources', {}).get('requests', {}).get('cpu'))

    sidecars = peak = 0
    for container in spec.get('initContainers', []):
        cpu = requested(container)
        peak = max(peak, sidecars + cpu)
        if container.get('restartPolicy') == 'Always':
            sidecars += cpu
    main = sum(requested(c) for c in spec['containers'])
    pod_level = spec.get('resources', {}).get('requests', {}).get('cpu')
    cpu = max(main + sidecars, peak) if pod_level is None else cpu_milli(pod_level)
    return cpu + cpu_milli(spec.get('overhead', {}).get('cpu'))


def kubectl(run, *args, manifest=None):
    command = ['kubectl', '--request-timeout=20s', *args]
    if run.args.kube_ssh:
        require(re.fullmatch(r'[a-zA-Z0-9_][a-zA-Z0-9_.@-]*', run.args.kube_ssh),
                '无效的 SSH 主机别名')
        command = ['ssh', '-o', 'BatchMode=yes', '-o', 'ConnectTimeout=8', run.args.kube_ssh,
                   ' '.join(shlex.quote(arg) for arg in command)]
    proc = subprocess.run(command, input=json.dumps(manifest).encode() if manifest else None,
                          stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=78 if args[0] == 'wait' else 35)
    require(proc.returncode == 0, 'kubectl {} 失败：{}'.format(
        args[0], proc.stderr.decode('utf-8', errors='replace').strip()))
    return proc.stdout


def free_cpu(run):
    nodes = json.loads(kubectl(run, 'get', 'nodes', *CENTER_NODES, '-o', 'json'))['items']
    pods = json.loads(kubectl(run, 'get', 'pods', '-A', '-o', 'json'))['items']
    free = {}
    for node in nodes:
        name = node['metadata']['name']
        require(not node['spec'].get('unschedulable') and any(
            c['type'] == 'Ready' and c['status'] == 'True' for c in node['status']['conditions']),
            '{} 当前不可调度'.format(name))
        allocatable = cpu_milli(node['status']['allocatable']['cpu'])
        requested = sum(pod_cpu(p['spec']) for p in pods if p['spec'].get('nodeName') == name
                        and p.get('status', {}).get('phase') not in {'Succeeded', 'Failed'})
        free[name] = int((allocatable - requested).to_integral_value(rounding=ROUND_FLOOR))
    require(set(free) == set(CENTER_NODES), '中心节点清单不完整')
    return free


def idle_cluster(run):
    policy = run.api('/api/v1/datasets/storage-policy')
    require(policy['unfinishedTaskCount'] == 0, 'Topic4 有未完成任务，暂缓预留中心 CPU')


def reservation_pod(run_id, node, cpu, priority_class):
    cpu_request = '{}m'.format(cpu)
    return {
        'apiVersion': 'v1', 'kind': 'Pod',
        'metadata': {'name': '{}-{}'.format(run_id, node), 'namespace': NAMESPACE,
                     'labels': {LABEL: run_id}},
        'spec': {
            'restartPolicy': 'Never', 'priorityClassName': priority_class,
            'activeDeadlineSeconds': DEADLINE_SECONDS, 'terminationGracePeriodSeconds': 1,
            'automountServiceAccountToken': False,
            'nodeSelector': {'kubernetes.io/hostname': node},
            'containers': [{'name': 'reserve', 'image': IMAGE,
                            'command': ['sleep', str(DEADLINE_SECONDS)],
                            'resources': {'requests': {'cpu': cpu_request, 'memory': '16Mi'},
                                          'limits': {'cpu': cpu_request, 'memory': '32Mi'}}}],
        },
    }


def plan(run):
    idle_cluster(run)
    active = json.loads(kubectl(run, 'get', 'pods', '-n', NAMESPACE, '-l', LABEL, '-o', 'json'))['items']
    require(not any(p.get('status', {}).get('phase') not in {'Succeeded', 'Failed'} for p in active),
            '已有用例 39 正在预留资源')
    priority = json.loads(kubectl(run, 'get', 'priorityclass', run.args.reservation_priority_class, '-o', 'json'))
    require(priority.get('preemptionPolicy') == 'Never', '预留 Pod 需要非抢占 PriorityClass')
    free = run.save('center-cpu-before', free_cpu(run))
    pods = [reservation_pod(run.run_id, node, cpu - HEADROOM_MCPU, run.args.reservation_priority_class)
            for node, cpu in free.items() if cpu > HEADROOM_MCPU]
    require(pods, '中心节点的可调度 CPU 已低于预留余量，无需创建占位 Pod')
    manifest = run.save('center-reservation-manifest', {'apiVersion': 'v1', 'kind': 'List', 'items': pods})
    kubectl(run, 'create', '--dry-run=server', '-f', '-', manifest=manifest)
    return manifest


@contextmanager
def reserve_center(run):
    manifest = plan(run)
    names = [pod['metadata']['name'] for pod in manifest['items']]
    try:
        idle_cluster(run)
        # A multi-object create can partially succeed, so cleanup starts before create.
        kubectl(run, 'create', '-f', '-', manifest=manifest)
        kubectl(run, 'wait', '-n', NAMESPACE, '--for=condition=Ready', '--timeout=60s',
                '--request-timeout=70s', *['pod/' + name for name in names])
        free = run.save('center-cpu-reserved', free_cpu(run))
        require(all(value < 2000 for value in free.values()), '中心节点仍有足够 CPU 承接测试任务')
        idle_cluster(run)
        yield
    finally:
        for attempt in range(3):
            try:
                kubectl(run, 'delete', 'pod', '-n', NAMESPACE, *names,
                        '--ignore-not-found', '--wait=true', '--timeout=25s')
                run.save('center-reservation-released', names)
                break
            except (RuntimeError, subprocess.TimeoutExpired) as exc:
                if attempt == 2:
                    raise RuntimeError('预留 Pod 清理失败，900 秒运行期限仍生效：{}'.format(exc))


def wait_for_binding(run, path):
    deadline = time.monotonic() + 180
    while time.monotonic() < deadline:
        jobs = run.api(path + '/jobs')
        require(not any(j['state'] in {'FAILED', 'CANCELLED'} for j in jobs),
                '原位作业未成功绑定')
        for job in jobs:
            if job.get('boundAt'):
                run.save('in-place-binding', job)
                require(job['targetNode'] == run.args.in_place_target,
                        '原位作业已绑定到 {}，与预期 {} 不一致'.format(
                            job['targetNode'], run.args.in_place_target))
                return
        time.sleep(2)
    raise RuntimeError('180 秒内未确认原位作业绑定')


def interrupt_on_term(_signum, _frame):
    raise KeyboardInterrupt
