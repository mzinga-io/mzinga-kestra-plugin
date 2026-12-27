# ghcr.io/mzinga-io/mzinga-kestra: Kestra's "slim" image with a fixed set of plugins.
FROM --platform=$BUILDPLATFORM alpine:3.25 AS plugins
RUN apk add --no-cache curl zip unzip
COPY plugins.lock /
# Download each plugin and refuse it when its checksum differs from the lock file.
RUN mkdir /plugins && while read -r g a v h; do \
      f="/plugins/$(echo "$g" | tr . _)__${a}__$(echo "$v" | tr . _).jar"; \
      curl -fsSL --retry 5 -o "$f" "https://repo1.maven.org/maven2/$(echo "$g" | tr . /)/$a/$v/$a-$v.jar" \
      && echo "$h  $f" | sha256sum -c - || exit 1; \
    done < /plugins.lock
# The Kafka plugin bundles three Protobuf libraries under the Confluent Community License,
# which is not OSI-approved. Remove them; the build fails if any Confluent Protobuf file is left.
RUN set -e; for f in /plugins/*__plugin-kafka__*.jar; do \
      [ -e "$f" ] || continue; \
      zip -q -d "$f" 'io/confluent/protobuf/*' 'io/confluent/kafka/serializers/protobuf/*' \
        'io/confluent/kafka/schemaregistry/protobuf/*' 'io/confluent/kafka/formatter/protobuf/*' \
        'META-INF/maven/io.confluent/kafka-protobuf-*' confluent/meta.proto confluent/type/decimal.proto; \
      if unzip -Z1 "$f" | grep -iE 'confluent.*proto(buf|$)'; then echo "Confluent Protobuf files left in $f"; exit 1; fi; \
      echo "Mzinga removed the Confluent Protobuf libraries (Confluent Community License) from this file." > /MZINGA-CHANGES.txt; \
      zip -q -j "$f" /MZINGA-CHANGES.txt; \
    done
# The AI plugin brings native code for macOS and Windows, which can't run in this image.
RUN set -e; for f in /plugins/*__plugin-ai__*.jar; do \
      [ -e "$f" ] || continue; before=$(stat -c %s "$f"); \
      zip -q -d "$f" 'ai/onnxruntime/native/osx-*' 'ai/onnxruntime/native/win-*' 'native/lib/osx-*' 'native/lib/win-*' \
        'META-INF/native/*osx*' 'META-INF/native/*windows*'; \
      echo "Mzinga removed the native libraries for macOS and Windows from this file." > /MZINGA-CHANGES.txt; \
      zip -q -j "$f" /MZINGA-CHANGES.txt; \
      echo "plugin-ai: $((before / 1000000)) MB before, $(($(stat -c %s "$f") / 1000000)) MB now"; \
    done

# Kestra 2.0 is the long-term support line. For a new version: change tag and digest here,
# then run ./lock.sh.
FROM kestra/kestra:v2.0.17-slim@sha256:2450d9c2b1e22974c255ad8bd78cc4bfcf28b3d512b5e73044496bc74d005845 AS kestra

# Our own plugin, compiled against this Kestra. Lombok is only needed to compile.
FROM --platform=$BUILDPLATFORM eclipse-temurin:25-jdk-alpine@sha256:22edbb1021420ae6e248519d1af07577742314d67d4c60fcbb2e285b7e47fa78 AS mzinga-plugin
ADD --checksum=sha256:3488a4e9994c26596baaceebee58cad36a50e3bdaec5be72b5834d3c3b560306 https://repo1.maven.org/maven2/org/projectlombok/lombok/1.18.42/lombok-1.18.42.jar /lombok.jar
COPY --from=kestra /app/kestra /kestra.jar
# Markdown with tables (BSD-2-Clause), part of our plugin.
ADD --checksum=sha256:9f92ba931b9318d091f3491291858eb61b518b0b554cb79520cf645d55c3b533 https://repo1.maven.org/maven2/org/commonmark/commonmark/0.33.0/commonmark-0.33.0.jar /libraries/
ADD --checksum=sha256:0c7d4dd4a65e76526f5ab6f8a5ad5c6148f8bd4d9b48b021ea4529088070cb19 https://repo1.maven.org/maven2/org/commonmark/commonmark-ext-gfm-tables/0.33.0/commonmark-ext-gfm-tables-0.33.0.jar /libraries/
COPY mzinga-plugin/ /src/
RUN /src/build.sh /kestra.jar /lombok.jar /libraries /mzinga-kestra-plugin.jar

FROM kestra
COPY --from=mzinga-plugin --chown=root:root --chmod=0444 /mzinga-kestra-plugin.jar /app/plugins/
COPY --from=plugins --chown=root:root --chmod=0444 /plugins/ /app/plugins/
ENV KESTRA_PLUGINS_AUTO_INSTALL_ENABLED=false \
    KESTRA_AI_ENABLED=false \
    KESTRA_TUTORIAL_FLOWS_ENABLED=false \
    KESTRA_ANONYMOUS_USAGE_REPORT_ENABLED=false \
    KESTRA_UI_ANONYMOUS_USAGE_REPORT_ENABLED=false
