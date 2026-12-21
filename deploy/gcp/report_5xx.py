#!/usr/bin/env python3
"""只读查询四个 Cloud Run 服务的请求日志。默认统计北京时间昨天，可指定 --date 或 --hours。"""
import argparse
import collections
import dataclasses
import datetime as dt
import json
import re
import shutil
import subprocess
import time
import urllib.error
import urllib.parse
import urllib.request


BEIJING = dt.timezone(dt.timedelta(hours=8))
GATEWAY = 'cyt-portal-api'
OA = 'cyt-portal-oa-api'
SERVICES = {
    'cyt-common': 'Common',
    'cyt-cs-api': 'CS API',
    GATEWAY: '门户网关（Nginx）',
    OA: 'OA 业务后端',
}
LOG_URL = 'https://logging.googleapis.com/v2/entries:list'
FIELDS = ('nextPageToken,entries(timestamp,insertId,trace,resource/labels,'
          'httpRequest(status,requestMethod,requestUrl,userAgent))')
# deploy/unified/release.py 与 selective_backend.py 还会用 urllib 检查这些共用接口。
PUBLISHER_CHECKS = {
    (GATEWAY, 'GET', '/readyz'),
    (GATEWAY, 'GET', '/oa/api/auth/policy'),
    (OA, 'GET', '/api/auth/policy'),
    (OA, 'POST', '/api/wecom/bot/tasks/redrive'),
    (OA, 'POST', '/api/portal/internal/hr-layout/jobs/dispatch-due'),
}


def window(args, now):
    """返回北京时间的左闭右开区间，今天只统计到查询时刻。"""
    end = now.astimezone(BEIJING).replace(microsecond=0)
    if args.hours is not None:
        if args.hours < 1:
            raise ValueError('--hours 必须为正整数')
        return end - dt.timedelta(hours=args.hours), end
    day = args.date or end.date() - dt.timedelta(days=1)
    start = dt.datetime.combine(day, dt.time.min, tzinfo=BEIJING)
    if start > end:
        raise ValueError('不能查询未来日期')
    return start, min(start + dt.timedelta(days=1), end)


def fetch_page(token, payload):
    """只读请求一页日志，短暂网络故障有限重试，持续失败时终止整份报表。"""
    request = urllib.request.Request(
        LOG_URL + '?' + urllib.parse.urlencode({'fields': FIELDS}),
        data=json.dumps(payload).encode('utf-8'),
        headers={'Authorization': 'Bearer ' + token, 'Content-Type': 'application/json'},
    )
    for attempt in range(4):
        try:
            with urllib.request.urlopen(request, timeout=45) as response:
                return json.load(response)
        except urllib.error.HTTPError as error:
            error.close()
            if error.code not in (429, 500, 502, 503, 504) or attempt == 3:
                raise
        except (urllib.error.URLError, TimeoutError, ConnectionError):
            if attempt == 3:
                raise
        time.sleep(2 ** attempt)


def read_entries(start, end):
    """通过本机 gcloud 身份分页读取生产请求日志，空页也可能带有后续页。"""
    gcloud = shutil.which('gcloud.cmd') or shutil.which('gcloud') or 'gcloud'
    token = subprocess.check_output(
        [gcloud, 'auth', 'print-access-token', '--quiet'], text=True, timeout=45,
    ).strip()
    services = ' OR '.join(f'"{name}"' for name in SERVICES)
    payload = {
        'resourceNames': ['projects/cyt-digital'],
        'filter': (
            'resource.type="cloud_run_revision" log_id("run.googleapis.com/requests") '
            f'resource.labels.service_name=({services}) '
            'httpRequest.status>=500 httpRequest.status<600 '
            f'timestamp>="{start.isoformat()}" timestamp<"{end.isoformat()}"'
        ),
        'pageSize': 1000,
        'orderBy': 'timestamp desc',
    }
    while True:
        page = fetch_page(token, payload)
        yield from page.get('entries', [])
        if not page.get('nextPageToken'):
            return
        payload['pageToken'] = page['nextPageToken']


def is_release_probe(service, request):
    """按 unified 发布器实际访问的服务、方法与精确路径识别，保留发布期间的业务错误。"""
    if service not in (GATEWAY, OA):
        return False
    path = urllib.parse.urlsplit(request.get('requestUrl', '')).path
    method = request.get('requestMethod')
    if service == GATEWAY and path.startswith('/api/oa/'):
        path = path[len('/api/oa'):]
        service = OA
    if service == OA and (method, path) in {('GET', '/release-readyz'), ('POST', '/version.txt')}:
        return True
    client = request.get('userAgent', '')
    if (service, method, path) in PUBLISHER_CHECKS:
        return client.startswith('Python-urllib/')
    # GET 版本文件也可能来自浏览器，只单列已知发布客户端的检查。
    versions = ('/version.txt', '/oa/version.txt') if service == GATEWAY else ('/version.txt',)
    return method == 'GET' and path in versions and client.startswith(('Python-urllib/', 'curl/'))


def trace_id(entry):
    value = (entry.get('trace') or '').rsplit('/', 1)[-1].lower()
    if re.fullmatch('[0-9a-f]{32}', value) and value != '0' * 32:
        return value
    return None


@dataclasses.dataclass
class Row:
    raw: int = 0
    probes: int = 0
    business: int = 0
    minutes: set[dt.datetime] = dataclasses.field(default_factory=set)

    def count(self, minute, probe):
        if probe:
            self.probes += 1
        else:
            self.business += 1
            self.minutes.add(minute)

    def longest(self):
        best = streak = 0
        previous = None
        for minute in sorted(self.minutes):
            adjacent = previous is not None and minute - previous == dt.timedelta(minutes=1)
            streak = streak + 1 if adjacent else 1
            best = max(best, streak)
            previous = minute
        return best


def summarize(entries):
    """每个有效 Trace ID 只计一次。优先保留业务错误，同链路两层均失败时归入 OA。"""
    rows = {service: Row() for service in SERVICES}
    total = Row()
    seen = set()
    failures = {}
    missing = 0
    for entry in entries:
        service = entry['resource']['labels']['service_name']
        request = entry['httpRequest']
        if service not in rows or not 500 <= request['status'] < 600:
            continue
        identity = (service, entry['timestamp'], entry.get('insertId'))
        if entry.get('insertId'):
            if identity in seen:
                continue
            seen.add(identity)
        rows[service].raw += 1
        total.raw += 1
        trace = trace_id(entry)
        if trace is None:
            missing += 1
            trace = missing  # 整数与 Trace 字符串互不冲突，缺失时逐条保留。
        at = dt.datetime.fromisoformat(entry['timestamp'].replace('Z', '+00:00'))
        minute = at.astimezone(BEIJING).replace(second=0, microsecond=0)
        probe = is_release_probe(service, request)
        # 先选业务，再选后端。相同类别按最早请求时间统计，探针不影响业务分钟。
        owner = (probe, service == GATEWAY, minute, service)
        if trace in failures:
            first, previous = failures[trace]
            if probe == previous[0]:
                minute = min(first, minute)
                owner = min(previous, owner)
            elif probe:
                continue
        failures[trace] = minute, owner

    for minute, (probe, _, _, service) in failures.values():
        rows[service].count(minute, probe)
        total.count(minute, probe)
    return rows, total, missing


def report(start, end, entries):
    rows, total, missing = summarize(entries)
    print(f'北京时间 {start:%Y-%m-%d %H:%M:%S} 至 {end:%Y-%m-%d %H:%M:%S}（不含结束时刻）')
    print('| 服务 | 原始 5xx | 重复扣除 | 业务 5xx | 发布探针 5xx | 业务出错分钟数 | 最长连续分钟数 |')
    print('|---|---:|---:|---:|---:|---:|---:|')
    for key, row in [*rows.items(), ('合计', total)]:
        duplicates = row.raw - row.business - row.probes
        print(f'| {SERVICES.get(key, key)} | {row.raw} | {duplicates} | {row.business} | '
              f'{row.probes} | {len(row.minutes)} | {row.longest()} |')
    print(f'同一 Trace ID 只计一次，网关和 OA 同时报错归 OA。缺少有效 Trace ID 的 {missing} 条逐条保留。')
    print('业务分钟按请求日志中的最早时间统计。发布探针按专用路径或共用路径与发布客户端特征识别。')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    group = parser.add_mutually_exclusive_group()
    group.add_argument('--date', type=dt.date.fromisoformat, help='北京时间 YYYY-MM-DD')
    group.add_argument('--hours', type=int, help='最近多少小时')
    args = parser.parse_args()
    try:
        start, end = window(args, dt.datetime.now(dt.timezone.utc))
    except ValueError as error:
        parser.error(str(error))
    report(start, end, read_entries(start, end))


if __name__ == '__main__':
    main()
