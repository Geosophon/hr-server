#!/bin/sh
set -eu
cd "$(dirname "$0")/../.."
mkdir -p .local
runtime_jar=".local/hr-server-$(date +%Y%m%d%H%M%S).jar"
cp target/hr-server.jar "$runtime_jar"
chmod 600 "$runtime_jar"
exec java -jar "$runtime_jar"
