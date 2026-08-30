#!/usr/bin/env bash
# 本地构建环境（开发机上若无 JDK21/Maven 时使用 .tools 下的工具链）
BASE="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
export JAVA_HOME="$BASE/.tools/jdk-21.0.12.1+1"
[ -d "$JAVA_HOME" ] || export JAVA_HOME="$BASE/.tools/jdk-21.0.12.1+1"
export PATH="$JAVA_HOME/bin:$BASE/.tools/apache-maven-3.9.9/bin:$PATH"
