"""Build Vite on the Jenkins controller and prepare runtime-only build contexts."""
import json
import os
import re
import shutil
import subprocess


def tool(name):
    cli = (shutil.which(name + ".cmd") if os.name == "nt" else None) or shutil.which(name)
    if not cli:
        raise RuntimeError(f"{name} is missing from the local Jenkins PATH")
    return cli


def build_frontend(source):
    npm = tool("npm")
    env = {**os.environ, "CI": "true"}
    print(f"Building frontend on local Jenkins controller: {source.name}", flush=True)
    if (source / "pnpm-lock.yaml").is_file():
        package_manager = json.loads((source / "package.json").read_text(encoding="utf-8"))["packageManager"]
        pnpm_package = package_manager.split("+", 1)[0]
        if not pnpm_package.startswith("pnpm@"):
            raise RuntimeError("Expected the lockfile's pinned pnpm version")
        install = [npm, "exec", "--yes", "--package=" + pnpm_package, "--", "pnpm", "install", "--frozen-lockfile"]
    else:
        install = [npm, "ci", "--no-audit", "--no-fund"]
    subprocess.run(install, cwd=source, env=env, check=True)
    subprocess.run([npm, "run", "build"], cwd=source, env=env, check=True)
    dist = source / "dist"
    entry = dist / "index.html"
    if not entry.is_file() or entry.stat().st_size == 0:
        raise RuntimeError("Local frontend build produced no dist/index.html")
    return dist


def runtime_dockerfile(path, stage, old_copy, new_copy, arguments=""):
    body = path.read_text(encoding="utf-8")
    lines = body.splitlines(keepends=True)
    matches = [index for index, line in enumerate(lines) if line.rstrip("\n") == stage]
    if len(matches) != 1:
        raise RuntimeError(f"Could not identify the unique runtime stage in {path.name}")
    runtime = arguments + "".join(lines[matches[0]:])
    if runtime.count(old_copy) != 1:
        raise RuntimeError(f"Could not identify the local artifact destination in {path.name}")
    runtime = runtime.replace(old_copy, new_copy)
    if re.search(r"^FROM\s+[^\n]*\bnode[:@]|^RUN\b[^\n]*\b(?:npm|pnpm|vite)\b", runtime, re.MULTILINE | re.IGNORECASE):
        raise RuntimeError(f"Remote frontend compilation is present in {path.name}")
    return runtime


def common_test_dockerfile(source):
    return runtime_dockerfile(
        source / "deploy/test-server/Dockerfile",
        "FROM ${BASE_REGISTRY}eclipse-temurin:21-jre-noble AS runtime",
        "COPY --from=backend /build/CYT-Common-API/target/common-api-1.0.0-SNAPSHOT.jar /app/app.jar",
        "COPY app.jar /app/app.jar",
        "ARG BASE_REGISTRY=\n",
    )
