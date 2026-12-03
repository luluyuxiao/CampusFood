#!/bin/sh
set -eu
# 快照只读取隔离环境中的计数器，输出不会包含 Redis、MySQL 或 RabbitMQ 凭据。
project=${1:-campusfood}
printf '%s\n' '[mysql]'
docker compose -p "$project" exec -T mysql sh -c 'MYSQL_PWD="$MYSQL_PASSWORD" mysql -u "$MYSQL_USER" -NB "$MYSQL_DATABASE" -e "SHOW GLOBAL STATUS WHERE Variable_name IN (\"Com_select\", \"Com_insert\", \"Com_update\", \"Com_delete\", \"Innodb_row_lock_waits\", \"Threads_running\");"'
printf '%s\n' '[redis]'
docker compose -p "$project" exec -T redis sh -c '
    export REDISCLI_AUTH="$REDIS_PASSWORD"
    redis-cli info stats | awk -F: "/^(total_commands_processed|instantaneous_ops_per_sec|keyspace_hits|keyspace_misses):/ {print}"
    redis-cli info cpu | awk -F: "/^(used_cpu_sys|used_cpu_user):/ {print}"
    printf "coupon_stream_length:"
    redis-cli xlen "cf:{coupon}:events"
'
printf '%s\n' '[rabbitmq]'
docker compose -p "$project" exec -T rabbitmq rabbitmqctl -q list_queues name messages_ready messages_unacknowledged
