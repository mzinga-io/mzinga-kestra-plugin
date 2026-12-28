#!/bin/sh
# Runs in the image build: compiles the plugin against the Kestra in the image, tests it and packs it.
# build.sh <kestra jar> <lombok jar> <folder with the libraries to include> <output jar>
set -eu
cd "$(dirname "$0")"
version=$(cat VERSION); classes=$(mktemp -d); tests=$(mktemp -d)
# The libraries become part of the plugin: Kestra loads one file per plugin.
for library in "$3"/*.jar; do (cd "$classes" && jar --extract --file "$library"); done
rm -f "$classes/META-INF/MANIFEST.MF" "$classes/module-info.class"; rm -rf "$classes/META-INF/versions"
javac -proc:full -Xlint:all,-processing,-classfile,-serial,-path -d "$classes" -cp "$1:$2:$classes" -processorpath "$2" $(find src -name '*.java')
javac -proc:none -d "$tests" -cp "$1:$classes" $(find test -name '*.java')
for test in UpsertClientTest PageReaderTest FilesTest; do
  java -cp "$1:$classes:$tests" "io.mzinga.plugin.kestra.$test"
done
mkdir -p "$classes/META-INF/services"
for task in Upsert RequestPages ReadFile SaveFile WriteRows ReadText Zip Unzip MarkdownToHtml FileRequest Translation; do
  echo "io.mzinga.plugin.kestra.$task"
done > "$classes/META-INF/services/io.kestra.core.models.Plugin"
printf 'X-Kestra-Name: mzinga-kestra-plugin\nX-Kestra-Title: Mzinga\nX-Kestra-Group: io.mzinga.plugin.kestra\nX-Kestra-Description: Write to Mzinga collections, translate documents, read all pages of an API, work with files.\nX-Kestra-License: OPEN_SOURCE\nX-Kestra-Version: %s\n' "$version" > /tmp/manifest
jar --create --file "$4" --manifest /tmp/manifest -C "$classes" .
