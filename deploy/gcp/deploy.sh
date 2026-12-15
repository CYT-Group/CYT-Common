#!/usr/bin/env bash
set -euo pipefail

DEPLOY_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
cd "$DEPLOY_DIR/../.."

mode="${VERIFY_ONLY:-true}"
if [[ $# -eq 1 && "$1" == "--dry-run" ]]; then
  mode=true
elif [[ $# -ne 0 ]]; then
  echo "Usage: deploy/gcp/deploy.sh [--dry-run]" >&2
  exit 2
fi

sha="$(git rev-parse HEAD)"
if [[ -n "${RELEASE_SHA:-}" && "$RELEASE_SHA" != "$sha" ]]; then
  echo "The checkout does not match RELEASE_SHA." >&2
  exit 1
fi

case "$mode" in
  true) mode_args=(--dry-run) ;;
  false)
    if [[ -z "${RELEASE_SHA:-}" ]] || ! git diff --quiet HEAD --; then
      echo "A production release requires RELEASE_SHA and a clean checkout." >&2
      exit 1
    fi
    mode_args=()
    ;;
  *) echo "VERIFY_ONLY must be true or false." >&2; exit 2 ;;
esac

args=(
  --project cyt-digital
  --region us-central1
  --service cyt-common
  --preserve-access
  --secret-bindings-file deploy/gcp/docusign-prod-secrets.json
  --env DOCUSIGN_PUBSUB_TOPIC=projects/cyt-digital/topics/cyt-docusign-events
  --service-account "${COMMON_PROD_RUNTIME_SERVICE_ACCOUNT:?Set the Cloud Run runtime account}"
  --db-url-secret "${COMMON_PROD_DB_URL_SECRET:?Set the JDBC URL Secret reference}"
  --db-user-secret "${COMMON_PROD_DB_USER_SECRET:?Set the database user Secret reference}"
  --db-password-secret "${COMMON_PROD_DB_PASSWORD_SECRET:?Set the database password Secret reference}"
  --admin-password-secret "${COMMON_PROD_ADMIN_PASSWORD_SECRET:?Set the admin password Secret reference}"
  --admin-jwt-secret "${COMMON_PROD_ADMIN_JWT_SECRET:?Set the admin JWT Secret reference}"
  --credential-master-key-secret "${COMMON_PROD_MASTER_KEY_SECRET:?Set the credential master key Secret reference}"
)
if [[ -n "${COMMON_PROD_BUILD_SERVICE_ACCOUNT:-}" ]]; then
  args+=(--build-service-account "$COMMON_PROD_BUILD_SERVICE_ACCOUNT")
fi
if [[ -n "${COMMON_PROD_MIGRATION_SERVICE_ACCOUNT:-}" ]]; then
  args+=(--migration-service-account "$COMMON_PROD_MIGRATION_SERVICE_ACCOUNT")
fi

printf 'Production release checkout: %s\n' "$sha"
exec python3 -B "$DEPLOY_DIR/deploy.py" "${args[@]}" "${mode_args[@]}"
