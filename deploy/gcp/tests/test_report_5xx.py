"""四服务请求日志报表测试，使用合成日志，不访问云端。"""
import datetime as dt
import importlib.util
import io
import pathlib
import types
import unittest
import unittest.mock


SCRIPT = pathlib.Path(__file__).resolve().parents[1] / 'report_5xx.py'
SPEC = importlib.util.spec_from_file_location('report_5xx', SCRIPT)
report = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(report)


def entry(service, trace, minute=0, method='GET', path='/api/orders', agent='Mozilla/5.0', status=503):
    timestamp = dt.datetime(2026, 12, 20, 16, tzinfo=dt.timezone.utc) + dt.timedelta(minutes=minute)
    return {
        'timestamp': timestamp.isoformat().replace('+00:00', 'Z'),
        'resource': {'labels': {'service_name': service}},
        'trace': trace,
        'httpRequest': {'requestMethod': method, 'requestUrl': 'https://example.test' + path,
                        'status': status, 'userAgent': agent},
    }


class ReportTests(unittest.TestCase):
    def test_gateway_oa_and_probes(self):
        events = [
            entry(report.GATEWAY, 'projects/test/traces/' + 'a' * 32, 1, 'POST', '/api/portal/analytics/track'),
            entry(report.OA, 'A' * 32, 1, 'POST', '/api/portal/analytics/track'),
            entry(report.OA, 'b' * 32, 3, 'POST', '/version.txt'),
            entry(report.GATEWAY, 'c' * 32, 4, 'GET', '/api/oa/release-readyz?check=true'),
            entry(report.OA, 'c' * 32, 4, 'GET', '/release-readyz'),
            entry(report.OA, 'd' * 32, 5, 'GET', '/release-readyz'),
        ]
        for order in (events, reversed(events)):
            rows, total, missing = report.summarize(order)
            self.assertEqual((total.raw, total.business, total.probes, missing), (6, 1, 3, 0))
            self.assertEqual((rows[report.GATEWAY].raw, rows[report.GATEWAY].business), (2, 0))
            self.assertEqual((rows[report.OA].raw, rows[report.OA].business, rows[report.OA].probes), (4, 1, 3))
            self.assertEqual((len(total.minutes), total.longest()), (1, 1))

    def test_gateway_only_and_consecutive_minutes_across_hour(self):
        events = [entry(report.GATEWAY, f'{index:032x}', minute, status=502)
                  for index, minute in enumerate([59, 60, 60, 61, 65], 1)]
        events.extend([entry('cyt-cs-api', 'd' * 32, 60), entry('cyt-common', 'e' * 32, 62)])
        rows, total, _ = report.summarize(events)
        gateway = rows[report.GATEWAY]
        self.assertEqual((gateway.business, len(gateway.minutes), gateway.longest()), (5, 4, 3))
        self.assertEqual((total.business, len(total.minutes), total.longest()), (7, 5, 4))

    def test_earliest_minute_across_layers_and_same_layer_retries(self):
        events = [entry(report.OA, 'f' * 32, 2), entry(report.OA, 'f' * 32, 1),
                  entry(report.GATEWAY, 'f' * 32, 0)]
        rows, total, _ = report.summarize(events)
        self.assertEqual((total.raw, total.business, rows[report.OA].business), (3, 1, 1))
        self.assertEqual(total.minutes, {dt.datetime(2026, 12, 21, tzinfo=report.BEIJING)})

    def test_missing_trace_does_not_merge_distinct_requests(self):
        events = [entry(report.OA, trace) for trace in (None, '', '0' * 32, 'invalid', None)]
        del events[0]['trace']
        events[0]['insertId'] = 'same-log-entry'
        events.append(events[0].copy())
        _, total, missing = report.summarize(events)
        self.assertEqual((total.raw, total.business, missing), (5, 5, 5))

    def test_narrow_probe_rules_and_unrelated_statuses(self):
        events = [
            entry(report.OA, None, path='/release-readyz/extra'),
            entry(report.OA, None, method='POST', path='/release-readyz'),
            entry(report.OA, None, path='/version.txt'),
            entry(report.OA, None, path='/api/auth/policy'),
            entry('cyt-common', None, path='/release-readyz'),
            entry('cyt-cs-api', None, method='POST', path='/version.txt'),
            entry(report.GATEWAY, None, path='/api/oa/version.txt', agent='Python-urllib/3.11'),
            entry(report.GATEWAY, None, path='/oa/version.txt', agent='curl/8.0'),
            entry(report.GATEWAY, None, status=404),
            entry('other-service', None),
        ]
        _, total, _ = report.summarize(events)
        self.assertEqual((total.raw, total.business, total.probes), (8, 6, 2))

    def test_business_is_preserved_on_mixed_trace(self):
        events = [entry(report.OA, 'a' * 32, path='/release-readyz'), entry(report.OA, 'a' * 32, 4)]
        for order in (events, reversed(events)):
            _, total, _ = report.summarize(order)
            self.assertEqual((total.business, total.probes), (1, 0))
            self.assertEqual(total.minutes, {dt.datetime(2026, 12, 21, 0, 4, tzinfo=report.BEIJING)})

    def test_shared_endpoints_require_publisher_client_and_correct_method(self):
        events = [
            entry(report.GATEWAY, 'a' * 32, path='/oa/api/auth/policy', agent='Python-urllib/3.11'),
            entry(report.OA, 'a' * 32, path='/api/auth/policy', agent='Python-urllib/3.11'),
            entry(report.OA, 'b' * 32, path='/api/auth/policy', agent='Mozilla/5.0'),
            entry(report.GATEWAY, 'c' * 32, path='/readyz', agent='Python-urllib/3.11'),
            entry(report.OA, 'd' * 32, path='/api/wecom/bot/tasks/redrive', agent='Python-urllib/3.11'),
            entry(report.OA, 'e' * 32, method='POST', path='/api/wecom/bot/tasks/redrive', agent='CloudScheduler'),
        ]
        _, total, _ = report.summarize(events)
        self.assertEqual((total.raw, total.business, total.probes), (6, 3, 2))

    def test_empty_report_keeps_all_labels_without_exposing_request_details(self):
        now = dt.datetime(2026, 12, 21, tzinfo=report.BEIJING)
        with unittest.mock.patch('sys.stdout', new_callable=io.StringIO) as output:
            report.report(now - dt.timedelta(hours=1), now, [])
            text = output.getvalue()
        self.assertIn('门户网关（Nginx）', text)
        self.assertIn('OA 业务后端', text)
        self.assertIn('| 合计 | 0 | 0 | 0 | 0 | 0 | 0 |', text)

    def test_dates_use_beijing_day_and_rolling_hours(self):
        now = dt.datetime(2026, 12, 20, 18, 30, tzinfo=dt.timezone.utc)
        args = types.SimpleNamespace(date=None, hours=None)
        yesterday = dt.datetime(2026, 12, 20, tzinfo=report.BEIJING)
        today = yesterday + dt.timedelta(days=1)
        self.assertEqual(report.window(args, now), (yesterday, today))
        args.date = today.date()
        self.assertEqual(report.window(args, now), (today, now))
        args.date = None
        args.hours = 24
        self.assertEqual(report.window(args, now), (now - dt.timedelta(hours=24), now))
        args.hours = 0
        with self.assertRaises(ValueError):
            report.window(args, now)

    @unittest.mock.patch.object(report.subprocess, 'check_output', return_value='fixture')
    def test_empty_page_with_continuation_and_no_partial_report_on_error(self, _auth):
        end = dt.datetime(2026, 12, 21, tzinfo=report.BEIJING)
        start = end - dt.timedelta(days=1)
        pages = [{'nextPageToken': 'next'}, {'entries': [entry(report.OA, None)]}]
        with unittest.mock.patch.object(report, 'fetch_page', side_effect=pages) as fetch:
            entries = list(report.read_entries(start, end))
            self.assertEqual(len(entries), 1)
            query = fetch.call_args.args[1]
            self.assertEqual(query['pageToken'], 'next')
            self.assertIn('timestamp>="2026-12-20T00:00:00+08:00"', query['filter'])
            self.assertIn('timestamp<"2026-12-21T00:00:00+08:00"', query['filter'])
            self.assertIn('log_id("run.googleapis.com/requests")', query['filter'])
        pages = [{'entries': entries, 'nextPageToken': 'next'}, TimeoutError()]
        with unittest.mock.patch.object(report, 'fetch_page', side_effect=pages), \
                unittest.mock.patch('sys.stdout', new_callable=io.StringIO) as output:
            with self.assertRaises(TimeoutError):
                report.report(start, end, report.read_entries(start, end))
            self.assertEqual(output.getvalue(), '')


if __name__ == '__main__':
    unittest.main()
