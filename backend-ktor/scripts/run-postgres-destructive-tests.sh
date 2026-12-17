#!/usr/bin/env bash
set -Eeuo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
uuid="$(python3 -c 'import uuid; print(uuid.uuid4().hex)')"
created_db="letapay_disposable_${uuid}"
container_name="letapay-pg16-${uuid}"
host_port=""

if [[ ! "${created_db}" =~ ^letapay_disposable_[0-9a-f]{32}$ ]]; then
  echo "Refusing unsafe generated database name: ${created_db}" >&2
  exit 2
fi

cleanup() {
  local result=$?
  local cleanup_failed=0
  trap - EXIT

  if docker inspect "${container_name}" >/dev/null 2>&1; then
    if ! docker exec "${container_name}" psql -U postgres -d postgres -v ON_ERROR_STOP=1 \
      -c "DROP DATABASE IF EXISTS \"${created_db}\""; then
      echo "Failed to drop disposable database ${created_db}." >&2
      cleanup_failed=1
    else
      echo "Dropped disposable database ${created_db}."
    fi

    if ! docker rm -f "${container_name}" >/dev/null; then
      echo "Failed to remove disposable container ${container_name}." >&2
      cleanup_failed=1
    else
      echo "Removed disposable container ${container_name}."
    fi
  fi

  if [[ ${result} -eq 0 && ${cleanup_failed} -ne 0 ]]; then
    result=1
  fi
  exit "${result}"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

docker run -d \
  --name "${container_name}" \
  -e POSTGRES_USER=postgres \
  -e POSTGRES_PASSWORD=postgres \
  -e POSTGRES_DB=postgres \
  -p 127.0.0.1::5432 \
  postgres:16 >/dev/null

host_port="$(docker inspect -f '{{(index (index .NetworkSettings.Ports "5432/tcp") 0).HostPort}}' "${container_name}")"
if [[ ! "${host_port}" =~ ^[0-9]+$ ]] || (( host_port < 1 || host_port > 65535 )); then
  echo "Docker returned an invalid PostgreSQL host port: ${host_port}" >&2
  exit 2
fi

ready=false
for _ in $(seq 1 60); do
  if docker exec "${container_name}" pg_isready -U postgres -d postgres >/dev/null 2>&1; then
    ready=true
    break
  fi
  sleep 1
done
if [[ "${ready}" != true ]]; then
  echo "Disposable PostgreSQL 16 did not become ready." >&2
  exit 1
fi

docker exec "${container_name}" psql -U postgres -d postgres -v ON_ERROR_STOP=1 \
  -c "CREATE DATABASE \"${created_db}\""

export PG_TEST_ALLOW_DESTRUCTIVE=true
export PG_TEST_CREATED_DB="${created_db}"
export PG_TEST_URL="jdbc:postgresql://127.0.0.1:${host_port}/${created_db}"
export PG_TEST_USER=postgres
export PG_TEST_PASSWORD=postgres

echo "PG_TEST_CREATED_DB=${PG_TEST_CREATED_DB}"
echo "PG_TEST_URL=${PG_TEST_URL}"
cd "${repo_root}"
./gradlew --offline :backend-ktor:test --rerun --tests com.letapay.backend.db.MigrationRunnerPostgresTest
