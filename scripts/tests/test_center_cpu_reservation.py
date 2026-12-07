import subprocess
import sys
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import center_cpu_reservation as reservation


class ReservationTest(unittest.TestCase):
    def setUp(self):
        self.run_info = Mock(args=SimpleNamespace(in_place_target='cluster-sh-1'))
        self.manifest = {'items': [{'metadata': {'name': 'this-run-only'}}]}

    def test_cpu_accounts_for_restartable_init_and_overhead(self):
        def container(cpu, **options):
            return dict(options, resources={'requests': {'cpu': cpu}})

        spec = {'containers': [container('2')],
                'initContainers': [container('500m', restartPolicy='Always'), container('3')],
                'overhead': {'cpu': '25m'}}
        self.assertEqual(reservation.pod_cpu(spec), 3525)

    def test_releases_after_binding(self):
        self.run_info.api.return_value = [{'state': 'PREPARING', 'targetNode': 'cluster-sh-1',
                                           'boundAt': '2026-12-01 15:39'}]
        with patch.object(reservation, 'plan', return_value=self.manifest), \
             patch.object(reservation, 'idle_cluster'), \
             patch.object(reservation, 'free_cpu', return_value={'master-40': 25, 'master-215': 25}), \
             patch.object(reservation, 'kubectl') as kubectl:
            self.run_info.save.side_effect = lambda label, data: data
            with reservation.reserve_center(self.run_info):
                reservation.wait_for_binding(self.run_info, '/api/v1/tasks/123')
            self.assertEqual(kubectl.call_args[0][1:6],
                             ('delete', 'pod', '-n', reservation.NAMESPACE, 'this-run-only'))

    def test_partial_create_failure_still_attempts_cleanup(self):
        with patch.object(reservation, 'plan', return_value=self.manifest), \
             patch.object(reservation, 'idle_cluster'), \
             patch.object(reservation, 'kubectl', side_effect=[RuntimeError('create failed'),
                                                               subprocess.TimeoutExpired('kubectl', 35),
                                                               b'']) as kubectl:
            with self.assertRaisesRegex(RuntimeError, 'create failed'):
                with reservation.reserve_center(self.run_info):
                    self.fail('reservation failed before task submission')
            self.assertEqual([call[0][1] for call in kubectl.call_args_list],
                             ['create', 'delete', 'delete'])

    def test_interrupt_during_binding_still_releases_pods(self):
        with patch.object(reservation, 'plan', return_value=self.manifest), \
             patch.object(reservation, 'idle_cluster'), \
             patch.object(reservation, 'free_cpu', return_value={'master-40': 25, 'master-215': 25}), \
             patch.object(reservation, 'kubectl') as kubectl:
            self.run_info.save.side_effect = lambda label, data: data
            with self.assertRaises(KeyboardInterrupt):
                with reservation.reserve_center(self.run_info):
                    raise KeyboardInterrupt
            self.assertEqual(kubectl.call_args[0][1], 'delete')
