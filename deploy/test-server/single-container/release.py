#!/usr/bin/env python3
"""Update both Common interfaces in their single Compose service."""

import argparse
import fcntl
from hashlib import sha256
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
from time import monotonic, sleep
from urllib.request import ProxyHandler, build_opener

ROOT = Path('/opt/1panel/docker/compose')
JAVA = ROOT / 'common-java'
LEGACY = ROOT / 'common-api'
OVERRIDE = JAVA / 'docker-compose.override.yml'
LEGACY_OVERRIDE = LEGACY / 'docker-compose.override.yml'
STATE = Path('/opt/cyt-common/deploy/single-container-state')
MARKER = 'x-cyt-common-single-container'
LEGACY_PROFILE = 'split-runtime-rollback'
HTTP = build_opener(ProxyHandler({}))


def run(*args, timeout=120):
    result = subprocess.run(args, capture_output=True, timeout=timeout)
    if result.returncode:
        raise RuntimeError(f'{args[0]} {args[1]} failed (exit {result.returncode})')
    return result.stdout


def compose(project, *args):
    return ('docker', 'compose', '--project-directory', str(project), '-p', project.name, *args)


def put(path, data):
    if data is None:
        path.unlink(missing_ok=True)
        return
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as stream:
        staged = Path(stream.name)
        try:
            stream.write(data)
            stream.flush()
            os.fsync(stream.fileno())
            staged.replace(path)
        finally:
            staged.unlink(missing_ok=True)


def read(path):
    return path.read_bytes() if path.exists() else None


def container(name, project, service):
    current = json.loads(run('docker', 'container', 'inspect', name))[0]
    labels = current['Config']['Labels'] or {}
    if (labels.get('com.docker.compose.project') != project
            or labels.get('com.docker.compose.service') != service):
        raise RuntimeError(f'{name} does not belong to the expected deployment')
    return current


def inspect_image(ref):
    return json.loads(run('docker', 'image', 'inspect', ref))[0]


def legacy_spec(ref):
    image = inspect_image(ref)['Config']
    service = json.loads(run(*compose(LEGACY, '--profile', LEGACY_PROFILE),
                             'config', '--format', 'json'))['services']['api']
    entrypoint = service.get('entrypoint')
    command = service.get('command')
    if command is None and entrypoint is None:
        command = image.get('Cmd')
    if entrypoint is None:
        entrypoint = image.get('Entrypoint')
    command = (entrypoint or []) + (command or [])
    environment = dict(item.split('=', 1) for item in image.get('Env', []) if '=' in item)
    environment.update({name: value for name, value in service['environment'].items() if value is not None})
    if not command:
        raise RuntimeError('Legacy Common has no startup command')
    return json.dumps({'command': command, 'environment': environment}, sort_keys=True).encode()


def checked_ref(ref, repository):
    pattern = rf'192\.168\.1\.182:5000/{repository}(?:@sha256:[0-9a-f]{{64}}|:[A-Za-z0-9_.-]+)'
    if not re.fullmatch(pattern, ref):
        raise RuntimeError('Unexpected Common release image reference')
    return ref


def probes():
    deadline = monotonic() + 60
    while monotonic() < deadline:
        try:
            with HTTP.open('http://127.0.0.1:8085/health', timeout=5) as response:
                legacy = json.load(response)
            with HTTP.open('http://127.0.0.1:8088/health', timeout=5) as response:
                java = json.load(response)
            if (legacy.get('ok') is True and legacy.get('env') == 'test'
                    and java.get('ok') is True and java.get('database') == 'postgresql'):
                return
        except (OSError, ValueError):
            pass
        sleep(2)
    raise RuntimeError('Common Java or legacy API health check failed')


def up_java():
    run(*compose(JAVA), 'up', '-d', '--no-deps', '--no-build', '--pull', 'never',
        '--wait', '--wait-timeout', '150', 'app', timeout=180)


def stop_and_confirm(info):
    ident = info['Id']
    run('docker', 'stop', '--timeout', '30', ident, timeout=50)
    state = json.loads(run('docker', 'container', 'inspect', ident))[0]['State']
    if state['Running'] or state['Status'] != 'exited':
        raise RuntimeError('Common container has not stopped')
    print(f"Confirmed stop of {info['Name']} ({ident[:12]})", flush=True)


def prune_combined_images(keep):
    """删除不再被任何容器引用的旧组合镜像，避免每次发布都留一份。"""
    refs = run('docker', 'image', 'ls', '--filter', 'reference=cyt-common:*',
               '--filter', 'label=group.cyt.common.combined=true',
               '--format', '{{.Repository}}:{{.Tag}}').decode().split()
    for ref in refs:
        if ref in keep or run('docker', 'container', 'ls', '-aq',
                              '--filter', f'ancestor={ref}').strip():
            continue
        run('docker', 'rmi', ref, timeout=60)


def cleanup(old_legacy, keep):
    """发布成功后清理旧容器和旧镜像；清理失败只告警，不改变发布结论。"""
    if old_legacy:
        try:
            run('docker', 'rm', old_legacy['Id'])
        except (RuntimeError, subprocess.TimeoutExpired) as exc:
            print(f'WARNING: 旧 Common 容器未清理: {exc}', flush=True)
    try:
        prune_combined_images(keep)
    except (RuntimeError, subprocess.TimeoutExpired) as exc:
        print(f'WARNING: 旧 Common 组合镜像未清理: {exc}', flush=True)


def switch(java_ref, legacy_ref, *, activate):
    original = read(OVERRIDE)
    old_legacy_override = read(LEGACY_OVERRIDE)
    prior = json.loads(original).get(MARKER) if original else None
    if prior is None and (not activate or original is not None or old_legacy_override is not None):
        raise RuntimeError('Common rollout needs explicit activation and a valid baseline')
    old_java = container('cyt-common-java', 'common-java', 'app')
    old_legacy = None if prior else container('cyt-common-api', 'common-api', 'api')
    java_ref = checked_ref(java_ref or (prior['java'] if prior else old_java['Config']['Image']),
                           'cyt-common-java')
    legacy_ref = checked_ref(legacy_ref or (prior['legacy'] if prior else old_legacy['Config']['Image']),
                             'cyt-common-api')
    java_image = inspect_image(java_ref)
    java_id = java_image['Id']
    legacy_id = inspect_image(legacy_ref)['Id']
    args_id = sha256(f'{java_id}\n{legacy_id}'.encode()).hexdigest()[:20]
    tag = f'cyt-common:single-{args_id}'
    revision = (java_image['Config'].get('Labels') or {}).get('org.opencontainers.image.revision')
    labels = ['--label', f'org.opencontainers.image.revision={revision}'] if revision else []
    run('docker', 'build', '--tag', tag, *labels, '--build-arg', f'JAVA_IMAGE={java_ref}',
        '--build-arg', f'LEGACY_IMAGE={legacy_ref}', str(Path(__file__).resolve().parent), timeout=800)
    runtime_id = inspect_image(tag)['Id']
    spec = legacy_spec(legacy_ref)
    STATE.mkdir(mode=0o700, exist_ok=True)
    spec_path = STATE / ('legacy-' + sha256(spec).hexdigest() + '.json')
    if not spec_path.exists():
        put(spec_path, spec)
    aliases = ['cyt-common-api', 'api']
    pending = {
        MARKER: {'java': java_ref, 'legacy': legacy_ref},
        'services': {'app': {
            'image': tag,
            'ports': ['8085:8080'],
            'stop_grace_period': '30s',
            'networks': {
                'default': None,
                'legacy-default': {'aliases': aliases},
                'legacy-shared': {'aliases': aliases},
            },
            'volumes': [f'{spec_path}:/run/cyt-common/legacy.json:ro'],
        }},
        'networks': {
            'legacy-default': {'external': True, 'name': 'common-api_default'},
            'legacy-shared': {'external': True, 'name': '1panel-network'},
        },
    }
    updated = (json.dumps(pending, indent=2) + '\n').encode()
    retired = (json.dumps({'services': {'api': {'profiles': [LEGACY_PROFILE]}}}, indent=2) + '\n').encode()
    if read(OVERRIDE) != original or read(LEGACY_OVERRIDE) != old_legacy_override:
        raise RuntimeError('Common Compose configuration changed while building the image')

    probes()
    attempted_app = False
    legacy_stopped = False
    try:
        if old_legacy:
            legacy_stopped = True
            stop_and_confirm(old_legacy)
            put(LEGACY_OVERRIDE, retired)
        put(OVERRIDE, updated)
        effective = json.loads(run(*compose(JAVA), 'config', '--format', 'json'))
        service = effective['services']['app']
        ports = {(entry['published'], entry['target']) for entry in service.get('ports', [])}
        if service.get('image') != tag or not {('8085', 8080), ('8088', 8189)} <= ports:
            raise RuntimeError('Common existing endpoint bindings were not preserved')
        if container('cyt-common-java', 'common-java', 'app')['Id'] != old_java['Id']:
            raise RuntimeError('Common app changed during rollout')
        stop_and_confirm(old_java)
        attempted_app = True
        up_java()
        updated_java = container('cyt-common-java', 'common-java', 'app')
        if updated_java['Image'] != runtime_id:
            raise RuntimeError('Common did not start the intended combined image')
        probes()
    except (Exception, KeyboardInterrupt):
        if read(OVERRIDE) not in (original, updated) or read(LEGACY_OVERRIDE) not in (old_legacy_override, retired):
            raise RuntimeError('A Common Compose file changed during rollout; automatic rollback stopped') from None
        put(OVERRIDE, original)
        put(LEGACY_OVERRIDE, old_legacy_override)
        if attempted_app:
            if run(*compose(JAVA), 'ps', '-q', 'app').strip():
                stop_and_confirm(container('cyt-common-java', 'common-java', 'app'))
            if prior and old_java['Config']['Image'] == tag and old_java['Image'] != runtime_id:
                run('docker', 'tag', old_java['Image'], tag)
            up_java()
        if legacy_stopped:
            run('docker', 'start', old_legacy['Id'])
        try:
            probes()
        except Exception:
            # 回滚后的健康检查失败不能覆盖原始的发布失败原因。
            print('WARNING: 回滚后健康检查未通过，请人工确认旧版本状态', flush=True)
        raise
    cleanup(old_legacy, {tag, old_java['Config']['Image']})
    print('Common single-container release verified on both original ports.', flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--activate', action='store_true')
    parser.add_argument('--java')
    parser.add_argument('--legacy')
    args = parser.parse_args()
    try:
        with open('/run/lock/cyt-common-single-deploy.lock', 'a') as lock:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            switch(args.java, args.legacy, activate=args.activate)
    except (OSError, RuntimeError, subprocess.TimeoutExpired, ValueError, KeyError) as exc:
        parser.exit(1, f'Common release stopped: {exc}\n')


if __name__ == '__main__':
    main()
