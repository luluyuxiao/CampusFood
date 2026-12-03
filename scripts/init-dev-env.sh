#!/bin/sh
set -eu
umask 077
cd "$(dirname "$0")/.."
if [ -e .env ]; then
    printf '%s\n' '.env 已存在，沿用当前配置。'
    exit 0
fi
{
    printf 'MYSQL_ROOT_PASSWORD=%s\n' "$(openssl rand -hex 24)"
    printf 'DB_PASSWORD=%s\n' "$(openssl rand -hex 24)"
    printf 'REDIS_PASSWORD=%s\n' "$(openssl rand -hex 24)"
    printf 'RABBITMQ_PASSWORD=%s\n' "$(openssl rand -hex 24)"
    printf 'JWT_SECRET=%s\n' "$(openssl rand -hex 32)"
    printf 'DEMO_ENABLED=true\n'
    printf 'DEMO_ADMIN_PASSWORD=%s\n' "$(openssl rand -hex 12)"
} > .env
printf '%s\n' '已生成 .env。演示账号 admin 的密码见 DEMO_ADMIN_PASSWORD。'
