#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")/.."
compose=(docker compose "$@")

gateway=$("${compose[@]}" port gateway 8080)
database=$("${compose[@]}" port postgres 5432)

# Read the Compose database identity inside its container without printing it.
export E2E_DB_USER
export E2E_DB_PASSWORD
E2E_DB_USER=$("${compose[@]}" exec -T postgres printenv POSTGRES_USER)
E2E_DB_PASSWORD=$("${compose[@]}" exec -T postgres printenv POSTGRES_PASSWORD)
database_name=$("${compose[@]}" exec -T postgres printenv POSTGRES_DB)

run_group() {
    local group=$1
    "${MAVEN:-mvn}" -B -ntp -f services/pom.xml -pl e2e-tests -am \
        -DskipE2eTests=false -Dtest=PracticeSevenE2eTest -Dsurefire.failIfNoSpecifiedTests=false \
        -De2e.excludedGroups= \
        "-Dgroups=practice7-$group" "-Dsurefire.reportNameSuffix=$group" \
        "-De2e.gateway.url=http://$gateway" "-De2e.jdbc.url=jdbc:postgresql://$database/$database_name" test
}

restore_broker() {
    "${compose[@]}" exec -T rabbitmq rabbitmqctl start_app
}

business_result=0
run_group business || business_result=$?

# Keep the container and its network identity. Always restore AMQP on exit.
trap 'restore_broker' EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
"${compose[@]}" exec -T rabbitmq rabbitmqctl stop_app
technical_result=0
run_group broker-down || technical_result=$?
restore_broker
trap - EXIT INT TERM

if (( business_result != 0 )); then
    exit "$business_result"
fi
exit "$technical_result"
