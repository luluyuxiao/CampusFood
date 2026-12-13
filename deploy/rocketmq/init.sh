#!/bin/sh
set -eu
cd "$ROCKETMQ_HOME/bin"
broker=${BROKER_ADDR:-rocketmq-broker:10911}
# Broker starts listening before its NameServer route is visible to the Proxy.
tries=0
until sh mqadmin clusterList -n "$NAMESRV_ADDR" | grep -qw campusfood-broker; do
    tries=$((tries + 1))
    [ "$tries" -lt 30 ] || exit 1
    sleep 1
done
# mqadmin may print a command failure and exit zero. Verify its success message.
for spec in campusfood_order_timeout:DELAY campusfood_order_events:NORMAL; do
    topic=${spec%:*}
    type=${spec#*:}
    sh mqadmin updateTopic -b "$broker" -t "$topic" -r 4 -w 4 -a "+message.type=$type" | grep -i success
done
sh mqadmin updateSubGroup -b "$broker" -g campusfood_order_consumers -r 16 | grep -i success
