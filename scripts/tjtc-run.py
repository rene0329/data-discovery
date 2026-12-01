#!/usr/bin/env python3
"""Run TJTC 1.1.1.37–1.1.1.42 through the platform HTTP API."""
import argparse
from datetime import datetime, timezone
import json
import os
import signal
import subprocess
from pathlib import Path
import sys
import time
from urllib.error import HTTPError
from urllib.parse import urlencode, urlsplit
from urllib.request import Request, build_opener
from uuid import uuid4

from tc42_api import NoRedirect, login, positive
from tjtc_reservation import interrupt_on_term, plan, reserve_center, wait_for_binding


BASELINE = {
    'ciao': 'cluster-sh-2', 'nlpcc2013': 'cluster-sh-2', 'catdog': 'cluster-sh-3',
    'yelp': 'cluster-sz-2', 'SVHN': 'cluster-sz-2', 'epinions': 'cluster-sz-3',
    'Online Retail II': 'cluster-sz-3', 'Tiny ImageNet': 'cluster-hz-1',
    'UCI HIGGS': 'cluster-hz-1', 'CIFAR-10': 'cluster-bj-2',
    'Fashion-MNIST': 'master-141', 'Criteo': 'master-141',
}
CENTRAL = 'CENTRALIZED'
IN_PLACE = 'IN_PLACE'
COMPARISON = 'COMPARISON'
DONE = {'已完成', 'COMPLETED'}
TASK_TERMINAL = DONE | {'执行失败', '部分完成', '已取消', '失败', 'FAILED',
                        'PARTIAL_COMPLETED', 'CANCELLED'}
GRANTS = '/api/v1/security/dataset-access/grants'


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def utc_now():
    return datetime.now(timezone.utc).isoformat()


class Run:
    def __init__(self, options):
        self.args = options
        self.base = options.base_url.rstrip('/')
        url = urlsplit(self.base)
        require(url.scheme in ('http', 'https') and url.hostname and not (
            url.username or url.password or url.query or url.fragment), '请输入平台 HTTP(S) 根 URL')
        self.opener = build_opener(NoRedirect())
        self.token = os.getenv('TOPIC4_TOKEN') or login(self.opener, self.base, 30)
        self.run_id = 'tjtc-' + options.case + '-' + uuid4().hex
        self.out = Path(options.output or self.run_id)
        self.out.mkdir(mode=0o700)
        self.sequence = 0

    def save(self, label, data):
        self.sequence += 1
        path = self.out / ('{:03d}-{}.json'.format(self.sequence, label))
        path.write_text(json.dumps(data, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
        return data

    def api(self, path, *, payload=None, method=None, query=None, token=None,
            expected=200, request_id=None):
        url = self.base + path + ('?' + urlencode(query) if query else '')
        headers = {'Accept': 'application/json', 'Authorization': 'Bearer ' + (token or self.token)}
        if request_id:
            headers['X-Request-Id'] = request_id
            headers['Idempotency-Key'] = request_id
        body = None
        if payload is not None:
            headers['Content-Type'] = 'application/json'
            body = json.dumps(payload).encode('utf-8')
        elif method == 'POST':
            body = b''
        req = Request(url, data=body, headers=headers, method=method)
        try:
            with self.opener.open(req, timeout=30) as response:
                status, raw = response.status, response.read()
        except HTTPError as exc:
            with exc:
                status, raw = exc.code, exc.read()
        require(status == expected, '{} 返回 HTTP {}，预期 {}'.format(path, status, expected))
        doc = json.loads(raw)
        if expected >= 400:
            return doc
        require(doc.get('code') == 0, '{} 返回业务错误 {}'.format(path, doc.get('errorCode')))
        return doc['data']

    def catalog(self):
        page = 1
        catalog = []
        while True:
            rows = self.api('/api/v1/datasets', query={'page': page, 'pageSize': 100})['list']
            catalog.extend(rows)
            if len(rows) < 100:
                return catalog
            page += 1

    def dataset(self, name):
        matches = [row for row in self.catalog() if row['status'] == 'ACTIVE'
                   and row['name'].casefold() == name.casefold()]
        require(len(matches) == 1, '{} 应有且仅有一个 ACTIVE 版本'.format(name))
        return self.snapshot(matches[0]['datasetId'])

    def snapshot(self, dataset_id):
        path = '/api/v1/datasets/' + str(dataset_id)
        data = self.api(path)
        data['replicas'] = self.api(path + '/replicas')
        return self.save('dataset-' + str(dataset_id), data)

    def nodes(self):
        return {node['nodeId']: node for node in self.api('/api/v1/nodes', query={'pageSize': 100})['list']}

    def replica_nodes(self, data, nodes):
        return {nodes[r['nodeId']]['k8sNodeName'] for r in data['replicas']
                if r['nodeId'] in nodes and
                r.get('effectiveAvailability', r.get('availability')) in {'USABLE', 'AVAILABLE'}}

    def wait(self, read, terminal, label):
        deadline = time.monotonic() + self.args.timeout
        while True:
            value = read()
            if terminal(value):
                return self.save(label, value)
            require(time.monotonic() < deadline, '{} 超时，编号见已保存的提交记录'.format(label))
            time.sleep(self.args.poll)

    def payload(self, dataset, mode, name):
        data = {'taskName': name, 'datasetIds': [dataset['datasetId']],
                'executionMode': mode, 'acceptanceRunId': self.run_id}
        if self.args.runtime_image_id:
            data['runtimeImageId'] = self.args.runtime_image_id
        if self.args.resources:
            data['resourceOverrides'] = self.args.resources
        return data

    def task(self, dataset, mode, token=None, payload=None):
        request_id = self.run_id + '-' + uuid4().hex[:10]
        payload = payload or self.payload(dataset, mode, request_id)
        self.save('task-request', payload)
        path = '/api/v1/tasks'
        preflight = self.save('preflight', self.api(path + '/preflight', payload=payload, token=token))
        require(preflight['valid'], '任务预检查未通过，详见 preflight JSON')
        def submit():
            created = self.save('task-created', self.api(path, payload=payload, token=token,
                                                        expected=202, request_id=request_id))
            task_id = created['taskId']
            print('任务 {}'.format(task_id), flush=True)
            return task_id

        if self.args.reserve_center:
            with reserve_center(self):
                task_id = submit()
                wait_for_binding(self, path + '/' + str(task_id))
        else:
            task_id = submit()
        path += '/' + str(task_id)
        detail = self.wait(lambda: self.api(path, token=token),
                           lambda item: item['task']['status'] in TASK_TERMINAL
                           or item['task'].get('finishedAt'), 'task-' + str(task_id))
        self.save('jobs-' + str(task_id), self.api(path + '/jobs', token=token))
        require(detail['task']['status'] in DONE and detail['task'].get('executionEvidenceComplete'),
                '任务 {} 未成功完成或执行证据不完整'.format(task_id))
        return detail


def evidence(detail, mode, dataset, *, source=None, target=None):
    events = [e for e in detail['events'] if e['executionMode'] == mode and
              e.get('datasetId') == dataset['datasetId']]
    for event_type in ('DATA_PREPARATION_READY', 'COMPUTE_COMPLETED'):
        matching = [e for e in events if e['eventType'] == event_type]
        require(matching, '{} 缺少 {}'.format(mode, event_type))
        if event_type == 'DATA_PREPARATION_READY':
            read = matching[-1]
        else:
            compute = matching[-1]
    actual = compute['nodeName']
    require(read.get('occurredAt') and compute.get('occurredAt') and
            any(event['eventType'] == 'DATA_PREPARATION_STARTED' and event.get('occurredAt')
                for event in events), '{} 缺少执行起止时间'.format(mode))
    placement = {}
    for event in events:
        if event['eventType'] == 'PLACEMENT_SELECTED':
            candidate = json.loads(event.get('detailsJson') or '{}')
            if candidate.get('targetNode') == actual:
                placement.update(candidate)
    require(actual and placement.get('sourceNode') and read['nodeName'] == actual,
            '{} 缺少一致的调度和执行节点记录'.format(mode))
    require(source is None or placement['sourceNode'] == source, '{} 数据源偏离用例'.format(mode))
    require(target is None or actual == target, '{} 实际计算节点偏离用例'.format(mode))
    sha = read.get('checksumSha256')
    size = read.get('bytesProcessed')
    require(sha and isinstance(size, int) and size > 0, '{} 缺少有效输入校验'.format(mode))
    if dataset.get('authoritativeSha256'):
        require(sha.lower() == dataset['authoritativeSha256'].lower(), '输入 SHA-256 不匹配')
    if dataset.get('authoritativeSizeBytes') is not None:
        require(size == dataset['authoritativeSizeBytes'], '输入大小不匹配')
    return {'source': placement['sourceNode'], 'target': actual, 'latencyMs': placement.get('latencyMs'),
            'durationMs': read.get('durationMs'), 'sha256': sha.lower(), 'bytes': size}


def baseline(run):
    run.save('t0', utc_now())
    nodes = run.nodes()
    run.save('nodes', list(nodes.values()))
    edges = run.save('links', run.api('/common/links'))
    catalog = run.catalog()
    results = []
    required_nodes = set(BASELINE.values()) | {'master-40', 'master-215', 'cluster-sh-1',
                                              'cluster-bj-1', 'cluster-sz-1'}
    for name, expected in BASELINE.items():
        matches = [d for d in catalog if d['name'].casefold() == name.casefold() and d['status'] == 'ACTIVE']
        require(len(matches) == 1, '{} 的 ACTIVE 版本不唯一或不存在'.format(name))
        data = run.snapshot(matches[0]['datasetId'])
        require(expected in run.replica_nodes(data, nodes), '{} 缺少 {} 上的可用副本'.format(name, expected))
        size = data.get('authoritativeSizeBytes') or next(
            (r.get('sizeBytes') for r in data['replicas'] if r.get('sizeBytes')), None)
        require(size and size > 0, '{} 缺少有效大小'.format(name))
        results.append({'name': name, 'expectedNode': expected, 'sizeBytes': size})
    # Persist topology separately so sparse or stale metrics can be inspected on failure.
    available = {n['k8sNodeName'] for n in nodes.values() if n.get('schedulable') is True}
    require(required_nodes <= available, '相关节点不可调度：{}'.format(sorted(required_nodes - available)))
    active = [edge for edge in edges if str(edge.get('status')).upper() in {'ACTIVE', 'UP'}]
    reachable = {next(i for i, node in nodes.items() if node['k8sNodeName'] == 'master-40')}
    for _ in nodes:
        reachable |= {edge['targetId'] for edge in active if edge['sourceId'] in reachable}
        reachable |= {edge['sourceId'] for edge in active if edge['targetId'] in reachable}
    disconnected = sorted(node['k8sNodeName'] for i, node in nodes.items()
                          if i not in reachable and node['k8sNodeName'] in required_nodes)
    require(not disconnected, '相关节点缺少可用链路：{}'.format(disconnected))
    return results


def compute_case(run, mode):
    data = run.dataset('UCI HIGGS')
    detail = run.task(data, mode)
    target = run.args.in_place_target if mode == IN_PLACE else run.args.central_node
    result = evidence(detail, mode, data, source=BASELINE['UCI HIGGS'], target=target)
    return dict(result, taskId=detail['task']['taskId'])


def speedup(run):
    rounds = []
    for name, count in [('nlpcc2013', 1), ('catdog', 6)]:
        data = run.dataset(name)
        first_config = None
        for index in range(1, count + 1):
            detail = run.task(data, COMPARISON)
            task = detail['task']
            central = evidence(detail, CENTRAL, data, source=BASELINE[name], target=run.args.central_node)
            local = evidence(detail, IN_PLACE, data, source=BASELINE[name], target=run.args.speedup_target)
            require((central['sha256'], central['bytes']) == (local['sha256'], local['bytes']),
                    '两种模式输入不同')
            config = (task.get('runtimeImageId'), task.get('resourceOverridesJson'), local['sha256'])
            first_config = first_config or config
            require(config == first_config, '{} 各轮任务配置或输入不一致'.format(name))
            t1, t2 = central['durationMs'], local['durationMs']
            require(isinstance(t1, int) and isinstance(t2, int) and min(t1, t2) > 0,
                    '数据移动计时无效')
            ratio = t1 / t2
            shown = task.get('rating')
            rounds.append(run.save('speedup-round', {
                'dataset': name, 'round': index, 'taskId': task['taskId'],
                'T1_ms': t1, 'T2_ms': t2, 'speedup': ratio, 'reportedSpeedup': shown,
                'reportedT1_ms': task['t2'] * 1000 if task.get('t2') is not None else None,
                'reportedT2_ms': task['t1'] * 1000 if task.get('t1') is not None else None,
                'reportedDifference': abs(ratio - shown) if isinstance(shown, (int, float)) else None,
                'passed': ratio > 1.2,
            }))
    run.save('speedup-rounds', rounds)
    require(all(row['passed'] for row in rounds), '至少一轮加速比未达到严格大于 1.2 的要求')
    return rounds


def reads(run, dataset, run_id=None):
    query = {'datasetId': dataset['datasetId'], 'limit': 100}
    if run_id:
        query['runId'] = run_id
    return run.save('reads', run.api('/api/v1/dataset-access-events', query=query))


def heat_case(run):
    hot, cold = (run.dataset(name) for name in ('Tiny ImageNet', 'CIFAR-10'))
    hot_id, cold_id = hot['datasetId'], cold['datasetId']
    nodes = run.nodes()
    require('cluster-hz-1' in run.replica_nodes(hot, nodes), 'Tiny ImageNet 缺少杭州副本')
    cold_nodes = run.replica_nodes(cold, nodes)
    require('cluster-bj-2' in cold_nodes, 'CIFAR-10 缺少北京副本')
    threshold = run.save('storage-policy', run.api('/api/v1/datasets/storage-policy'))['heatThreshold']
    require(cold['dataHeat'] < threshold, 'CIFAR-10 不满足低温对照条件')
    cold_reads = reads(run, cold)
    for _ in range(run.args.heat_attempts):
        before = run.task(hot, COMPARISON)
        evidence(before, CENTRAL, hot, target=run.args.central_node)
        previous = evidence(before, IN_PLACE, hot, source='cluster-hz-1')
        run.save('heat-refresh', run.api('/api/v1/datasets/heat-refresh', method='POST'))
        warmed = run.snapshot(hot_id)
        if warmed['dataHeat'] >= threshold:
            break
    require(warmed['dataHeat'] >= threshold and warmed['dataHeat'] > hot['dataHeat'],
            'Tiny ImageNet 未观察到升温并达到迁移阈值')
    require(run.snapshot(cold_id)['dataHeat'] <= cold['dataHeat'], 'CIFAR-10 温度异常上升')
    # Kubernetes tasks record the verified input on DATA_PREPARATION_READY.
    # The separate access-event endpoint also covers reads initiated through its own API.
    reads(run, hot, run.run_id)
    path = '/api/v1/scheduling/storage-plans'
    plan = run.save('heat-preview', run.api(path + '/preview', method='POST', query={'mode': 'heat'}))
    require(len(plan['assignments']) == 1 and plan['assignments'][0]['datasetId'] == hot_id
            and plan['assignments'][0]['action'] == 'MOVE',
            '热敏预览必须只有 Tiny ImageNet 的迁移项，详见 heat-preview JSON')
    require(any(p['datasetId'] == hot_id and p['sourceNode'] == 'cluster-hz-1'
                and p['targetNode'] == run.args.heat_target for p in plan['placements']),
            '迁移源节点或目标存储节点偏离用例')
    if not run.args.apply_migration:
        return {'status': 'PREVIEW_ONLY', 'heat': warmed['dataHeat'], 'threshold': threshold}

    submitted = run.save('heat-plan-submitted', run.api(path, expected=202, payload={
        'mode': 'heat', 'externalPlanId': run.run_id, 'assignments': plan['assignments'],
    }))
    plan_id = submitted['planId']
    result = run.wait(lambda: run.api('/api/v1/scheduling/plans/' + str(plan_id)),
                      lambda d: d['plan']['status'] in {
                          'COMPLETED', 'PARTIAL_COMPLETED', 'FAILED', 'CANCELLED'}, 'heat-plan-result')
    require(result['plan']['status'] == 'COMPLETED' and result['assignments']
            and all(a['status'] == 'COMPLETED' for a in result['assignments']), '热敏迁移未完成')
    moved = run.snapshot(hot_id)
    require(run.args.heat_target in run.replica_nodes(moved, nodes)
            and 'cluster-hz-1' not in run.replica_nodes(moved, nodes), '迁移后有效副本位置不符')
    require(run.replica_nodes(run.snapshot(cold_id), nodes) == cold_nodes and reads(run, cold) == cold_reads,
            'CIFAR-10 对照数据集发生了位置变化或新增访问')
    after = run.task(moved, COMPARISON)
    evidence(after, CENTRAL, moved, target=run.args.central_node)
    current = evidence(after, IN_PLACE, moved, source=run.args.heat_target, target=previous['target'])
    require(isinstance(current['latencyMs'], (int, float))
            and isinstance(previous['latencyMs'], (int, float))
            and current['latencyMs'] < previous['latencyMs'], '迁移后未观察到路径时延改善')
    require((current['sha256'], current['bytes']) == (previous['sha256'], previous['bytes']),
            '迁移前后输入校验不同')
    for field in ('runtimeImageId', 'resourceOverridesJson'):
        require(after['task'].get(field) == before['task'].get(field), '迁移前后任务配置不同')
    comparison = run.save('heat-path-comparison', {'planId': plan_id, 'before': previous, 'after': current})
    if not run.args.decay_seconds:
        return dict(comparison, status='MIGRATION_VERIFIED_DECAY_PENDING')
    initial = run.snapshot(hot_id)
    require(initial['dataHeat'] > run.args.heat_floor, '起始温度处于下限，无法观察衰减')
    initial_reads = reads(run, hot)
    time.sleep(run.args.decay_seconds)
    run.save('heat-refresh', run.api('/api/v1/datasets/heat-refresh', method='POST'))
    final = run.snapshot(hot_id)
    require(reads(run, hot) == initial_reads, '温度衰减期间存在新增访问')
    dt = lambda value: datetime.strptime(value, '%Y-%m-%dT%H:%M:%SZ')
    hours = (dt(final['heatUpdatedAt']) - dt(initial['heatUpdatedAt'])).total_seconds() / 3600
    floor = run.args.heat_floor
    expected = floor + (initial['dataHeat'] - floor) * 2 ** (-hours / run.args.heat_half_life)
    run.save('decay', {'hours': hours, 'initial': initial['dataHeat'], 'actual': final['dataHeat'],
                       'expected': expected, 'floor': floor, 'halfLifeHours': run.args.heat_half_life})
    require(hours > 0 and final['dataHeat'] < initial['dataHeat'] and
            abs(expected - final['dataHeat']) <= 0.02, '衰减结果与公式不符或等待时间不足')
    return comparison


def access_case(run):
    data = run.dataset('nlpcc2013')
    dataset_id = data['datasetId']
    token = os.getenv('TOPIC4_LIMITED_TOKEN')
    if not token:
        users = run.api('/api/v1/admin/users')
        ids = [u['id'] for u in users if u['username'] == run.args.limited_user]
        require(len(ids) == 1, '无法定位受限用户')
        token = run.api('/api/v1/auth/impersonation', payload={'userId': ids[0]})['token']
    identity = run.save('limited-identity', run.api('/api/v1/auth/me', token=token))
    require(identity['username'] == run.args.limited_user, '受限用户身份不符')
    overview = run.save('access-before', run.api('/api/v1/security/dataset-access', token=token))
    require(any(i['datasetId'] == dataset_id and i['accessible'] is False for i in overview['items']),
            '受限用户已有权限或有效授权，请选用尚未获授权的测试账户')
    payload = run.payload(data, COMPARISON, run.run_id)
    denied_id = run.run_id + '-denied'
    denied = run.save('access-denied', run.api('/api/v1/tasks', payload=payload, token=token,
                                              request_id=denied_id, expected=403))
    require(denied.get('errorCode') == 'DATASET_ACCESS_DENIED', '返回的拒绝原因与用例不符')

    def audit(request_id, action, decision, reason):
        events = run.save('access-audit', run.api('/api/v1/security/access/events',
                                                 query={'requestId': request_id}))
        require(any(e['principal'] == run.args.limited_user and str(e['datasetId']) == str(dataset_id)
                    and e['action'] == action and e['decision'] == decision and e['reason'] == reason
                    for e in events), '缺少与请求对应的授权审计')

    audit(denied_id, 'TASK_CREATE', 'DENIED', 'CROSS_DOMAIN_ACCESS_DENIED')
    grant_id = run.run_id + '-grant'
    grant = run.save('grant-issued', run.api(GRANTS, token=token, request_id=grant_id, expected=201,
                                            payload={'datasetId': dataset_id, 'reason': run.run_id}))
    require(grant['ttlMinutes'] == 60 and grant.get('expiresAt'), '短期授权有效期偏离 60 分钟')
    audit(grant_id, 'GRANT_ISSUE', 'ALLOWED', 'GRANT_ISSUED')
    overview = run.save('access-after', run.api('/api/v1/security/dataset-access', token=token))
    require(any(i['datasetId'] == dataset_id and i['accessible'] and i['grantId'] == grant['grantId']
                for i in overview['items']), '短期授权未生效')
    detail = run.task(data, COMPARISON, token=token, payload=payload)
    evidence(detail, CENTRAL, data)
    evidence(detail, IN_PLACE, data)
    return {'taskId': detail['task']['taskId'], 'grantId': grant['grantId']}


def main():
    cases = {'37': baseline, '38': lambda run: compute_case(run, CENTRAL),
             '39': lambda run: compute_case(run, IN_PLACE), '40': heat_case,
             '41': access_case, '42': speedup}
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('case', choices=cases, help='用例编号末两位')
    parser.add_argument('--base-url', default=os.getenv('TOPIC4_API_URL'),
                        required=not os.getenv('TOPIC4_API_URL'))
    parser.add_argument('--output', help='新建证据目录')
    parser.add_argument('--timeout', type=positive, default=7200, help='单个任务或计划等待上限，秒')
    parser.add_argument('--poll', type=positive, default=10)
    parser.add_argument('--runtime-image-id', type=positive, help='默认使用数据集绑定的镜像')
    parser.add_argument('--resources', type=json.loads, help='资源覆盖 JSON')
    parser.add_argument('--central-node', default='master-40')
    parser.add_argument('--in-place-target', help='用例 39 可选的预期原位计算节点')
    parser.add_argument('--speedup-target', default='cluster-sh-1')
    parser.add_argument('--limited-user', default='owner-a')
    parser.add_argument('--heat-target', default='master-141')
    parser.add_argument('--heat-attempts', type=positive, default=5)
    parser.add_argument('--apply-migration', action='store_true')
    parser.add_argument('--decay-seconds', type=positive, help='无访问衰减观察时长，秒')
    parser.add_argument('--heat-floor', type=float, default=10)
    parser.add_argument('--heat-half-life', type=positive, default=24)
    reservation = parser.add_mutually_exclusive_group()
    reservation.add_argument('--reserve-center', action='store_true', help='预留中心 CPU 后复现用例 39')
    reservation.add_argument('--reservation-dry-run', action='store_true', help='仅在服务端校验资源预留清单')
    parser.add_argument('--kube-ssh', help='执行 kubectl 的 SSH 主机别名，默认使用本地 kubectl')
    parser.add_argument('--reservation-priority-class', default='topic4-rc-47-48',
                        help='资源预留使用的非抢占 PriorityClass')
    args = parser.parse_args()
    if args.resources is not None and not isinstance(args.resources, dict):
        parser.error('--resources 需要 JSON 对象')
    if args.reserve_center or args.reservation_dry_run:
        if args.case != '39':
            parser.error('中心 CPU 预留仅适用于用例 39')
        args.in_place_target = args.in_place_target or 'cluster-sh-1'
        args.runtime_image_id = args.runtime_image_id or 8
        if args.resources is not None and args.resources.get('cpu') != 2:
            parser.error('中心 CPU 预留场景需要申请 2 核 CPU')
        args.resources = args.resources or {'cpu': 2, 'memoryGi': 2}
        signal.signal(signal.SIGTERM, interrupt_on_term)
    if args.decay_seconds and not args.apply_migration:
        parser.error('--decay-seconds 需要同时指定 --apply-migration')
    run = None
    try:
        run = Run(args)
        print('证据目录 {}'.format(run.out), flush=True)
        if args.reservation_dry_run:
            plan(run)
            print('资源预留清单通过服务端试运行')
            return 0
        result = cases[args.case](run)
        status = result.get('status', 'PASSED') if isinstance(result, dict) else 'PASSED'
        summary = {'case': '1.1.1.' + args.case, 'status': status, 'result': result}
        run.save('summary', summary)
        print(json.dumps(summary, ensure_ascii=False, indent=2))
        return 0 if status == 'PASSED' else 2
    except KeyboardInterrupt:
        if run:
            run.save('failure', {'status': 'INTERRUPTED'})
        return 130
    except (OSError, ValueError, KeyError, TypeError, RuntimeError, subprocess.TimeoutExpired) as exc:
        if run:
            run.save('failure', {'status': 'FAILED', 'error': str(exc)})
        print('测试失败：{}'.format(exc), file=sys.stderr)
        return 1


if __name__ == '__main__':
    sys.exit(main())
