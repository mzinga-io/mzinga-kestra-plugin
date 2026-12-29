#!/usr/bin/env bash
# smoke.sh <image>
# Starts the image as the chart does (user 1000, read-only file system, no Linux capabilities)
# and runs one flow per plugin against throwaway RabbitMQ, Kafka and mail containers.
# Needs docker and jq. Everything it creates is removed at the end.
set -euo pipefail
image=$1; n=mzks-$$; ns=smoke; failed=0
api=http://localhost:8080/api/v1; auth=smoke@example.com:Test-Only-1

cleanup() { docker rm -fv $n-kestra $n-rabbitmq $n-kafka $n-mail $n-s3 >/dev/null 2>&1 || true; docker network rm $n >/dev/null 2>&1 || true; }
trap cleanup EXIT
# curl runs inside the container: no published port needed on the build machine.
kestra() { docker exec -i $n-kestra curl -sS -m 60 -u "$auth" "$@"; }
check() { if [ "$2" = "$3" ]; then echo "ok    $1"; else echo "FAIL  $1: expected '$2', got '$3'"; failed=1; fi; }
create() { kestra -o /dev/null -w '%{http_code}' -H 'Content-Type: application/x-yaml' --data-binary @- $api/main/flows; }
run() { kestra -X POST "$api/main/executions/$ns/$1?wait=true"; }
# Waits until <flow> has <count> successful runs, 60 s at most; prints the number.
succeeded() {
  local c=0
  for _ in $(seq 60); do
    c=$(kestra -G --data-urlencode "filters[flowId][EQUALS]=$1" --data-urlencode "filters[state][EQUALS]=SUCCESS" "$api/main/executions/search" | jq .total)
    [ "$c" -ge "$2" ] && break; sleep 1
  done; echo "$c"
}

docker network create $n >/dev/null
docker run -d --name $n-rabbitmq --network $n --network-alias rabbitmq --memory 400m \
  -e RABBITMQ_DEFAULT_USER=smoke -e RABBITMQ_DEFAULT_PASS=smoke rabbitmq:4-alpine >/dev/null
docker run -d --name $n-mail --network $n --network-alias mail --memory 100m axllent/mailpit:v1.28 >/dev/null
docker run -d --name $n-s3 --network $n --network-alias s3 --memory 500m adobe/s3mock:5.2.3 >/dev/null
docker run -d --name $n-kafka --network $n --network-alias kafka --memory 700m \
  -e KAFKA_NODE_ID=1 -e KAFKA_PROCESS_ROLES=broker,controller -e KAFKA_CONTROLLER_QUORUM_VOTERS=1@localhost:9093 \
  -e KAFKA_LISTENERS=PLAINTEXT://:9092,CONTROLLER://:9093 -e KAFKA_ADVERTISED_LISTENERS=PLAINTEXT://kafka:9092 \
  -e KAFKA_CONTROLLER_LISTENER_NAMES=CONTROLLER -e KAFKA_LISTENER_SECURITY_PROTOCOL_MAP=CONTROLLER:PLAINTEXT,PLAINTEXT:PLAINTEXT \
  -e KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR=1 -e KAFKA_TRANSACTION_STATE_LOG_REPLICATION_FACTOR=1 \
  -e KAFKA_TRANSACTION_STATE_LOG_MIN_ISR=1 apache/kafka-native:4.1.1 >/dev/null
docker run -d --name $n-kestra --network $n --memory 1500m \
  --read-only --user 1000 --cap-drop ALL --security-opt no-new-privileges \
  --tmpfs /tmp:uid=1000,exec --tmpfs /home/kestra:uid=1000 --tmpfs /app/confs:uid=1000 --tmpfs /app/data:uid=1000 \
  -e JAVA_OPTS=-Xmx768m -e SECRET_BROKER="$(printf smoke | base64)" -e KESTRA_CONFIGURATION="
kestra:
  server: {basic-auth: {username: smoke@example.com, password: Test-Only-1}}
  repository: {type: memory}
  queue: {type: memory}
  storage: {type: local, local: {base-path: /tmp/storage}}
  tasks: {http: {denied-list: [\"127.0.0.0/8\", \"::1/128\", \"169.254.0.0/16\"]}}" "$image" server local >/dev/null

code=000
for _ in $(seq 120); do code=$(kestra -o /dev/null -w '%{http_code}' $api/main/flows/search 2>/dev/null || true); [ "$code" = 200 ] && break; sleep 1; done
check "starts with a read-only file system, as user 1000" 200 "$code"
[ "$code" = 200 ] || { docker logs $n-kestra 2>&1 | tail -40; exit 1; }
check "refuses calls without a password" 401 "$(docker exec $n-kestra curl -s -o /dev/null -w '%{http_code}' $api/main/flows/search)"
check "usage reports and AI are off" "false false false" \
  "$(kestra $api/configs | jq -r '[.isAnonymousUsageEnabled,.isUiAnonymousUsageEnabled,.isAiEnabled]|join(" ")')"
check "a missing plugin is refused, not downloaded" 422 "$(create <<'Y'
id: missing
namespace: smoke
tasks: [{id: t, type: io.kestra.plugin.git.Clone, url: "https://example.com/x.git"}]
Y
)"

check "transform-json: flow accepted" 200 "$(create <<'Y'
id: jsonata
namespace: smoke
tasks: [{id: t, type: io.kestra.plugin.transform.jsonata.TransformValue, from: '{"a":2,"b":3}', expression: '{"sum": a + b}'}]
outputs: [{id: sum, type: JSON, value: "{{ outputs.t.value }}"}]
Y
)"
check "transform-json: result" 5 "$(run jsonata | jq -r '.outputs.sum | if type=="string" then fromjson else . end | .sum')"

check "http: flow accepted" 200 "$(create <<'Y'
id: denied
namespace: smoke
tasks: [{id: t, type: io.kestra.plugin.core.http.Request, uri: "http://127.0.0.1:8081/health"}]
Y
)"
id=$(run denied | jq -r .id)
check "http: denied address is refused" 1 "$(kestra "$api/main/logs/$id" | jq '[.[]|select(.message|test("denied list"))]|length|if .>0 then 1 else 0 end')"

for _ in $(seq 60); do docker exec $n-rabbitmq rabbitmq-diagnostics -q check_port_connectivity >/dev/null 2>&1 && break; sleep 1; done
docker exec $n-rabbitmq rabbitmqadmin -u smoke -p smoke declare queue --name smoke --durable true >/dev/null 2>&1 \
  || docker exec $n-rabbitmq rabbitmqctl -q eval 'rabbit_amqqueue:declare(rabbit_misc:r(<<"/">>,queue,<<"smoke">>),true,false,[],none,<<"smoke">>).' >/dev/null
check "amqp: flows accepted" "200 200" "$(create <<'Y'
id: amqp-in
namespace: smoke
tasks: [{id: t, type: io.kestra.plugin.transform.jsonata.TransformValue, from: "{{ trigger.data }}", expression: 'a'}]
triggers: [{id: q, type: io.kestra.plugin.amqp.RealtimeTrigger, host: rabbitmq, port: "5672", username: smoke, password: "{{ secret('BROKER') }}", virtualHost: /, queue: smoke, serdeType: JSON}]
Y
) $(create <<'Y'
id: amqp-out
namespace: smoke
tasks: [{id: t, type: io.kestra.plugin.amqp.Publish, host: rabbitmq, port: "5672", username: smoke, password: "{{ secret('BROKER') }}", virtualHost: /, exchange: "", routingKey: smoke, serdeType: JSON, from: [{data: {a: 1}}, {data: {a: 2}}]}]
Y
)"
check "amqp: two messages sent" SUCCESS "$(run amqp-out | jq -r .state.current)"
check "amqp: two messages received and mapped" 2 "$(succeeded amqp-in 2)"

check "kafka: flows accepted" "200 200" "$(create <<'Y'
id: kafka-in
namespace: smoke
tasks: [{id: t, type: io.kestra.plugin.transform.jsonata.TransformValue, from: "{{ trigger.value }}", expression: 'a'}]
triggers: [{id: k, type: io.kestra.plugin.kafka.RealtimeTrigger, topic: smoke, groupId: smoke, properties: {bootstrap.servers: "kafka:9092", auto.offset.reset: earliest}, keyDeserializer: STRING, valueDeserializer: JSON}]
Y
) $(create <<'Y'
id: kafka-out
namespace: smoke
tasks: [{id: t, type: io.kestra.plugin.kafka.Produce, topic: smoke, from: [{key: "1", value: {a: 1}}, {key: "2", value: {a: 2}}], keySerializer: STRING, valueSerializer: JSON, properties: {bootstrap.servers: "kafka:9092"}}]
Y
)"
check "kafka: two messages sent" SUCCESS "$(run kafka-out | jq -r .state.current)"
check "kafka: two messages received and mapped" 2 "$(succeeded kafka-in 2)"

check "email: flow accepted" 200 "$(create <<'Y'
id: email
namespace: smoke
tasks: [{id: t, type: io.kestra.plugin.email.MailSend, from: a@example.com, to: b@example.com, subject: smoke, htmlTextContent: "<p>smoke</p>", host: mail, port: 1025, transportStrategy: SMTP}]
Y
)"
check "email: sent" SUCCESS "$(run email | jq -r .state.current)"
check "email: received" 1 "$(docker exec $n-kestra curl -s http://mail:8025/api/v1/messages | jq .total)"

# The mail server stands in for Mzinga: it answers 404. The full protocol is tested in the build.
check "mzinga: flow accepted" 200 "$(create <<'Y'
id: mzinga
namespace: smoke
tasks: [{id: t, type: io.mzinga.plugin.kestra.Upsert, url: "http://mail:8025", collection: contacts, apiKey: "{{ secret('BROKER') }}", records: '{"code": "1"}', idempotencyKey: "{{ execution.id }}", failOnRefusal: false}, {id: byId, type: io.mzinga.plugin.kestra.Upsert, url: "http://mail:8025", collection: stories, apiKey: "{{ secret('BROKER') }}", records: '{"id": "1"}', byId: true, saveAs: DRAFT, locale: it, origin: pipeline/smoke, failOnRefusal: false}, {id: texts, type: io.mzinga.plugin.kestra.Translation, operation: TEXTS, url: "http://mail:8025", collection: stories, apiKey: "{{ secret('BROKER') }}", request: '{"id": "1"}', origin: pipeline/smoke, failOnRefusal: false}]
outputs: [{id: error, type: STRING, value: "{{ outputs.t.error }} {{ outputs.byId.error }} {{ outputs.texts.error }}"}]
Y
)"
check "mzinga: calls the server and reports its answer" 1 "$(run mzinga | jq -r '.outputs.error | if ([scan("404")] | length) == 3 then 1 else . end')"

# Mailpit's API: a list with an offset, like many others. One mail was sent above.
check "pages: flows accepted" "200 200" "$(create <<'Y'
id: pages
namespace: smoke
tasks: [{id: t, type: io.mzinga.plugin.kestra.RequestPages, uri: "http://mail:8025/api/v1/messages?limit=1", next: OFFSET, parameter: start, items: messages}]
outputs: [{id: found, type: STRING, value: "{{ outputs.t.items }} {{ outputs.t.pages }} {{ outputs.t.code }}"}]
Y
) $(create <<'Y'
id: pages-denied
namespace: smoke
tasks: [{id: t, type: io.mzinga.plugin.kestra.RequestPages, uri: "http://127.0.0.1:8081/health", next: LINK_HEADER}]
Y
)"
check "pages: reads until a page is empty" "1 2 200" "$(run pages | jq -r .outputs.found)"
id=$(run pages-denied | jq -r .id)
check "pages: denied address is refused" 1 "$(kestra "$api/main/logs/$id" | jq '[.[]|select(.message|test("denied list"))]|length|if .>0 then 1 else 0 end')"

# A table in each format and back; the mail server takes an upload and gives a file.
types=(CSV:csv.CsvToIon:csv.CsvToIon EXCEL:excel.IonToExcel:excel.ExcelToIon PARQUET:parquet.IonToParquet:parquet.ParquetToIon XML:xml.IonToXml:xml.XmlToIon)
for t in "${types[@]}"; do IFS=: read -r f to back <<<"$t"
  extra="" middle="" table=outputs.rows.uri found=outputs.back.uri
  if [ "$f" = PARQUET ]; then extra=", schema: '{{ outputs.rows.schema }}', nullValues: ['-']"; fi
  if [ "$f" = EXCEL ]; then found="outputs.back.uris | values | first"; fi
  if [ "$f" != CSV ]; then
    table=outputs.rows2.uri
    middle="  - {id: ion, type: io.kestra.plugin.serdes.json.JsonToIon, from: '{{ outputs.rows.uri }}', newLine: true}
  - {id: rows2, type: io.kestra.plugin.serdes.$to, from: '{{ outputs.ion.uri }}'$extra}"
  fi
  check "files: $f, flow accepted" 200 "$(create <<Y
id: files-$f
namespace: smoke
tasks:
  - {id: rows, type: io.mzinga.plugin.kestra.WriteRows, format: $f, records: '[{"a": 1, "b": "NA"}, {"c": "è", "a": 1766838123456}]'}
$middle
  - {id: back, type: io.kestra.plugin.serdes.$back, from: "{{ $table }}"}
  - {id: lines, type: io.kestra.plugin.serdes.json.IonToJson, from: "{{ $found }}", newLine: true}
  - {id: text, type: io.mzinga.plugin.kestra.ReadText, from: "{{ outputs.lines.uri }}", as: JSON_LINES}
outputs: [{id: text, type: STRING, value: "{{ outputs.text.text }}"}]
Y
)"
  check "files: $f, there and back" "NA è 1766838123456" "$(run files-$f | jq -r '.outputs.text | fromjson | "\(.[0].b) \(.[1].c) \(.[1].a | tonumber + 0)"')"
done
check "files: flow accepted" 200 "$(create <<'Y'
id: files
namespace: smoke
tasks:
  - {id: html, type: io.mzinga.plugin.kestra.MarkdownToHtml, text: "# Hi"}
  - {id: write, type: io.kestra.plugin.core.storage.Write, content: "{{ outputs.html.html }}"}
  - {id: zip, type: io.mzinga.plugin.kestra.Zip, files: '[{"name": "a.html", "uri": "{{ outputs.write.uri }}"}]'}
  - {id: unzip, type: io.mzinga.plugin.kestra.Unzip, from: "{{ outputs.zip.uri }}"}
  - {id: text, type: io.mzinga.plugin.kestra.ReadText, from: "{{ fromJson(outputs.unzip.files)[0].uri }}"}
  - {id: send, type: io.mzinga.plugin.kestra.FileRequest, uri: "http://mail:8025/api/v1/send", method: POST, form: '{"file": {"name": "è.html", "uri": "{{ outputs.write.uri }}"}}'}
  - {id: get, type: io.mzinga.plugin.kestra.FileRequest, uri: "http://mail:8025/api/v1/info", saveAnswer: true}
  - {id: denied, type: io.mzinga.plugin.kestra.FileRequest, uri: "http://127.0.0.1:8081/health", failOnRefusal: false}
  - {id: read, type: io.mzinga.plugin.kestra.ReadFile, url: "http://mail:8025", collection: files, apiKey: "{{ secret('BROKER') }}", documentId: "1", failOnRefusal: false}
  - {id: save, type: io.mzinga.plugin.kestra.SaveFile, url: "http://mail:8025", collection: files, apiKey: "{{ secret('BROKER') }}", from: "{{ outputs.write.uri }}", name: a.html, failOnRefusal: false}
outputs:
  - {id: text, type: STRING, value: "{{ outputs.text.text | trim }}"}
  - {id: codes, type: STRING, value: "{{ outputs.send.code }} {{ outputs.get.code }} {{ outputs.get.name }}"}
  - {id: errors, type: STRING, value: "{{ outputs.denied.error }} | {{ outputs.read.error }} | {{ outputs.save.error }}"}
Y
)"
files=$(run files)
check "files: Markdown, zip and back" "<h1>Hi</h1>" "$(jq -r .outputs.text <<<"$files")"
check "files: sends a form, saves an answer" "400 200 info" "$(jq -r .outputs.codes <<<"$files")"
check "files: denied address is refused, Mzinga's answers are reported" true \
  "$(jq -r '.outputs.errors | if test("denied list.*\\|.*404.*\\|.*404"; "p") then true else . end' <<<"$files")"

# Cloud storage: S3 there and back, against a server that doesn't check signatures. The mail server stands in for the other clouds: it has no such address.
s3='region: eu-west-1, endpointOverride: "http://s3:9090", forcePathStyle: true, accessKeyId: smoke, secretKeyId: smoke-secret, bucket: smoke'
check "clouds: flow accepted" 200 "$(create <<Y
id: clouds
namespace: smoke
tasks:
  - {id: write, type: io.kestra.plugin.core.storage.Write, content: "ciao"}
  - {id: bucket, type: io.kestra.plugin.aws.s3.CreateBucket, $s3}
  - {id: up, type: io.kestra.plugin.aws.s3.Upload, $s3, from: "{{ outputs.write.uri }}", key: "a/è b.txt"}
  - {id: list, type: io.kestra.plugin.aws.s3.List, $s3, prefix: "a/"}
  - {id: down, type: io.kestra.plugin.aws.s3.Download, $s3, key: "{{ outputs.list.objects[0].key }}"}
  - {id: text, type: io.mzinga.plugin.kestra.ReadText, from: "{{ outputs.down.uri }}"}
  - {id: azure, type: io.kestra.plugin.azure.storage.blob.List, allowFailure: true, endpoint: "http://mail:8025", sharedKeyAccountName: smoke, sharedKeyAccountAccessKey: c21va2U=, container: smoke}
  - {id: alibaba, type: io.kestra.plugin.alibaba.oss.List, allowFailure: true, endpointOverride: "http://mail:8025", region: eu-central-1, accessKeyId: smoke, accessKeySecret: smoke, bucket: smoke}
  - {id: google, type: io.kestra.plugin.gcp.gcs.List, allowFailure: true, projectId: smoke, serviceAccount: "{}", from: "gs://smoke/"}
outputs: [{id: text, type: STRING, value: "{{ outputs.text.text }}"}]
Y
)"
clouds=$(run clouds)
check "clouds: S3 there and back" ciao "$(jq -r .outputs.text <<<"$clouds")"
check "clouds: Azure, Alibaba and Google run, and fail" "WARNING WARNING WARNING" \
  "$(jq -r '[.taskRunList[]|select(.taskId|test("azure|alibaba|google")).state.current]|join(" ")' <<<"$clouds")"

# Data lakes: there is no server for them here. Each driver must load, try to connect and say why it can't, without the secret.
check "data lakes: flow accepted" 200 "$(create <<Y
id: lakes
namespace: smoke
tasks:
  - {id: trino, type: io.kestra.plugin.jdbc.trino.Query, allowFailure: true, url: "jdbc:trino://mail:8025/a/b", username: u, sql: SELECT 1}
  - {id: databricks, type: io.kestra.plugin.databricks.sql.Query, allowFailure: true, host: no-such-host.invalid, httpPath: /sql/1.0/warehouses/a, accessToken: "{{ secret('BROKER') }}", sql: SELECT 1}
  - {id: fabric, type: io.kestra.plugin.microsoft.fabric.warehouse.Query, allowFailure: true, sqlEndpointId: a, warehouseId: b, tenantId: 00000000-0000-0000-0000-000000000000, clientId: c, clientSecret: "{{ secret('BROKER') }}", sql: SELECT 1}
Y
)"
lakes=$(run lakes)
check "data lakes: Trino, Databricks and Fabric run, and fail" "trino WARNING databricks WARNING fabric WARNING" \
  "$(jq -r '[.taskRunList[]|"\(.taskId) \(.state.current)"]|join(" ")' <<<"$lakes")"

# The mail server stands in for an AI provider: it answers 404.
check "ai: flows accepted" "200 200 200" "$(for t in 'completion.ChatCompletion, messages: [{type: USER, content: hi}]' \
  'completion.Classification, prompt: hi, classes: [a, b]' 'completion.JSONStructuredExtraction, prompt: hi, schemaName: s, jsonFields: [a]'; do create <<Y
id: ai-$(echo "$t" | sed -E 's/completion\.([A-Za-z]+).*/\1/')
namespace: smoke
tasks: [{id: t, provider: {type: io.kestra.plugin.ai.provider.OpenAI, baseUrl: "http://mail:8025/v1", apiKey: "{{ secret('BROKER') }}", modelName: m}, type: io.kestra.plugin.ai.$t}]
Y
done | sed 's/200/200 /g; s/ $//')"
for t in ChatCompletion Classification JSONStructuredExtraction; do
  id=$(run ai-$t | jq -r .id)
  check "ai: $t calls the server and reports its answer" 1 "$(kestra "$api/main/logs/$id" | jq '[.[]|select(.level=="ERROR" and (.message|test("404")))]|length|if .>0 then 1 else 0 end')"
done

# The AI plugin's file names two text detectors that it doesn't contain. Only reading documents would use them.
known='org.apache.tika.detect.(BOMDetector|MetadataCharsetDetector)$'
errors=$(docker logs $n-kestra 2>&1 | grep -E 'NoClassDefFoundError|ClassNotFoundException|Read-only file system' | grep -vE "$known" || true)
check "no missing classes or write errors in the log" "" "$errors"
docker stats --no-stream --format 'memory {{.MemUsage}}' $n-kestra
exit $failed
