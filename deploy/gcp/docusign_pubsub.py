"""生成独立环境的市场签署事件订阅。默认仅打印命令，显式 --apply 才执行。"""
import argparse
import re
import shlex
import subprocess
from urllib.parse import urlsplit


def commands(args: argparse.Namespace) -> list[list[str]]:
    target = urlsplit(args.market_url)
    if (target.scheme != "https" or not target.hostname or target.username
            or target.password or target.query or target.fragment or target.path not in ("", "/")):
        raise ValueError("market-url 需为市场服务 HTTPS 根地址")
    if not re.fullmatch(r"[a-z][a-z0-9-]+", args.project) or not args.number.isdigit():
        raise ValueError("项目标识或项目编号无效")
    for account in (args.publisher, args.push_account):
        if not re.fullmatch(r"[a-z0-9-]+@[a-z0-9-]+[.]iam[.]gserviceaccount[.]com", account):
            raise ValueError("请传入已创建的专用服务账号邮箱")
    if args.publisher == args.push_account:
        raise ValueError("发布和推送身份应独立")
    topic = "cyt-docusign-events" + ("-demo" if args.environment == "demo" else "")
    prefix = "cyt-docusign-marketing" + ("-demo" if args.environment == "demo" else "")
    source, dead = prefix + "-sub", prefix + "-dead-letter"
    agent = f"serviceAccount:service-{args.number}@gcp-sa-pubsub.iam.gserviceaccount.com"
    endpoint = args.market_url.rstrip("/") + "/api/v1/integrations/docusign/events"
    base = ["gcloud", "--project=" + args.project]
    pubsub = base + ["pubsub"]
    result = []
    if args.create_topic:
        result.append(pubsub + ["topics", "create", topic])
    result.extend([
        pubsub + ["topics", "add-iam-policy-binding", topic, "--role=roles/pubsub.publisher",
                  "--member=serviceAccount:" + args.publisher],
        pubsub + ["topics", "create", dead],
        pubsub + ["subscriptions", "create", dead + "-sub", "--topic=" + dead,
                  "--expiration-period=never", "--message-retention-duration=14d"],
        pubsub + ["topics", "add-iam-policy-binding", dead, "--member=" + agent,
                  "--role=roles/pubsub.publisher"],
        base + ["iam", "service-accounts", "add-iam-policy-binding", args.push_account,
                "--member=" + agent, "--role=roles/iam.serviceAccountTokenCreator"],
        pubsub + ["subscriptions", "create", source, "--topic=" + topic,
                  '--message-filter=attributes.system = "marketing" AND attributes.environment = "'
                  + args.environment + '"',
                  "--push-endpoint=" + endpoint, "--push-auth-service-account=" + args.push_account,
                  "--push-auth-token-audience=" + endpoint, "--ack-deadline=60",
                  "--expiration-period=never", "--min-retry-delay=10s", "--max-retry-delay=600s",
                  "--dead-letter-topic=" + dead, "--max-delivery-attempts=20"],
        pubsub + ["subscriptions", "add-iam-policy-binding", source,
                  "--member=" + agent, "--role=roles/pubsub.subscriber"],
    ])
    return result


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    for option in ("project", "number", "market-url", "publisher", "push-account"):
        parser.add_argument("--" + option, required=True)
    parser.add_argument("--environment", choices=("demo", "prod"), required=True)
    parser.add_argument("--create-topic", action="store_true", help="首次建共享主题时指定")
    parser.add_argument("--apply", action="store_true", help="执行一次性创建，已有资源不会被覆盖")
    args = parser.parse_args()
    for command in commands(args):
        print(shlex.join(command), flush=True)
        if args.apply:
            subprocess.run(command, check=True)


if __name__ == "__main__":
    main()
