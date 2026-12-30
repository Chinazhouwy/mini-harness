#!/usr/bin/env bash
# Maven clean package 后，将独立 jar 转成现有部署使用的 classes 和 lib 布局。
set -euo pipefail
cd "$(dirname "$0")/target"
unzip -oq reference-*.jar 'BOOT-INF/classes/*' 'BOOT-INF/lib/*' -x '*/spring-boot-jarmode-*' -d assistant
COPYFILE_DISABLE=1 tar -czf assistant.tgz -C assistant/BOOT-INF classes lib
