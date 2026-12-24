#!/usr/bin/env bash
# smoke.sh <image>
# Starts the image as the chart does (user 1000, read-only file system, no Linux capabilities)
# and runs one flow per plugin against throwaway RabbitMQ, Kafka and mail containers.
# Needs docker and jq. Everything it creates is removed at the end.
set -euo pipefail
image=$1; n=mzks-$$; ns=smoke; failed=0
api=http://localhost:8080/api/v1; auth=smoke@example.com:Test-Only-1

cleanup() { docker rm -fv $n-kestra $n-rabbitmq $n-kafka $n-mail >/dev/null 2>&1 || true; docker network rm $n >/dev/null 2>&1 || true; }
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
tasks: [{id: t, type: io.mzinga.plugin.kestra.Upsert, url: "http://mail:8025", collection: contacts, apiKey: "{{ secret('BROKER') }}", records: '{"code": "1"}', idempotencyKey: "{{ execution.id }}", failOnRefusal: false}]
outputs: [{id: error, type: STRING, value: "{{ outputs.t.error }}"}]
Y
)"
check "mzinga: calls the server and reports its answer" 1 "$(run mzinga | jq -r '.outputs.error | if test("404") then 1 else . end')"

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
