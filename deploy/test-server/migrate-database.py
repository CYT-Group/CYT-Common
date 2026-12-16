#!/usr/bin/env python3
"""Run Common's versioned PostgreSQL changes before replacing the application."""
import argparse
from contextlib import contextmanager
from datetime import datetime
from hashlib import sha256
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
from urllib.parse import urlsplit


FLYWAY_IMAGE = 'flyway/flyway:11.20.2-alpine'
MIGRATION_PATH = Path('CYT-Common-API/src/main/resources/db/migration')
LEGACY_MIGRATIONS = {
    'V1__gateway.sql': (1,),
    'V2__query_indexes.sql': (2,),
    'V3__wecom_approvals.sql': (3,),
    'V4__service_kind.sql': (4,),
    'V5__custom_response_contract.sql': (5,),
    'V6__discord_gateway.sql': (6,),
    'V7__payment_dispute_closures.sql': (7,),
    'V8__shopify_dispute_read.sql': (8,),
}
NAME = re.compile(r'V(\d{8})_(\d{3})__([a-z][a-z0-9_]*)\.sql\Z')
COMMANDS = ('migrate', 'info', 'validate', 'lint')
FLYWAY_OPTIONS = (
    '-locations=filesystem:/flyway/sql', '-encoding=UTF-8',
    '-cleanDisabled=true', '-baselineOnMigrate=false',
    '-validateOnMigrate=true', '-validateMigrationNaming=true',
    '-failOnMissingLocations=true', '-outOfOrder=false',
    '-ignoreMigrationPatterns=', '-placeholderReplacement=false',
    '-connectRetries=10',
)

# This test database received two grants before main, then the snapshot and
# quota changes after its Dec 14 watermark. These names are immutable history.
# Keep both grant versions, but never run the two late changes a second time.
# (source, installed file, keep source as well, SHA-256 of the released SQL)
TEST_HISTORY = (
    ('V20261216_001__portal_wecom_document_creation.sql',
     'V20261214_001__portal_wecom_document_creation.sql', True,
     'b4d25b9cd7d87000f920231c283cc809952e9f88e57c90522c4be6e8c2203bdf'),
    ('V20261216_004__grant_portal_and_oa_meeting_rooms.sql',
     'V20261208_001__grant_portal_and_oa_meeting_rooms.sql', True,
     'c92ec01aeb86911cb2f17b90485ad4449bab957b4fa2a131f06daba91bd40af3'),
    ('V20261209_001__wecom_member_search_snapshot.sql',
     'V20261215_901__wecom_member_search_snapshot.sql', False,
     '2b572d9789d9609a82bb78f1d1f1a9e977592cead1fa97406c0cad21d190750e'),
    ('V20261211_001__raise_drive_nas_list_quota.sql',
     'V20261215_902__raise_drive_nas_list_quota.sql', False,
     '054fa5d4b7bf49c4a472a63fed3f76b80beb29557f8de7e7ef1655a2bf790797'),
)


def sql_identity(name):
    version, description = name[1:-4].split('__', 1)
    return version.replace('_', '.'), description.replace('_', ' ')


def uses_test_history(report):
    """Match only the known divergent test history, never a URL or a DB name."""
    try:
        rows = report['migrations']
        if not isinstance(rows, list) or report.get('exception') or report.get('error'):
            raise ValueError
        states = {row['version']: (row['description'], row['state'], row['type']) for row in rows}
        if len(states) != len(rows):
            raise ValueError
    except (KeyError, TypeError, ValueError):
        raise ValueError('无法识别 Flyway 历史，停止发布') from None
    aliases = dict(sql_identity(dst) for _, dst, _, _ in TEST_HISTORY)
    if not states.keys() & aliases.keys():
        return False
    for version, description in aliases.items():
        if states.get(version) != (description, 'Missing', 'SQL'):
            raise ValueError('测试库特殊版本缺失或冲突：' + version)
    for source, _, keep, _ in TEST_HISTORY:
        if not keep:
            version, description = sql_identity(source)
            if states.get(version) != (description, 'Ignored', 'SQL'):
                raise ValueError('测试库同时包含不兼容的迁移版本：' + version)
    return True


@contextmanager
def test_history_directory(files):
    """Create a read-only Flyway input without editing the checkout or database."""
    contents = {path.name: path.read_bytes() for path in files}
    for source, installed, keep, digest in TEST_HISTORY:
        if installed in contents or source not in contents or sha256(contents[source]).hexdigest() != digest:
            raise ValueError('测试库已发布 SQL 缺失、被修改或版本冲突：' + source)
        contents[installed] = contents[source]
        if not keep:
            del contents[source]
    with tempfile.TemporaryDirectory(prefix='cyt-common-flyway-') as directory:
        for name, data in contents.items():
            (Path(directory) / name).write_bytes(data)
        check_migrations(directory)
        yield Path(directory)


def check_migrations(directory):
    """Check filenames and encoding without Docker or a database connection."""
    directory = Path(directory)
    if not directory.is_dir():
        raise ValueError('缺少 SQL 迁移目录：' + str(directory))
    files = [path for path in directory.rglob('*')
             if path.is_file() and path.suffix.lower() == '.sql']
    if not files:
        raise ValueError('迁移目录中没有版本 SQL')
    versions = {}
    for path in files:
        if path.parent != directory:
            raise ValueError('SQL 必须直接放在迁移目录：' + path.name)
        if path.name in LEGACY_MIGRATIONS:
            version = LEGACY_MIGRATIONS[path.name]
        else:
            match = NAME.fullmatch(path.name)
            if not match:
                raise ValueError('保留现有历史迁移文件名。新增 SQL 命名为 VYYYYMMDD_NNN__英文说明.sql：' + path.name)
            datetime.strptime(match[1], '%Y%m%d')
            version = (int(match[1]), int(match[2]))
            if version[1] == 0:
                raise ValueError('迁移版本序号不能为 000：' + path.name)
        if version in versions:
            raise ValueError('迁移版本重复：' + path.name)
        content = path.read_bytes()
        if content.startswith(b'\xef\xbb\xbf'):
            raise ValueError('SQL 使用 UTF-8 无 BOM：' + path.name)
        text = content.decode('utf-8')
        if not text.strip():
            raise ValueError('迁移 SQL 不能为空：' + path.name)
        if '\r' in text:
            raise ValueError('SQL 使用 LF 换行：' + path.name)
        versions[version] = path
    return [versions[version] for version in sorted(versions)]


def database_environment(container):
    """Use the same PostgreSQL container as Compose; never print its environment."""
    result = subprocess.run(['docker', 'inspect', container], check=True,
                            capture_output=True, text=True, timeout=15)
    try:
        info = json.loads(result.stdout)[0]
        running = info['State']['Running']
        values = dict(item.split('=', 1) for item in info['Config']['Env'] if '=' in item)
    except (KeyError, IndexError, TypeError, json.JSONDecodeError) as error:
        raise ValueError('无法读取数据库容器配置') from error
    if not running:
        raise ValueError('Common 数据库容器未运行')
    for key in ('POSTGRES_DB', 'POSTGRES_USER', 'POSTGRES_PASSWORD'):
        if not values.get(key):
            raise ValueError('数据库容器缺少配置：' + key)
    database = values['POSTGRES_DB']
    if not re.fullmatch(r'[A-Za-z0-9_]+', database):
        raise ValueError('数据库名称只允许字母、数字和下划线')
    return {
        'FLYWAY_URL': 'jdbc:postgresql://127.0.0.1:5432/' + database,
        'FLYWAY_USER': values['POSTGRES_USER'],
        'FLYWAY_PASSWORD': values['POSTGRES_PASSWORD'],
    }


def external_database_environment(stream):
    """Read the resolved app configuration without logging it."""
    try:
        config = json.load(stream)['services']['app']['environment']
        url = config['POSTGRES_URL']
        user = config['POSTGRES_USERNAME']
        password = config['POSTGRES_PASSWORD']
        if config['ENV'] != 'test' or not url.startswith('jdbc:postgresql://'):
            raise ValueError
        endpoint = urlsplit(url.removeprefix('jdbc:'))
        if (not endpoint.hostname or endpoint.hostname == 'db' or endpoint.username
                or not re.fullmatch(r'/[A-Za-z0-9_]+', endpoint.path)
                or endpoint.port == 0 or not user or not password):
            raise ValueError
    except (KeyError, TypeError, AttributeError, ValueError):
        raise ValueError('Common 外部 PostgreSQL 测试配置无效') from None
    return {'FLYWAY_URL': url, 'FLYWAY_USER': user, 'FLYWAY_PASSWORD': password}


def flyway_command(container, directory, image, command):
    if command not in ('migrate', 'info', 'validate'):
        raise ValueError('只允许 migrate、info、validate；不提供 clean、repair 或 baseline')
    network = 'container:' + container if container else 'host'
    args = ['docker', 'run', '--rm', '--network', network,
            '--volume', str(Path(directory).resolve()) + ':/flyway/sql:ro']
    for key in ('FLYWAY_URL', 'FLYWAY_USER', 'FLYWAY_PASSWORD'):
        # Only variable names enter argv; credentials stay in the child environment.
        args.extend(['--env', key])
    return args + [image, *FLYWAY_OPTIONS, command]


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--root', type=Path, required=True)
    parser.add_argument('--migrations-dir', type=Path)
    database = parser.add_mutually_exclusive_group()
    database.add_argument('--database-container', default=os.environ.get(
        'COMMON_DATABASE_CONTAINER', 'cyt-common-java-db'))
    database.add_argument('--external-compose-stdin', action='store_true')
    parser.add_argument('--network-container', help='外部数据库迁移使用的应用容器网络')
    parser.add_argument('command', nargs='?', default='migrate', choices=COMMANDS)
    args = parser.parse_args(argv)
    if args.network_container and not args.external_compose_stdin:
        parser.error('--network-container 只能与 --external-compose-stdin 一起使用')
    directory = args.migrations_dir or args.root / MIGRATION_PATH
    files = check_migrations(directory)
    print('==> SQL 迁移目录：' + str(directory) + '；版本文件：' + str(len(files)), flush=True)
    if args.command == 'lint':
        return
    # A CI worker's unrelated FLYWAY_TARGET/SCHEMAS/etc must not alter the release.
    environment = {key: value for key, value in os.environ.items()
                   if not key.upper().startswith('FLYWAY_')}
    container = args.database_container
    if args.external_compose_stdin:
        environment.update(external_database_environment(sys.stdin))
        container = args.network_container
    else:
        environment.update(database_environment(container))
    image = os.environ.get('COMMON_FLYWAY_IMAGE', FLYWAY_IMAGE)

    def run(location):
        subprocess.run(flyway_command(container, location, image, args.command),
                       env=environment, check=True)

    # Explicit SQL directories are already resolved by their caller. Normal
    # releases inspect history using the same connection and network as migrate.
    if not args.migrations_dir:
        probe = flyway_command(container, directory, image, 'info')
        probe.insert(-1, '-outputType=json')
        result = subprocess.run(probe, env=environment, check=True, capture_output=True)
        try:
            report = json.loads(result.stdout)
        except (ValueError, UnicodeError):
            raise ValueError('Flyway 历史查询未返回有效 JSON') from None
        if uses_test_history(report):
            print('==> 已识别 CYT 测试库历史，按原版本严格校验', flush=True)
            with test_history_directory(files) as resolved:
                run(resolved)
            return
    run(directory)


if __name__ == '__main__':
    try:
        main()
    except (ValueError, OSError, subprocess.SubprocessError) as error:
        # Do not serialize container inspection output or the credential environment.
        if isinstance(error, subprocess.CalledProcessError):
            detail = '子进程退出码 ' + str(error.returncode)
        else:
            detail = str(error)
        raise SystemExit('Common 数据库迁移失败：' + detail) from None
