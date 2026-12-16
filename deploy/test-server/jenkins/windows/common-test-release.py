
"""Publish the tracked Common main checkout to the test server for local Jenkins."""
import os
from pathlib import Path
import re
import shlex
import subprocess
import tarfile
import tempfile
from local_dist import build_frontend, common_test_dockerfile, tool

REPO = "https://github.com/CYT-Group/CYT-Common.git"
GIT = r"D:\Git\cmd\git.exe"
SSH = r"C:\Windows\System32\OpenSSH\ssh.exe"
SERVER = "lrb@192.168.1.182"

def enabled(name, default):
    value = os.environ.get(name, default).strip().lower()
    if value not in ("true", "false"):
        raise SystemExit(f"Invalid {name} value")
    return value

def main():
    branch = os.environ.get("BRANCH", "main").strip()
    if branch != "main":
        raise SystemExit("This Common test job publishes main")
    build = os.environ["BUILD_NUMBER"]
    if not re.fullmatch(r"[0-9]+", build):
        raise SystemExit("Invalid Jenkins build number")
    verify = enabled("VERIFY_ONLY", "true")
    push_only = enabled("SKIP_DEPLOY", "false")
    release_sha = os.environ.get("RELEASE_SHA", "").strip().lower()
    if release_sha and not re.fullmatch(r"[0-9a-f]{7,40}", release_sha):
        raise SystemExit("Invalid expected commit")
    git_env = dict(os.environ, GIT_TERMINAL_PROMPT="0", GCM_INTERACTIVE="Never")
    workspace = Path(os.environ["WORKSPACE"]).resolve(strict=True)
    long_path_prefix = '\\\\?\\'
    with tempfile.TemporaryDirectory(prefix="common-main-", dir=long_path_prefix + str(workspace)) as extended_work:
        work = extended_work.removeprefix(long_path_prefix)
        checkout = Path(work) / "checkout.git"
        subprocess.run([GIT, "init", "--quiet", "--bare", str(checkout)], env=git_env, check=True)
        fetch = [GIT, "--git-dir", str(checkout), "fetch", "--quiet", "--no-tags", "--depth=1"]
        try:
            subprocess.run([GIT, "-c", "http.sslBackend=openssl", "-c", "http.version=HTTP/1.1",
                            *fetch[1:], REPO, "refs/heads/main"], env=git_env, check=True, timeout=90)
        except (subprocess.CalledProcessError, subprocess.TimeoutExpired):
            cache = Path(__file__).resolve().parent / "validated-main-cache.git"
            if not re.fullmatch(r"[0-9a-f]{40}", release_sha) or not cache.is_dir():
                raise
            cached_sha = subprocess.check_output([GIT, "--git-dir", str(cache), "rev-parse", "refs/heads/main"],
                                                 env=git_env, text=True).strip()
            if cached_sha != release_sha:
                raise
            print("GitHub fetch failed; using the locally verified pinned main commit.", flush=True)
            subprocess.run([*fetch, cache.as_uri(), "refs/heads/main"], env=git_env, check=True, timeout=60)
        sha = subprocess.check_output([GIT, "--git-dir", str(checkout), "rev-parse", "FETCH_HEAD"],
                                      env=git_env, text=True).strip()
        if not re.fullmatch(r"[0-9a-f]{40}", sha) or not sha.startswith(release_sha):
            raise SystemExit(f"Remote main does not match expected commit {release_sha}")
        archive = Path(work) / "common-main.tar"
        subprocess.run([GIT, "--git-dir", str(checkout), "archive", "--format=tar", "-o", str(archive), sha],
                       env=git_env, check=True, timeout=90)
        print(f"Common test | main @ {sha}", flush=True)
        print(f"Jenkins #{build}; verify_only={verify}; push_only={push_only}", flush=True)
        payload = archive
        if verify == "false":
            source = Path(work) / "source"
            with tarfile.open(archive) as source_archive:
                source_archive.extractall(source, filter="data")
            frontend = source / "CYT-Common-Frontend"
            build_frontend(frontend)
            subprocess.run([tool("node"), "scripts/sync-backend.mjs"], cwd=frontend, check=True)
            backend = source / "CYT-Common-API"
            subprocess.run([tool("mvn"), "-B", "-q", "-Dmaven.test.skip=true", "-Dfmt.skip=true", "package"],
                           cwd=backend, check=True)
            jar = backend / "target/common-api-1.0.0-SNAPSHOT.jar"
            dockerfile = Path(work) / "Dockerfile"
            dockerfile.write_text(common_test_dockerfile(source), encoding="utf-8", newline="\n")
            payload = Path(work) / "common-prebuilt.tar"
            with tarfile.open(payload, "w") as package:
                with tarfile.open(archive) as source_archive:
                    for member in source_archive:
                        if member.isfile() and not member.name.startswith("CYT-Common-Frontend/"):
                            package.addfile(member, source_archive.extractfile(member))
                package.add(jar, arcname="prebuilt/app.jar")
                package.add(dockerfile, arcname="prebuilt/Dockerfile")
        script = r"""
set -euo pipefail
umask 077
src=$(mktemp -d /tmp/cyt-common-jenkins-main.XXXXXX)
trap 'rm -rf -- "$src"' EXIT
tar --no-same-owner -xf - -C "$src"
printf '%s\n' "$1" > "$src/.deploy-sha"
export BUILD_NUMBER="$2" VERIFY_ONLY="$3" SKIP_DEPLOY="$4"
bash "$src/deploy/test-server/db-upgrade.sh" "$src" lint
if [[ "$VERIFY_ONLY" == true ]]; then
  echo 'Verified the Common revision and SQL without a build.'
  exit 0
fi
test -s "$src/prebuilt/app.jar"
export COMMON_JAVA_IMAGE="192.168.1.182:5000/cyt-common-java:jenkins-local-${BUILD_NUMBER}-${1:0:12}"
docker build --label "org.opencontainers.image.revision=$1" \
  --build-arg BASE_REGISTRY=192.168.1.182:5000/cyt-common-ci-r1/ \
  --tag "$COMMON_JAVA_IMAGE" "$src/prebuilt"
docker push "$COMMON_JAVA_IMAGE"
if [[ "$SKIP_DEPLOY" == true ]]; then
  echo "Common candidate: $COMMON_JAVA_IMAGE"
  exit 0
fi
COMPOSE_DIR=/opt/1panel/docker/compose/common-java bash /opt/cyt-common/deploy/redeploy.sh "$src" update
"""
        remote = "bash -c " + shlex.quote(script) + " common-jenkins " + " ".join(
            shlex.quote(arg) for arg in (sha, build, verify, push_only))
        with payload.open("rb") as stream:
            subprocess.run([SSH, "-o", "BatchMode=yes", "-o", "StrictHostKeyChecking=yes",
                            "-o", "ConnectTimeout=10", "-o", "ServerAliveInterval=15", "-o", "ServerAliveCountMax=6",
                            SERVER, remote], stdin=stream, check=True)

if __name__ == "__main__":
    main()
