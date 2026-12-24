#!/bin/sh
# Runs in the image build: compiles the plugin against the Kestra in the image, tests it and packs it.
# build.sh <kestra jar> <lombok jar> <output jar>
set -eu
cd "$(dirname "$0")"
version=$(cat VERSION); classes=$(mktemp -d); tests=$(mktemp -d)
javac -proc:full -Xlint:all,-processing,-classfile,-serial,-path -d "$classes" -cp "$1:$2" -processorpath "$2" $(find src -name '*.java')
javac -proc:none -d "$tests" -cp "$1:$classes" $(find test -name '*.java')
for test in UpsertClientTest PageReaderTest; do
  java -cp "$1:$classes:$tests" "io.mzinga.plugin.kestra.$test"
done
mkdir -p "$classes/META-INF/services"
printf '%s\n' io.mzinga.plugin.kestra.Upsert io.mzinga.plugin.kestra.RequestPages > "$classes/META-INF/services/io.kestra.core.models.Plugin"
printf 'X-Kestra-Name: mzinga-kestra-plugin\nX-Kestra-Title: Mzinga\nX-Kestra-Group: io.mzinga.plugin.kestra\nX-Kestra-Description: Write to Mzinga collections, read all pages of an API.\nX-Kestra-License: OPEN_SOURCE\nX-Kestra-Version: %s\n' "$version" > /tmp/manifest
jar --create --file "$3" --manifest /tmp/manifest -C "$classes" .
